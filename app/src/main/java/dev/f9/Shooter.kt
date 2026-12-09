package dev.f9

import android.annotation.SuppressLint
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import java.io.File
import java.util.concurrent.Executor
import java.util.concurrent.Executors

private const val TAG = "F9"

/** What [Shooter] knows about one of the phone's cameras. */
data class CameraInfo(
    val id: String,
    val front: Boolean,
    val sensorOrientation: Int,
    val active: Box,
    val photoSize: PixelSize,
    val previewSizes: List<PixelSize>,
    val maxZoom: Float,
    val hasFlash: Boolean,
    val hasAutofocus: Boolean,
    val exposureRange: IntRange,
    val evPerStep: Float,
    val isoRange: IntRange,
    val manualSensor: Boolean,
    val faceDetect: Boolean,
    val focalLength: Float?,
    val aperture: Float?,
)

/** One camera of the phone, driven through Camera2: a preview on a SurfaceTexture with continuous
 *  autofocus, and photos made from bursts of full-size YUV frames.
 *
 *  A photo is a short burst with focus, white balance and exposure held still: the exposure is
 *  the auto-exposure's, made shorter (and the ISO higher) when it is longer than the hand allows
 *  ([takePhoto]'s limit). [Stack] then keeps the sharpest frame or, in dim light, stacks the
 *  frames into it to take the noise of the higher ISO back out. With the flash, it runs Android's
 *  precapture sequence first and takes one frame.
 *
 *  Everything Camera2 does happens on the "camera" thread; the stacking and the JPEG on the
 *  "develop" thread. The callbacks to the screen ([listener]) come from those threads, so the
 *  screen hands them to its main thread itself. */
