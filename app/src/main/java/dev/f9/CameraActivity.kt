package dev.f9

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraManager
import android.media.ExifInterface
import android.media.MediaActionSound
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.provider.Settings
import android.view.Gravity
import android.view.KeyEvent
import android.view.OrientationEventListener
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import java.io.ByteArrayInputStream
import java.util.concurrent.Executors
import life.furrer.nine.core.settings.openNineSettings
import life.furrer.nine.core.ui.Dimens
import life.furrer.nine.core.ui.HintBar
import life.furrer.nine.core.ui.LongPressKey
import life.furrer.nine.core.ui.MenuItem
import life.furrer.nine.core.ui.MenuSheet
import life.furrer.nine.core.ui.NineActivity
import life.furrer.nine.core.ui.Palette
import life.furrer.nine.core.ui.PermissionScreen
import life.furrer.nine.core.ui.dp

private const val REQUEST_CAMERA = 1
private const val NOTE_MS = 2500L
private const val RETURNED_PICTURE_SIDE = 320

/** The camera: the picture fills the screen at the photo's shape, OK takes a photo.
 *
 *  Up/Down zoom, Left/Right make it lighter or darker, "5" focuses on the middle, "1" the flash,
 *  "2" the self-timer, "3" the other camera, "#" the grid, "0" the last photo. The camera key and
 *  the volume keys shoot too.
 *
 *  Opened by another app to take one photo (IMAGE_CAPTURE), it shows the photo after the shot:
 *  OK hands it over, Back takes another. Opened from the lock screen (the *_SECURE actions), it
 *  shows over it and leaves the gallery and Settings out. */
class CameraActivity : NineActivity(), Shooter.Listener {

    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()

    private lateinit var shooter: Shooter
    private lateinit var preview: TextureView
    private lateinit var frame: PhotoFrame
    private lateinit var grid: GridView
    private lateinit var countdownView: TextView
    private lateinit var statusView: TextView
    private lateinit var noteView: TextView
    private lateinit var reviewView: ImageView
    private lateinit var hintBar: HintBar
    private lateinit var menuSheet: MenuSheet
    private lateinit var permissionScreen: PermissionScreen
    private lateinit var orientationListener: OrientationEventListener
    private lateinit var shake: ShakeMeter
    private val sound = MediaActionSound()

    private var cameras: List<CameraInfo> = emptyList()
    private var camera: CameraInfo? = null
    private var ready = false
    private var resumed = false
    private var deviceOrientation = 0
    private var zoomSteps = listOf(1f)
    private var zoomIndex = 0
    /** Exposure compensation, in the camera's steps. */
    private var exposure = 0
    private var countdown = 0
    private var busy = false
    /** Counts the shots, so a late callback of an older one is told apart. */
    private var shots = 0
    private var lastPhoto: Uri? = null
    private var askedOnce = false

    /** Taking one photo for another app: where to put it (null: hand back a small picture). */
    private var forAnotherApp = false
    private var outputUri: Uri? = null
    private var review: ByteArray? = null
    private var secure = false

    private val starKey = LongPressKey(::openMenu) { if (!secure && !forAnotherApp) openNineSettings() }

    private val tick = object : Runnable {
        override fun run() {
            countdown--
            if (countdown <= 0) {
                countdownView.visibility = View.GONE
                shoot()
            } else {
                countdownView.text = countdown.toString()
                main.postDelayed(this, 1000)
            }
            updateHint()
        }
    }

    private val clearNote = Runnable { noteView.visibility = View.GONE }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val action = intent.action
        secure = action == MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA_SECURE || action == MediaStore.ACTION_IMAGE_CAPTURE_SECURE
        forAnotherApp = action == MediaStore.ACTION_IMAGE_CAPTURE || action == MediaStore.ACTION_IMAGE_CAPTURE_SECURE
        outputUri = if (forAnotherApp) intent.getParcelableExtra(MediaStore.EXTRA_OUTPUT, Uri::class.java) else null
        if (secure) setShowWhenLocked(true)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        shooter = Shooter(getSystemService(CameraManager::class.java), cacheDir, this)
        shake = ShakeMeter(this, main)
        sound.load(MediaActionSound.SHUTTER_CLICK)
        buildViews()

