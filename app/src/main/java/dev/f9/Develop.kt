package dev.f9

import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.media.ExifInterface
import android.media.Image
import android.os.Build
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/** What the photo's EXIF says about how it was taken. */
data class ShotFacts(
    val exposureNs: Long?,
    val iso: Int?,
    val frames: Int,
    val stacked: Int,
    val flash: Boolean,
    val focalLength: Float?,
    val aperture: Float?,
)

/** From the camera's YUV frames to the JPEG on disk: F9 takes YUV rather than the camera's own
 *  JPEG so it can stack a burst first, and so writes the JPEG and its EXIF itself. */
object Develop {

    /** Copies a YUV_420_888 [image] into a [Frame] (NV21), whatever its strides. */
    fun frameOf(image: Image): Frame {
        val w = image.width and 1.inv()
        val h = image.height and 1.inv()
        val out = ByteArray(w * h * 3 / 2)
        val yPlane = image.planes[0]
        val yBuf = yPlane.buffer
        val yStride = yPlane.rowStride
        if (yStride == w && yPlane.pixelStride == 1) {
            yBuf.position(0)
            yBuf.get(out, 0, w * h)
        } else {
            for (row in 0 until h) {
                yBuf.position(row * yStride)
                yBuf.get(out, row * w, w)
            }
        }
        val u = image.planes[1]
        val v = image.planes[2]
        val ps = u.pixelStride
        val cs = u.rowStride
        val half = w / 2
        val rowBytes = (half - 1) * ps + 1
        val uRow = ByteArray(rowBytes)
        val vRow = ByteArray(rowBytes)
        val uBuf = u.buffer
        val vBuf = v.buffer
        var o = w * h
        for (row in 0 until h / 2) {
            uBuf.position(row * cs)
            uBuf.get(uRow, 0, rowBytes)
            vBuf.position(row * v.rowStride)
            vBuf.get(vRow, 0, rowBytes)
            var i = 0
            for (x in 0 until half) {
                out[o++] = vRow[i]
                out[o++] = uRow[i]
                i += ps
            }
        }
        return Frame(w, h, out)
    }

    /** [frame] as a JPEG of [quality]. */
    fun jpeg(frame: Frame, quality: Int): ByteArray {
        val out = ByteArrayOutputStream(frame.width * frame.height / 3)
        YuvImage(frame.nv21, ImageFormat.NV21, frame.width, frame.height, null)
            .compressToJpeg(Rect(0, 0, frame.width, frame.height), quality, out)
        return out.toByteArray()
    }

    private val EXIF_TIME = DateTimeFormatter.ofPattern("yyyy:MM:dd HH:mm:ss", Locale.ROOT)

    /** [jpeg] with its EXIF: which way is up ([orientation], as JPEG_ORIENTATION's degrees), when,
     *  and the [facts]. ExifInterface writes only to files, so it goes through [scratch]. */
    fun withExif(jpeg: ByteArray, scratch: File, orientation: Int, width: Int, height: Int, facts: ShotFacts, at: LocalDateTime = LocalDateTime.now()): ByteArray {
        val file = File(scratch, "f9-exif.jpg")
        return try {
            file.writeBytes(jpeg)
            val exif = ExifInterface(file.absolutePath)
            exif.setAttribute(ExifInterface.TAG_ORIENTATION, exifOrientation(orientation).toString())
            val time = at.format(EXIF_TIME)
            exif.setAttribute(ExifInterface.TAG_DATETIME, time)
            exif.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, time)
            exif.setAttribute(ExifInterface.TAG_DATETIME_DIGITIZED, time)
            exif.setAttribute(ExifInterface.TAG_MAKE, Build.MANUFACTURER)
            exif.setAttribute(ExifInterface.TAG_MODEL, Build.MODEL)
            exif.setAttribute(ExifInterface.TAG_SOFTWARE, software(facts))
            exif.setAttribute(ExifInterface.TAG_PIXEL_X_DIMENSION, width.toString())
            exif.setAttribute(ExifInterface.TAG_PIXEL_Y_DIMENSION, height.toString())
            exif.setAttribute(ExifInterface.TAG_WHITE_BALANCE, "0")
            exif.setAttribute(ExifInterface.TAG_FLASH, if (facts.flash) "1" else "0")
            facts.exposureNs?.let { exif.setAttribute(ExifInterface.TAG_EXPOSURE_TIME, (it / 1e9).toString()) }
            facts.iso?.let { exif.setAttribute(ExifInterface.TAG_ISO_SPEED_RATINGS, it.toString()) }
            facts.aperture?.let { exif.setAttribute(ExifInterface.TAG_F_NUMBER, it.toString()) }
            facts.focalLength?.let { exif.setAttribute(ExifInterface.TAG_FOCAL_LENGTH, "${(it * 100).toInt()}/100") }
            exif.saveAttributes()
            file.readBytes()
        } catch (e: Exception) {
            android.util.Log.w("F9", "exif: $e")
            jpeg
        } finally {
            file.delete()
        }
    }

    /** "F9 0.2.0", and how many frames went into the photo when it was more than one. */
    fun software(facts: ShotFacts): String {
        val base = "F9 ${BuildConfig.VERSION_NAME}"
        return when {
            facts.stacked > 1 -> "$base, ${facts.stacked} of ${facts.frames} frames stacked"
            facts.frames > 1 -> "$base, sharpest of ${facts.frames} frames"
            else -> base
        }
    }

    fun exifOrientation(degrees: Int): Int = when ((degrees % 360 + 360) % 360) {
        90 -> ExifInterface.ORIENTATION_ROTATE_90
        180 -> ExifInterface.ORIENTATION_ROTATE_180
        270 -> ExifInterface.ORIENTATION_ROTATE_270
        else -> ExifInterface.ORIENTATION_NORMAL
    }
}
