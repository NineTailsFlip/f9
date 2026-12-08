package dev.f9

import android.annotation.SuppressLint
import android.graphics.ImageFormat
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
import java.util.concurrent.Executor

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
)

/** One camera of the phone, driven through Camera2: a preview on a SurfaceTexture, continuous
 *  autofocus, and full-size JPEGs.
 *
 *  Everything Camera2 does happens on the "camera" thread; the callbacks to the screen ([listener])
 *  are posted from there too, so the screen hands them to its main thread itself. A photo is taken
 *  without waiting for a fresh metering when the flash isn't going to fire: preview's continuous
 *  autofocus and exposure are already settled, and the HAL may hand back a frame it already has
 *  (ENABLE_ZSL). With the flash, it runs Android's precapture sequence first. */
class Shooter(private val manager: CameraManager, private val listener: Listener) {

    interface Listener {
        /** The camera is open and the preview runs. */
        fun onReady(info: CameraInfo)

        /** The shutter fired: the moment to play the sound. */
        fun onShutter()

        /** The JPEG of a photo, [width] × [height] as the sensor saw it. */
        fun onPhoto(jpeg: ByteArray, width: Int, height: Int)

        /** The camera failed or was taken away; [message] fits the screen. */
        fun onError(message: String)
    }

    private val thread = HandlerThread("camera").apply { start() }
    private val handler = Handler(thread.looper)
    private val executor = Executor { handler.post(it) }

    private var info: CameraInfo? = null
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var jpegReader: ImageReader? = null
    private var previewSurface: Surface? = null

    // The settings the preview runs with; every photo uses the same. Camera thread only.
    private var zoom = 1f
    private var exposure = 0
    private var flash = Flash.OFF

    /** Bumped by every open and close, so a camera Android opens after the screen already let
     *  it go (onOpened arrives later than close) is closed at once instead of left running. */
    private var generation = 0

    private var jpegOrientation = 0
    private var jpegQuality = 95
    private var waitingForPrecapture = false
    private var precaptureStartedAt = 0L

    /** All the cameras on the phone, back ones first. */
    fun cameras(): List<CameraInfo> = manager.cameraIdList.mapNotNull { id ->
        runCatching { describe(id) }.onFailure { Log.w(TAG, "camera $id: $it") }.getOrNull()
    }.sortedBy { it.front }

    private fun describe(id: String): CameraInfo {
        val c = manager.getCameraCharacteristics(id)
        val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
        // A camera that can shoot bursts lists its sizes slower than 20 frames a second apart, as
        // "high resolution": the thor2's back camera keeps its full 3264 × 2448 there.
        val jpegSizes = listOfNotNull(map.getOutputSizes(ImageFormat.JPEG), map.getHighResolutionOutputSizes(ImageFormat.JPEG))
            .flatMap { it.toList() }
            .map { PixelSize(it.width, it.height) }
        val previewSizes = map.getOutputSizes(SurfaceTexture::class.java).map { PixelSize(it.width, it.height) }
        val afModes = c.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: intArrayOf()
        val range = c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
        val step = c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)
        return CameraInfo(
            id = id,
            front = c.get(CameraCharacteristics.LENS_FACING) == CameraMetadata.LENS_FACING_FRONT,
            sensorOrientation = c.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90,
            active = Box.of(c.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)!!),
            photoSize = CameraMath.largestWithAspect(jpegSizes)!!,
            previewSizes = previewSizes,
            maxZoom = c.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1f,
            hasFlash = c.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true,
            hasAutofocus = CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE in afModes,
            exposureRange = if (range != null) range.lower..range.upper else 0..0,
            evPerStep = step?.toFloat() ?: 0.5f,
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
        jpegReader = ImageReader.newInstance(camera.photoSize.width, camera.photoSize.height, ImageFormat.JPEG, 2).apply {
            setOnImageAvailableListener({ reader -> deliverJpeg(reader) }, handler)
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
        val jpeg = jpegReader?.surface ?: return
        val config = SessionConfiguration(
            SessionConfiguration.SESSION_REGULAR,
            listOf(OutputConfiguration(preview), OutputConfiguration(jpeg)),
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
    }

    private fun closeNow() {
        generation++
        waitingForPrecapture = false
        runCatching { session?.close() }
        session = null
        runCatching { device?.close() }
        device = null
        jpegReader?.close()
        jpegReader = null
        previewSurface?.release()
        previewSurface = null
    }

    // ── Settings ────────────────────────────────────────────────────────────────────────────

    fun setZoom(value: Float) = handler.post {
        zoom = value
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

    // ── Preview and photos ──────────────────────────────────────────────────────────────────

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
            if (!waitingForPrecapture) return
            val ae = result.get(CaptureResult.CONTROL_AE_STATE)
            val done = ae == null || ae == CaptureResult.CONTROL_AE_STATE_CONVERGED ||
                ae == CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED || ae == CaptureResult.CONTROL_AE_STATE_LOCKED
            val tooLong = SystemClock.elapsedRealtime() - precaptureStartedAt > 1500
            // The first results after the trigger may still show the state before it.
            val settled = SystemClock.elapsedRealtime() - precaptureStartedAt > 150
            if ((done && settled) || tooLong) {
                waitingForPrecapture = false
                captureStill()
            }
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

    /** Takes a photo, written with [orientation] and [quality]; it arrives in [Listener.onPhoto]. */
    fun takePhoto(orientation: Int, quality: Int) = handler.post {
        val s = session ?: return@post
        jpegOrientation = orientation
        jpegQuality = quality
        if (flash == Flash.OFF) {
            captureStill()
            return@post
        }
        // With the flash: let the camera meter with a pre-flash first, then shoot.
        val trigger = baseRequest(CameraDevice.TEMPLATE_PREVIEW) ?: return@post
        previewSurface?.let(trigger::addTarget)
        trigger.set(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER, CameraMetadata.CONTROL_AE_PRECAPTURE_TRIGGER_START)
        try {
            precaptureStartedAt = SystemClock.elapsedRealtime()
            waitingForPrecapture = true
            s.capture(trigger.build(), previewCallback, handler)
        } catch (e: Exception) {
            waitingForPrecapture = false
            Log.w(TAG, "precapture: $e")
            captureStill()
        }
    }

    private fun captureStill() {
        val s = session ?: return
        val jpeg = jpegReader?.surface ?: return
        val request = baseRequest(CameraDevice.TEMPLATE_STILL_CAPTURE) ?: return
        request.addTarget(jpeg)
        request.set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation)
        request.set(CaptureRequest.JPEG_QUALITY, jpegQuality.toByte())
        if (flash == Flash.OFF) request.set(CaptureRequest.CONTROL_ENABLE_ZSL, true)
        try {
            s.capture(
                request.build(),
                object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureStarted(s: CameraCaptureSession, r: CaptureRequest, timestamp: Long, frameNumber: Long) {
                        listener.onShutter()
                    }

                    override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, result: TotalCaptureResult) {
                        // A flash photo leaves the exposure locked on the flash: let it go.
                        if (flash != Flash.OFF) repeatPreview()
                    }
                },
                handler,
            )
        } catch (e: Exception) {
            Log.w(TAG, "capture: $e")
            listener.onError("The camera didn't take the photo")
        }
    }

    private fun deliverJpeg(reader: ImageReader) {
        val image = runCatching { reader.acquireNextImage() }.getOrNull() ?: return
        try {
            val buffer = image.planes[0].buffer
            val bytes = ByteArray(buffer.remaining())
            buffer.get(bytes)
            listener.onPhoto(bytes, image.width, image.height)
        } finally {
            image.close()
        }
    }
}
