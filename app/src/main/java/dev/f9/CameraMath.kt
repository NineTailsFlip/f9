package dev.f9

import android.graphics.Rect
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/** A width × height in pixels, as the camera lists its output sizes (landscape, sensor-wise). */
data class PixelSize(val width: Int, val height: Int) {
    val area: Long get() = width.toLong() * height
    override fun toString() = "${width}x$height"
}

/** A rectangle on the sensor, as Android's Rect but testable off the phone. */
data class Box(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top
    val centerX: Int get() = (left + right) / 2
    val centerY: Int get() = (top + bottom) / 2
    fun toRect() = Rect(left, top, right, bottom)

    companion object {
        fun of(rect: Rect) = Box(rect.left, rect.top, rect.right, rect.bottom)
    }
}

/** The arithmetic of the camera screen, kept free of Android's camera classes so it can be tested. */
object CameraMath {

    /** The sensor's own shape on this phone: 3264 × 2448 and 2592 × 1944 are both 4:3. */
    const val PHOTO_ASPECT = 4f / 3f

    /** The largest size of [sizes] with the aspect of [aspect] (within 1%). Falls back to the
     *  largest size of all when none has it. */
    fun largestWithAspect(sizes: List<PixelSize>, aspect: Float = PHOTO_ASPECT): PixelSize? =
        sizes.filter { sameAspect(it, aspect) }.maxByOrNull { it.area } ?: sizes.maxByOrNull { it.area }

    /** The preview's size: the smallest of [sizes] with the photo's aspect that still covers
     *  [viewLongSide] pixels along its long side, so the screen gets every pixel it can show and
     *  the camera no more than that. Falls back to the largest with the aspect. */
    fun previewSize(sizes: List<PixelSize>, viewLongSide: Int, aspect: Float = PHOTO_ASPECT): PixelSize? {
        val shaped = sizes.filter { sameAspect(it, aspect) }
        return shaped.filter { maxOf(it.width, it.height) >= viewLongSide }.minByOrNull { it.area }
            ?: shaped.maxByOrNull { it.area }
            ?: sizes.maxByOrNull { it.area }
    }

    private fun sameAspect(size: PixelSize, aspect: Float): Boolean {
        val own = maxOf(size.width, size.height).toFloat() / minOf(size.width, size.height)
        return abs(own - aspect) / aspect < 0.01f
    }

    /** The zoom steps Up and Down walk through, up to the camera's [maxZoom]. */
    fun zoomSteps(maxZoom: Float): List<Float> {
        val steps = listOf(1f, 1.25f, 1.5f, 2f, 2.5f, 3f, 4f, 5f, 6f, 8f).filter { it <= maxZoom + 0.001f }
        return steps.ifEmpty { listOf(1f) }
    }

    /** The part of the sensor's [active] array to use at [zoom]: centered, [zoom] times smaller on
     *  each side. */
    fun cropFor(active: Box, zoom: Float): Box {
        val z = zoom.coerceAtLeast(1f)
        val w = (active.width / z).roundToInt()
        val h = (active.height / z).roundToInt()
        val left = active.left + (active.width - w) / 2
        val top = active.top + (active.height - h) / 2
        return Box(left, top, left + w, top + h)
    }

    /** A small square of the sensor around its center, where "5" focuses. [fraction] is its side
     *  as a part of the crop's shorter side. */
    fun centerRegion(crop: Box, fraction: Float = 0.2f): Box {
        val side = (minOf(crop.width, crop.height) * fraction).roundToInt().coerceAtLeast(1)
        val left = crop.centerX - side / 2
        val top = crop.centerY - side / 2
        return Box(left, top, left + side, top + side)
    }

    /** Whether [b] is more than [fraction] of [a]'s size away from [a], or a size that much
     *  different. */
    fun moved(a: Box, b: Box, fraction: Float): Boolean {
        val size = maxOf(a.width, a.height, 1).toFloat()
        return abs(a.centerX - b.centerX) > size * fraction || abs(a.centerY - b.centerY) > size * fraction ||
            abs(a.width - b.width) > size * fraction || abs(a.height - b.height) > size * fraction
    }

    /** How far the phone is turned from its natural (portrait) position, as 0, 90, 180 or 270,
     *  from an OrientationEventListener's degrees. Keeps [previous] within 15° of the halfway
     *  point, so a photo held at 45° doesn't flip with every tremor. */
    fun roundOrientation(degrees: Int, previous: Int): Int {
        if (degrees < 0) return previous
        val dist = abs(degrees - previous).let { minOf(it, 360 - it) }
        if (dist < 45 + 15) return previous
        return ((degrees + 45) / 90 * 90) % 360
    }

    /** The JPEG's rotation, so the photo comes out upright however the phone was held. */
    fun jpegOrientation(sensorOrientation: Int, deviceOrientation: Int, frontFacing: Boolean): Int =
        if (frontFacing) (sensorOrientation - deviceOrientation + 360) % 360
        else (sensorOrientation + deviceOrientation) % 360

    /** The exposure compensation in EV, as the status line shows it: "+0.5 EV", "−1 EV", or ""
     *  at zero. */
    fun exposureLabel(steps: Int, evPerStep: Float): String {
        if (steps == 0) return ""
        val ev = steps * evPerStep
        val magnitude = abs(ev)
        val number = if (magnitude == magnitude.roundToInt().toFloat()) magnitude.roundToInt().toString()
        else String.format(Locale.ROOT, "%.1f", magnitude)
        return (if (ev > 0) "+" else "−") + number + " EV"
    }

    /** "1.5×" for the status line, "" at 1×. */
    fun zoomLabel(zoom: Float): String {
        if (zoom <= 1.001f) return ""
        val text = if (zoom == zoom.roundToInt().toFloat()) zoom.roundToInt().toString()
        else String.format(Locale.ROOT, "%.2f", zoom).trimEnd('0').trimEnd('.')
        return "$text×"
    }

    private val NAME_FORMAT = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss", Locale.ROOT)

    /** The photo's file name, like the phone's other cameras: IMG_20261208_141502.jpg. */
    fun fileName(at: LocalDateTime): String = "IMG_${at.format(NAME_FORMAT)}.jpg"

    /** The inSampleSize that brings a [width] × [height] picture down to about [longSide] pixels
     *  along its long side, for the review and the small picture an app gets back. */
    fun sampleSize(width: Int, height: Int, longSide: Int): Int {
        var sample = 1
        while (maxOf(width, height) / (sample * 2) >= longSide) sample *= 2
        return sample
    }
}