class Shooter(
    private val manager: CameraManager,
    private val scratch: File,
    private val listener: Listener,
) {

    interface Listener {
        /** The camera is open and the preview runs. */
        fun onReady(info: CameraInfo)

        /** The shutter fired: the moment to play the sound. */
        fun onShutter()

        /** The burst is in; the photo is being made from [frames] frames. */
        fun onCaptured(frames: Int, stacking: Boolean)

        /** The JPEG of a photo, [width] × [height] as the sensor saw it. */
        fun onPhoto(jpeg: ByteArray, width: Int, height: Int)

        /** This photo failed, the camera still runs; [message] fits the screen. */
        fun onPhotoFailed(message: String)

        /** The camera failed or was taken away; [message] fits the screen. */
        fun onError(message: String)
    }

    init {
        Stack.trace = { Log.d(TAG, it) }
    }

    private val thread = HandlerThread("camera").apply { start() }
    private val handler = Handler(thread.looper)
    private val executor = Executor { handler.post(it) }
    private val develop = Executors.newSingleThreadExecutor { Thread(it, "develop") }
    private val pool = Executors.newFixedThreadPool(Runtime.getRuntime().availableProcessors().coerceIn(2, 8))

    private var info: CameraInfo? = null
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var frameReader: ImageReader? = null
    private var previewSurface: Surface? = null

    // The settings the preview runs with; every photo uses the same. Camera thread only.
    private var zoom = 1f
    private var exposure = 0
    private var flash = Flash.OFF
    private var faceRegion: Rect? = null
    private var faceSeenAt = 0L

    /** Bumped by every open and close, so a camera Android opens after the screen already let
     *  it go (onOpened arrives later than close) is closed at once instead of left running. */
    private var generation = 0
    private var warmed = false

    // What the preview's auto-exposure and autofocus last settled on. Camera thread only.
    private var aeExposureNs: Long? = null
    private var aeIso: Int? = null
    private var afState: Int? = null
    private var focusDistance: Float? = null
    private var flickerPeriodNs = 10_000_000L

    // A photo waiting for the flash's metering or for the focus to settle.
    private var waiting: Waiting? = null

    private class Waiting(val since: Long, val flash: Boolean, val start: () -> Unit)

    // The burst coming in. Camera thread only.
    private var burst: Burst? = null

    private class Burst(
        val generation: Int,
        val plan: ShotPlan,
        val orientation: Int,
        val quality: Int,
        val flash: Boolean,
        val startedAt: Long,
    ) {
        val frames = ArrayList<Frame>()
        var shutterPlayed = false
        var exposureNs: Long? = null
        var iso: Int? = null
    }

    /** All the cameras on the phone, back ones first. */
    fun cameras(): List<CameraInfo> = manager.cameraIdList.mapNotNull { id ->
        runCatching { describe(id) }.onFailure { Log.w(TAG, "camera $id: $it") }.getOrNull()
    }.sortedBy { it.front }

    private fun describe(id: String): CameraInfo {
        val c = manager.getCameraCharacteristics(id)
        val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
        // A camera that can shoot bursts lists its sizes slower than 20 frames a second apart, as
        // "high resolution": the thor2's back camera keeps its full 3264 × 2448 there.
        val yuvSizes = listOfNotNull(map.getOutputSizes(ImageFormat.YUV_420_888), map.getHighResolutionOutputSizes(ImageFormat.YUV_420_888))
            .flatMap { it.toList() }
            .map { PixelSize(it.width, it.height) }
        val previewSizes = map.getOutputSizes(SurfaceTexture::class.java).map { PixelSize(it.width, it.height) }
        val afModes = c.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: intArrayOf()
        val range = c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
        val step = c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)
        val iso = c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
        val capabilities = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: intArrayOf()
        val faces = c.get(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_FACE_DETECT_MODES) ?: intArrayOf()
        return CameraInfo(
            id = id,
            front = c.get(CameraCharacteristics.LENS_FACING) == CameraMetadata.LENS_FACING_FRONT,
            sensorOrientation = c.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90,
            active = Box.of(c.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)!!),
            photoSize = CameraMath.largestWithAspect(yuvSizes.map { PixelSize(it.width and 1.inv(), it.height and 1.inv()) })!!,
            previewSizes = previewSizes,
            maxZoom = c.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1f,
            hasFlash = c.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true,
            hasAutofocus = CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE in afModes,
            exposureRange = if (range != null) range.lower..range.upper else 0..0,
            evPerStep = step?.toFloat() ?: 0.5f,
            isoRange = if (iso != null) iso.lower..iso.upper else 100..800,
            manualSensor = CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR in capabilities,
            faceDetect = CameraMetadata.STATISTICS_FACE_DETECT_MODE_SIMPLE in faces,
            focalLength = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull(),
            aperture = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)?.firstOrNull(),
        )
    }

    /** Opens [camera] and starts its preview into [preview] (already sized to [previewSize]). */
    @SuppressLint("MissingPermission") // The screen asks for CAMERA before it opens anything.
    fun open(camera: CameraInfo, preview: SurfaceTexture, previewSize: PixelSize) = handler.post {
        closeNow()
        val opening = generation
        info = camera
        zoom = zoom.coerceAtMost(camera.maxZoom)
        exposure = exposure.coerceIn(camera.exposureRange)
        if (!camera.hasFlash) flash = Flash.OFF
        preview.setDefaultBufferSize(previewSize.width, previewSize.height)
        previewSurface = Surface(preview)
        if (!warmed) {
            warmed = true
            develop.execute {
                val t = SystemClock.elapsedRealtime()
                runCatching { Stack.warmUp() }.onFailure { Log.w(TAG, "warm-up: $it") }
                Log.d(TAG, "warmed up in ${SystemClock.elapsedRealtime() - t} ms")
            }
        }
        frameReader = ImageReader.newInstance(camera.photoSize.width, camera.photoSize.height, ImageFormat.YUV_420_888, 3).apply {
            setOnImageAvailableListener({ reader -> takeFrame(reader) }, handler)
        }
        try {
            manager.openCamera(camera.id, executor, object : CameraDevice.StateCallback() {
                override fun onOpened(opened: CameraDevice) {
                    if (opening != generation) {
                        opened.close()
                        return
                    }
                    device = opened
                    startSession(opened)
                }

                override fun onDisconnected(gone: CameraDevice) {
                    gone.close()
                    if (opening != generation) return
                    if (device == gone) device = null
                    listener.onError("Another app took the camera")
                }

                override fun onError(failed: CameraDevice, error: Int) {
                    failed.close()
                    if (opening != generation) return
                    if (device == failed) device = null
                    listener.onError(
                        when (error) {
                            ERROR_CAMERA_IN_USE, ERROR_MAX_CAMERAS_IN_USE -> "The camera is in use by another app"
                            ERROR_CAMERA_DISABLED -> "The camera is turned off on this phone"
                            else -> "The camera failed ($error)"
                        },
                    )
                }
            })
        } catch (e: CameraAccessException) {
            listener.onError("Can't open the camera: ${e.message}")
        } catch (e: SecurityException) {
            listener.onError("No access to the camera")
        }
    }

    private fun startSession(camera: CameraDevice) {
        val preview = previewSurface ?: return
        val frames = frameReader?.surface ?: return
        val config = SessionConfiguration(
            SessionConfiguration.SESSION_REGULAR,
            listOf(OutputConfiguration(preview), OutputConfiguration(frames)),
            executor,
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(configured: CameraCaptureSession) {
                    if (device != camera) {
                        configured.close()
                        return
                    }
                    session = configured
                    repeatPreview()
                    info?.let(listener::onReady)
                }

                override fun onConfigureFailed(failed: CameraCaptureSession) {
                    listener.onError("The camera refused the preview")
                }
            },
        )
        try {
            camera.createCaptureSession(config)
        } catch (e: CameraAccessException) {
            listener.onError("The camera failed: ${e.message}")
        }
    }

    /** Closes the camera; [open] starts it again. */
    fun close() = handler.post { closeNow() }

    /** Closes the camera and ends the camera thread for good. */
    fun release() {
        handler.post {
            closeNow()
            thread.quitSafely()
        }
        develop.shutdown()
        pool.shutdown()
    }

    private fun closeNow() {
        generation++
        waiting = null
        burst = null
        aeExposureNs = null
        aeIso = null
        afState = null
        focusDistance = null
        faceRegion = null
        runCatching { session?.close() }
        session = null
        runCatching { device?.close() }
        device = null
        frameReader?.close()
        frameReader = null
        previewSurface?.release()
        previewSurface = null
    }

    // ── Settings ────────────────────────────────────────────────────────────────────────────

    fun setZoom(value: Float) = handler.post {
        zoom = value
        faceRegion = null
        repeatPreview()
    }

    fun setExposure(value: Int) = handler.post {
        exposure = value
        repeatPreview()
    }

    fun setFlash(value: Flash) = handler.post {
        flash = if (info?.hasFlash == true) value else Flash.OFF
        repeatPreview()
    }

    /** Focuses once on the middle of the picture, then goes back to continuous autofocus. */
    fun refocus() = handler.post {
        val camera = info ?: return@post
        val s = session ?: return@post
        if (!camera.hasAutofocus) return@post
        try {
            val region = CameraMath.centerRegion(CameraMath.cropFor(camera.active, zoom)).toRect()
            val metering = arrayOf(MeteringRectangle(region, MeteringRectangle.METERING_WEIGHT_MAX - 1))
            val cancel = baseRequest(CameraDevice.TEMPLATE_PREVIEW) ?: return@post
            cancel.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_CANCEL)
            s.capture(cancel.build(), null, handler)
            val trigger = baseRequest(CameraDevice.TEMPLATE_PREVIEW) ?: return@post
            trigger.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_AUTO)
            trigger.set(CaptureRequest.CONTROL_AF_REGIONS, metering)
            trigger.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START)
            s.capture(trigger.build(), null, handler)
            // Back to continuous focus a little later, from where this one landed.
            handler.postDelayed({ repeatPreview() }, 2500)
        } catch (e: Exception) {
            Log.w(TAG, "refocus: $e")
        }
    }

    // ── Preview ─────────────────────────────────────────────────────────────────────────────

    private fun baseRequest(template: Int): CaptureRequest.Builder? {
        val camera = info ?: return null
        val d = device ?: return null
        return try {
            d.createCaptureRequest(template).apply {
                set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
                if (camera.hasAutofocus) set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                set(CaptureRequest.CONTROL_AE_MODE, aeMode())
                set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, exposure)
                set(CaptureRequest.SCALER_CROP_REGION, CameraMath.cropFor(camera.active, zoom).toRect())
                if (camera.faceDetect) set(CaptureRequest.STATISTICS_FACE_DETECT_MODE, CameraMetadata.STATISTICS_FACE_DETECT_MODE_SIMPLE)
                faceRegion?.let { face ->
                    // A face in the picture: expose and focus for it.
                    val metering = arrayOf(MeteringRectangle(face, MeteringRectangle.METERING_WEIGHT_MAX - 1))
                    set(CaptureRequest.CONTROL_AE_REGIONS, metering)
                    if (camera.hasAutofocus) set(CaptureRequest.CONTROL_AF_REGIONS, metering)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "request: $e")
            null
        }
    }

    private fun aeMode(): Int = when (flash) {
        Flash.OFF -> CameraMetadata.CONTROL_AE_MODE_ON
        Flash.AUTO -> CameraMetadata.CONTROL_AE_MODE_ON_AUTO_FLASH
        Flash.ON -> CameraMetadata.CONTROL_AE_MODE_ON_ALWAYS_FLASH
    }

    private val previewCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(s: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
            remember(result)
            followFaces(result)
            val w = waiting ?: return
            val waited = SystemClock.elapsedRealtime() - w.since
            val ready = if (w.flash) {
                val ae = result.get(CaptureResult.CONTROL_AE_STATE)
                // The first results after the trigger may still show the state before it.
                waited > 150 && (ae == null || ae == CaptureResult.CONTROL_AE_STATE_CONVERGED ||
                    ae == CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED || ae == CaptureResult.CONTROL_AE_STATE_LOCKED)
            } else {
                afState != CaptureResult.CONTROL_AF_STATE_PASSIVE_SCAN
            }
            if (ready || waited > (if (w.flash) 1500 else 800)) {
                waiting = null
                w.start()
            }
        }
    }

    private fun remember(result: TotalCaptureResult) {
        result.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.let { aeExposureNs = it }
        result.get(CaptureResult.SENSOR_SENSITIVITY)?.let { aeIso = it }
        afState = result.get(CaptureResult.CONTROL_AF_STATE)
        result.get(CaptureResult.LENS_FOCUS_DISTANCE)?.let { focusDistance = it }
        when (result.get(CaptureResult.STATISTICS_SCENE_FLICKER)) {
            CameraMetadata.STATISTICS_SCENE_FLICKER_60HZ -> flickerPeriodNs = 8_333_333L
            CameraMetadata.STATISTICS_SCENE_FLICKER_50HZ -> flickerPeriodNs = 10_000_000L
        }
    }

    /** Meters on the biggest face while there is one; a second without faces lets it go. */
    private fun followFaces(result: TotalCaptureResult) {
        if (info?.faceDetect != true) return
        val now = SystemClock.elapsedRealtime()
        val face = result.get(CaptureResult.STATISTICS_FACES)
            ?.filter { it.score >= 50 }
            ?.maxByOrNull { it.bounds.width() * it.bounds.height() }
            ?.bounds
        val current = faceRegion
        if (face != null) {
            faceSeenAt = now
            // Only a face that moved noticeably is worth a new request.
            if (current == null || CameraMath.moved(Box.of(current), Box.of(face), 0.25f)) {
                faceRegion = Rect(face)
                repeatPreview()
            }
        } else if (current != null && now - faceSeenAt > 1000) {
            faceRegion = null
            repeatPreview()
        }
    }

    private fun repeatPreview() {
        val s = session ?: return
        val preview = previewSurface ?: return
        val request = baseRequest(CameraDevice.TEMPLATE_PREVIEW) ?: return
        request.addTarget(preview)
        try {
            s.setRepeatingRequest(request.build(), previewCallback, handler)
        } catch (e: Exception) {
            Log.w(TAG, "preview: $e")
        }
    }

    // ── Photos ──────────────────────────────────────────────────────────────────────────────

    /** Takes a photo, written with [orientation] and [quality], with no frame longer than
     *  [limitNs]; it arrives in [Listener.onPhoto]. */
    fun takePhoto(orientation: Int, quality: Int, limitNs: Long) = handler.post {
        val s = session ?: return@post
        val camera = info ?: return@post
        if (burst != null || waiting != null) return@post
        if (flash != Flash.OFF) {
            // With the flash: let the camera meter with a pre-flash first, then one frame.
            val trigger = baseRequest(CameraDevice.TEMPLATE_PREVIEW) ?: return@post
            previewSurface?.let(trigger::addTarget)
            trigger.set(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER, CameraMetadata.CONTROL_AE_PRECAPTURE_TRIGGER_START)
            waiting = Waiting(SystemClock.elapsedRealtime(), flash = true) {
                shootBurst(ShotPlan(frames = 1, merge = false, exposureNs = null, iso = null), orientation, quality, flashing = true)
            }
            try {
                s.capture(trigger.build(), previewCallback, handler)
            } catch (e: Exception) {
                Log.w(TAG, "precapture: $e")
                waiting?.start?.invoke()
                waiting = null
            }
            return@post
        }
        val plan = if (camera.manualSensor) ShotPlan.of(aeExposureNs, aeIso, limitNs, camera.isoRange, flickerPeriodNs)
        else ShotPlan(frames = 3, merge = false, exposureNs = null, iso = null)
        Log.i(TAG, "shot: ae ${aeExposureNs?.let { it / 1000 }} µs iso $aeIso, limit ${limitNs / 1000} µs → $plan")
        val start = { shootBurst(plan, orientation, quality, flashing = false) }
        if (afState == CaptureResult.CONTROL_AF_STATE_PASSIVE_SCAN) {
            // Still focusing: the burst waits for it (the preview's results end the wait).
            waiting = Waiting(SystemClock.elapsedRealtime(), flash = false, start)
        } else {
            start()
        }
    }

    private fun shootBurst(plan: ShotPlan, orientation: Int, quality: Int, flashing: Boolean) {
        val s = session ?: return
        val camera = info ?: return
        val frames = frameReader?.surface ?: return
        val requests = (0 until plan.frames).mapNotNull {
            baseRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)?.apply {
                addTarget(frames)
                set(CaptureRequest.CONTROL_CAPTURE_INTENT, CameraMetadata.CONTROL_CAPTURE_INTENT_STILL_CAPTURE)
                set(CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY)
                set(CaptureRequest.EDGE_MODE, CameraMetadata.EDGE_MODE_HIGH_QUALITY)
                if (plan.frames > 1) {
                    // The frames of a burst must match: colour and focus held where they are.
                    set(CaptureRequest.CONTROL_AWB_LOCK, true)
                    val distance = focusDistance
                    if (camera.hasAutofocus && camera.manualSensor && distance != null) {
                        set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
                        set(CaptureRequest.LENS_FOCUS_DISTANCE, distance)
                    }
                }
                if (plan.manual) {
                    set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
                    set(CaptureRequest.SENSOR_EXPOSURE_TIME, plan.exposureNs!!)
                    set(CaptureRequest.SENSOR_SENSITIVITY, plan.iso!!)
                    set(CaptureRequest.SENSOR_FRAME_DURATION, plan.exposureNs)
                } else if (!flashing) {
                    set(CaptureRequest.CONTROL_AE_LOCK, true)
                }
            }?.build()
        }
        if (requests.isEmpty()) return
        val b = Burst(generation, plan, orientation, quality, flashing, SystemClock.elapsedRealtime())
        burst = b
        try {
            s.captureBurst(
                requests,
                object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureStarted(s: CameraCaptureSession, r: CaptureRequest, timestamp: Long, frameNumber: Long) {
                        if (!b.shutterPlayed) {
                            b.shutterPlayed = true
                            listener.onShutter()
                        }
                    }

                    override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, result: TotalCaptureResult) {
                        if (b.exposureNs == null) {
                            b.exposureNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME)
                            b.iso = result.get(CaptureResult.SENSOR_SENSITIVITY)
                        }
                        // A flash photo leaves the exposure locked on the flash: let it go.
                        if (flashing) repeatPreview()
                    }

                    override fun onCaptureFailed(s: CameraCaptureSession, r: CaptureRequest, failure: android.hardware.camera2.CaptureFailure) {
                        Log.w(TAG, "frame failed: ${failure.reason}")
                    }
                },
                handler,
            )
        } catch (e: Exception) {
            Log.w(TAG, "burst: $e")
            burst = null
            listener.onPhotoFailed("The camera didn't take the photo")
            return
        }
        // Frames that never come: develop what did arrive.
        val patience = 3000L + plan.frames * ((plan.exposureNs ?: 50_000_000L) / 1_000_000L) * 2
        handler.postDelayed({ if (burst === b) finishBurst(b) }, patience)
    }

    private fun takeFrame(reader: ImageReader) {
        val image = runCatching { reader.acquireNextImage() }.getOrNull() ?: return
        try {
            val b = burst ?: return
            if (b.generation != generation) return
            b.frames += Develop.frameOf(image)
            if (b.frames.size >= b.plan.frames) finishBurst(b)
        } catch (e: Exception) {
            Log.w(TAG, "frame: $e")
        } finally {
            image.close()
        }
    }

    private fun finishBurst(b: Burst) {
        if (burst !== b) return
        burst = null
        val frames = b.frames.toList()
        if (frames.isEmpty()) {
            listener.onPhotoFailed("The camera didn't take the photo")
            return
        }
        val captureMs = SystemClock.elapsedRealtime() - b.startedAt
        listener.onCaptured(frames.size, b.plan.merge && frames.size > 1)
        val camera = info
        develop.execute {
            try {
                val t0 = SystemClock.elapsedRealtime()
                val sharpness = frames.map(Stack::sharpness)
                val chosen = Stack.choose(sharpness)
                val ref = frames[chosen[0]]
                val stacked = if (b.plan.merge && chosen.size > 1) {
                    val ref4 = Stack.shrink(ref, 4)
                    val others = chosen.drop(1).map { frames[it] }
                    val fields = pool.invokeAll(others.map { o -> java.util.concurrent.Callable { Stack.align(ref, ref4, o) } }).map { it.get() }
                    val t1 = SystemClock.elapsedRealtime()
                    val merged = Stack.merge(ref, others, fields, pool)
                    Log.i(TAG, "aligned in ${t1 - t0} ms, merged in ${SystemClock.elapsedRealtime() - t1} ms")
                    merged
                } else {
                    ref
                }
                val t2 = SystemClock.elapsedRealtime()
                val facts = ShotFacts(
                    exposureNs = b.exposureNs ?: b.plan.exposureNs,
                    iso = b.iso ?: b.plan.iso,
                    frames = frames.size,
                    stacked = if (stacked === ref) 1 else chosen.size,
                    flash = b.flash,
                    focalLength = camera?.focalLength,
                    aperture = camera?.aperture,
                )
                val jpeg = Develop.withExif(Develop.jpeg(stacked, b.quality), scratch, b.orientation, stacked.width, stacked.height, facts)
                Log.i(
                    TAG,
                    "photo: ${frames.size} frames in $captureMs ms, sharpness ${sharpness.map { it.toInt() }}, " +
                        "luma ${"%.0f".format(Stack.meanLuma(ref))}, stacked ${facts.stacked}, jpeg ${SystemClock.elapsedRealtime() - t2} ms, " +
                        "total ${SystemClock.elapsedRealtime() - t0} ms",
                )
                listener.onPhoto(jpeg, stacked.width, stacked.height)
            } catch (e: Throwable) {
                Log.e(TAG, "develop", e)
                listener.onPhotoFailed("The photo couldn't be made")
            }
        }
    }
}