        orientationListener = object : OrientationEventListener(this) {
            override fun onOrientationChanged(degrees: Int) {
                deviceOrientation = CameraMath.roundOrientation(degrees, deviceOrientation)
            }
        }
    }

    private fun buildViews() {
        preview = TextureView(this).apply {
            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) = openCamera()
                override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) = Unit
                override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                    closeCamera()
                    return true
                }
                override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
            }
        }
        grid = GridView(this)
        countdownView = TextView(this).apply {
            textSize = 96f
            gravity = Gravity.CENTER
            setTextColor(Palette.WHITE)
            setShadowLayer(12f, 0f, 0f, Palette.BLACK)
            visibility = View.GONE
        }
        reviewView = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(Palette.BLACK)
            visibility = View.GONE
        }
        val full = { FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT) }
        frame = PhotoFrame(this).apply {
            addView(preview, full())
            addView(grid, full())
            addView(countdownView, full())
        }
        statusView = TextView(this).apply {
            textSize = Dimens.META_SP
            setTextColor(Palette.WHITE)
            setShadowLayer(4f, 0f, 0f, Palette.BLACK)
            setPadding(dp(Dimens.SIDE_PADDING_DP), dp(6), dp(Dimens.SIDE_PADDING_DP), dp(6))
        }
        noteView = TextView(this).apply {
            textSize = 14f
            gravity = Gravity.CENTER
            setTextColor(Palette.WHITE)
            setBackgroundColor(0xB3000000.toInt())
            setPadding(dp(Dimens.SIDE_PADDING_DP), dp(10), dp(Dimens.SIDE_PADDING_DP), dp(10))
            visibility = View.GONE
        }
        val stage = FrameLayout(this).apply {
            setBackgroundColor(Palette.BLACK)
            addView(frame, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
            addView(reviewView, full())
            addView(statusView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP))
            addView(noteView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        }
        hintBar = HintBar(this)
        menuSheet = MenuSheet(this)
        permissionScreen = PermissionScreen(this).apply {
            onGrant = ::askForCamera
            onLeave = ::finish
        }
        setContentView(
            FrameLayout(this).apply {
                setBackgroundColor(Palette.BLACK)
                addView(
                    LinearLayout(this@CameraActivity).apply {
                        orientation = LinearLayout.VERTICAL
                        addView(stage, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
                        addView(hintBar)
                    },
                    full(),
                )
                addView(menuSheet, full())
                addView(permissionScreen, full())
            },
        )
        grid.visibility = if (Prefs.grid(this)) View.VISIBLE else View.GONE
        updateStatus()
        updateHint()
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        orientationListener.enable()
        shake.start()
        // Settings may have changed the grid.
        grid.visibility = if (Prefs.grid(this)) View.VISIBLE else View.GONE
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            permissionScreen.show(
                "The camera needs access to the camera.\n\n" +
                    "Photos go to DCIM/Camera, where the gallery and every app find them. " +
                    "Nothing leaves the phone.",
            )
        } else {
            permissionScreen.hide()
            openCamera()
        }
    }

    override fun onPause() {
        super.onPause()
        resumed = false
        orientationListener.disable()
        shake.stop()
        cancelCountdown()
        starKey.reset()
        closeCamera()
    }

    override fun onDestroy() {
        super.onDestroy()
        main.removeCallbacksAndMessages(null)
        shooter.release()
        io.shutdown()
        sound.release()
    }

    // ── Camera ──────────────────────────────────────────────────────────────────────────────

    private fun askForCamera() {
        val permanentlyDenied = askedOnce && !shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)
        if (permanentlyDenied && !secure) {
            // Android no longer asks: the app's page in the phone's settings is the only way.
            runCatching { startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))) }
            return
        }
        askedOnce = true
        requestPermissions(arrayOf(Manifest.permission.CAMERA), REQUEST_CAMERA)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_CAMERA && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            permissionScreen.hide()
            openCamera()
        }
    }

    private fun openCamera() {
        if (!resumed || ready || review != null) return
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return
        val texture = preview.surfaceTexture ?: return
        if (cameras.isEmpty()) cameras = runCatching { shooter.cameras() }.getOrDefault(emptyList())
        val wanted = Prefs.front(this)
        val chosen = cameras.firstOrNull { it.front == wanted } ?: cameras.firstOrNull()
        if (chosen == null) {
            note("This phone has no camera Android can use", sticky = true)
            return
        }
        camera = chosen
        frame.aspect = chosen.photoSize.width.toFloat() / chosen.photoSize.height
        zoomSteps = CameraMath.zoomSteps(chosen.maxZoom)
        zoomIndex = zoomIndex.coerceAtMost(zoomSteps.size - 1)
        val longSide = maxOf(preview.width, preview.height, resources.displayMetrics.heightPixels / 2)
        val size = CameraMath.previewSize(chosen.previewSizes, longSide) ?: chosen.photoSize
        ready = true
        shooter.setZoom(zoomSteps[zoomIndex])
        shooter.setFlash(Prefs.flash(this))
        shooter.open(chosen, texture, size)
        updateStatus()
        updateHint()
    }

    private fun closeCamera() {
        if (!ready) return
        ready = false
        busy = false
        shake.cancelWait()
        shooter.close()
    }

    override fun onReady(info: CameraInfo) = runOnUiThread {
        noteView.visibility = View.GONE
        updateHint()
    }

    override fun onShutter() {
        if (Prefs.shutterSound(this)) sound.play(MediaActionSound.SHUTTER_CLICK)
        runOnUiThread { flashScreen() }
    }

    override fun onCaptured(frames: Int, stacking: Boolean) = runOnUiThread {
        // The camera is free again; the photo is being made from the frames.
        hintBar.setText(if (stacking) "stacking $frames frames…" else "developing…")
    }

    override fun onPhotoFailed(message: String) = runOnUiThread {
        busy = false
        note(message)
    }

    override fun onPhoto(jpeg: ByteArray, width: Int, height: Int) {
        runOnUiThread { busy = false }
        if (forAnotherApp) {
            runOnUiThread { showReview(jpeg) }
            return
        }
        io.execute {
            val uri = PhotoStore.save(applicationContext, jpeg, width, height)
            main.post {
                if (uri == null) {
                    note("Couldn't save the photo")
                } else {
                    lastPhoto = uri
                    hintBar.setText("saved · 0 view")
                    main.postDelayed(::updateHint, NOTE_MS)
                }
            }
        }
    }

    override fun onError(message: String) = runOnUiThread {
        busy = false
        ready = false
        note(message, sticky = true)
    }

    /** A short blink of the picture, so the shot is seen as well as heard. */
    private fun flashScreen() {
        preview.alpha = 0.3f
        preview.animate().alpha(1f).setDuration(200).start()
    }

    // ── Shooting ────────────────────────────────────────────────────────────────────────────

    private fun shootOrCount() {
        if (!ready || busy || review != null) return
        val seconds = Prefs.timer(this)
        if (seconds == 0) {
            shoot()
        } else {
            countdown = seconds
            countdownView.text = seconds.toString()
            countdownView.visibility = View.VISIBLE
            main.postDelayed(tick, 1000)
            updateHint()
        }
    }

    /** Shoots at the first calm moment after the key (the press itself shakes the phone), with
     *  exposures no longer than that calm allows. */
    private fun shoot() {
        if (camera == null || !ready || busy) return
        busy = true
        val shot = ++shots
        hintBar.setText("hold still…")
        shake.whenSteady { level ->
            val cam = camera
            if (shot != shots || !ready || cam == null) return@whenSteady
            shooter.takePhoto(
                CameraMath.jpegOrientation(cam.sensorOrientation, deviceOrientation, cam.front),
                Prefs.quality(this),
                SteadyRules.exposureLimitNs(level),
            )
        }
        // Never stuck: a photo that doesn't come back frees the shutter again.
        main.postDelayed({ if (shot == shots && busy) { busy = false; updateHint() } }, 15_000)
    }

    private fun cancelCountdown(): Boolean {
        if (countdown <= 0) return false
        countdown = 0
        main.removeCallbacks(tick)
        countdownView.visibility = View.GONE
        updateHint()
        return true
    }

    // ── Another app's photo ─────────────────────────────────────────────────────────────────

    private fun showReview(jpeg: ByteArray) {
        review = jpeg
        val side = maxOf(resources.displayMetrics.widthPixels, resources.displayMetrics.heightPixels)
        reviewView.setImageBitmap(decodeUpright(jpeg, side))
        reviewView.visibility = View.VISIBLE
        closeCamera()
        updateHint()
    }

    private fun retake() {
        review = null
        reviewView.setImageDrawable(null)
        reviewView.visibility = View.GONE
        openCamera()
    }

    private fun handOver() {
        val jpeg = review ?: return
        val target = outputUri
        hintBar.setText("handing over…")
        io.execute {
            val result = if (target != null) {
                if (PhotoStore.writeTo(applicationContext, target, jpeg)) Intent().setData(target) else null
            } else {
                // No place given: Android's convention is a small picture in "data".
                Intent().putExtra("data", decodeUpright(jpeg, RETURNED_PICTURE_SIDE))
            }
            main.post {
                if (result == null) {
                    note("The other app's file couldn't be written")
                    updateHint()
                } else {
                    setResult(RESULT_OK, result)
                    finish()
                }
            }
        }
    }

    /** [jpeg] decoded to about [longSide] pixels, turned upright by its EXIF orientation. */
    private fun decodeUpright(jpeg: ByteArray, longSide: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, bounds)
        val options = BitmapFactory.Options().apply { inSampleSize = CameraMath.sampleSize(bounds.outWidth, bounds.outHeight, longSide) }
        val bitmap = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, options) ?: return null
        val degrees = runCatching {
            when (ExifInterface(ByteArrayInputStream(jpeg)).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                ExifInterface.ORIENTATION_ROTATE_90 -> 90
                ExifInterface.ORIENTATION_ROTATE_180 -> 180
                ExifInterface.ORIENTATION_ROTATE_270 -> 270
                else -> 0
            }
        }.getOrDefault(0)
        if (degrees == 0) return bitmap
        val turn = Matrix().apply { postRotate(degrees.toFloat()) }
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, turn, true)
    }

    // ── Settings on the keys ────────────────────────────────────────────────────────────────

    private fun zoom(direction: Int) {
        val next = (zoomIndex + direction).coerceIn(0, zoomSteps.size - 1)
        if (next == zoomIndex) return
        zoomIndex = next
        shooter.setZoom(zoomSteps[next])
        updateStatus()
    }

    private fun light(direction: Int) {
        val cam = camera ?: return
        val next = (exposure + direction).coerceIn(cam.exposureRange)
        if (next == exposure) return
        exposure = next
        shooter.setExposure(next)
        updateStatus()
    }

    private fun cycleFlash() {
        if (camera?.hasFlash != true) {
            hintBar.setText("this camera has no flash")
            return
        }
        val next = Flash.entries[(Prefs.flash(this).ordinal + 1) % Flash.entries.size]
        Prefs.setFlash(this, next)
        shooter.setFlash(next)
        updateStatus()
    }

    private fun cycleTimer() {
        val next = Prefs.TIMERS[(Prefs.TIMERS.indexOf(Prefs.timer(this)) + 1) % Prefs.TIMERS.size]
        Prefs.setTimer(this, next)
        updateStatus()
    }

    private fun switchCamera() {
        if (cameras.size < 2) {
            hintBar.setText("this phone has one camera")
            return
        }
        Prefs.setFront(this, !(camera?.front ?: false))
        zoomIndex = 0
        exposure = 0
        shooter.setExposure(0)
        closeCamera()
        openCamera()
    }

    private fun toggleGrid() {
        val on = !Prefs.grid(this)
        Prefs.setGrid(this, on)
        grid.visibility = if (on) View.VISIBLE else View.GONE
    }

    private fun refocus() {
        if (camera?.hasAutofocus != true) {
            hintBar.setText("this camera has fixed focus")
            return
        }
        shooter.refocus()
        hintBar.setText("focusing on the middle")
        main.postDelayed(::updateHint, 1500)
    }

    private fun openLastPhoto() {
        if (secure || forAnotherApp) return
        val known = lastPhoto
        io.execute {
            val uri = known ?: PhotoStore.newest(applicationContext)
            main.post {
                if (uri == null) {
                    hintBar.setText("no photos yet")
                    return@post
                }
                try {
                    startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "image/jpeg").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
                } catch (e: ActivityNotFoundException) {
                    hintBar.setText("no gallery on this phone")
                }
            }
        }
    }

    // ── Screen ──────────────────────────────────────────────────────────────────────────────

    private fun updateStatus() {
        val cam = camera
        val parts = listOfNotNull(
            "front".takeIf { cam?.front == true },
            Prefs.flash(this).takeIf { cam?.hasFlash == true && it != Flash.OFF }?.let { "flash ${it.label}" },
            Prefs.timer(this).takeIf { it > 0 }?.let { "timer $it s" },
            cam?.let { CameraMath.exposureLabel(exposure, it.evPerStep) }?.takeIf { it.isNotEmpty() },
            CameraMath.zoomLabel(zoomSteps.getOrElse(zoomIndex) { 1f }).takeIf { it.isNotEmpty() },
        )
        statusView.text = parts.joinToString(" · ")
        statusView.visibility = if (parts.isEmpty() || review != null) View.GONE else View.VISIBLE
    }

    private fun updateHint() {
        hintBar.setText(
            when {
                review != null -> "ok use this photo · ‹ take another"
                countdown > 0 -> "${countdown}… · ok or ‹ cancel"
                !ready -> "‹ back"
                else -> "ok shoot · ↑↓ zoom · ←→ light · * menu"
            },
        )
        statusView.visibility = if (review != null || statusView.text.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun note(text: String, sticky: Boolean = false) {
        noteView.text = text
        noteView.visibility = View.VISIBLE
        main.removeCallbacks(clearNote)
        if (!sticky) main.postDelayed(clearNote, NOTE_MS)
        updateHint()
    }

    // ── Keys ────────────────────────────────────────────────────────────────────────────────

    private fun isShutterKey(keyCode: Int) = keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER ||
        keyCode == KeyEvent.KEYCODE_CAMERA || keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (permissionScreen.handleKeyDown(keyCode)) return true
        if (menuSheet.handleKeyDown(keyCode, event)) return true
        if (review != null) {
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> handOver()
                KeyEvent.KEYCODE_BACK -> retake()
                else -> if (!isShutterKey(keyCode)) return super.onKeyDown(keyCode, event)
            }
            return true
        }
        if (countdown > 0 && (isShutterKey(keyCode) || keyCode == KeyEvent.KEYCODE_BACK)) {
            if (event.repeatCount == 0) cancelCountdown()
            return true
        }
        if (isShutterKey(keyCode)) {
            if (event.repeatCount == 0) shootOrCount()
            return true
        }
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_UP -> zoom(1)
            KeyEvent.KEYCODE_DPAD_DOWN -> zoom(-1)
            KeyEvent.KEYCODE_DPAD_LEFT -> light(-1)
            KeyEvent.KEYCODE_DPAD_RIGHT -> light(1)
            KeyEvent.KEYCODE_FOCUS, KeyEvent.KEYCODE_5 -> if (event.repeatCount == 0) refocus()
            KeyEvent.KEYCODE_1 -> if (event.repeatCount == 0) cycleFlash()
            KeyEvent.KEYCODE_2 -> if (event.repeatCount == 0) cycleTimer()
            KeyEvent.KEYCODE_3 -> if (event.repeatCount == 0) switchCamera()
            KeyEvent.KEYCODE_0 -> if (event.repeatCount == 0) openLastPhoto()
            KeyEvent.KEYCODE_POUND -> if (event.repeatCount == 0) toggleGrid()
            KeyEvent.KEYCODE_STAR -> starKey.onDown(event.repeatCount)
            KeyEvent.KEYCODE_BACK -> finish()
            else -> return super.onKeyDown(keyCode, event)
        }
        return true
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_STAR) {
            starKey.onUp()
            return true
        }
        // The shutter keys are F9's while it's open: no volume panel, no camera-key action.
        if (isShutterKey(keyCode)) return true
        return super.onKeyUp(keyCode, event)
    }

    // ── Menu ────────────────────────────────────────────────────────────────────────────────

    private fun openMenu() {
        if (review != null) return
        val cam = camera
        val items = mutableListOf<MenuItem>()
        items += MenuItem("Take a photo", enabled = ready) { shootOrCount() }
        if (cam?.hasFlash == true) items += MenuItem("Flash: ${Prefs.flash(this).label}") { cycleFlash() }
        items += MenuItem("Timer: ${Prefs.timer(this).let { if (it == 0) "off" else "$it s" }}") { cycleTimer() }
        if (cameras.size > 1) items += MenuItem(if (cam?.front == true) "Back camera" else "Front camera") { switchCamera() }
        if (cam?.hasAutofocus == true) items += MenuItem("Focus on the middle") { refocus() }
        items += MenuItem(if (Prefs.grid(this)) "Hide the grid" else "Show the grid") { toggleGrid() }
        if (!secure && !forAnotherApp) {
            items += MenuItem("Last photo") { openLastPhoto() }
            items += MenuItem("Settings") { openNineSettings() }
        }
        items += MenuItem("Close") { finish() }
        menuSheet.show(items)
    }
}
