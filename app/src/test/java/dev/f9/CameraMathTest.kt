package dev.f9

import java.time.LocalDateTime
import org.junit.Assert.assertEquals
import org.junit.Test

class CameraMathTest {

    // The back camera of the thor2 (ALT AT-M140), as Camera2 lists it.
    private val backSizes = listOf(
        PixelSize(3264, 2448), PixelSize(2560, 1920), PixelSize(2560, 1440), PixelSize(1920, 1080),
        PixelSize(1440, 1080), PixelSize(1280, 960), PixelSize(1280, 720), PixelSize(960, 720),
        PixelSize(800, 480), PixelSize(640, 480),
    )

    @Test
    fun `the photo is the largest 4 to 3 size`() {
        assertEquals(PixelSize(3264, 2448), CameraMath.largestWithAspect(backSizes))
        assertEquals(PixelSize(1920, 1080), CameraMath.largestWithAspect(listOf(PixelSize(1920, 1080), PixelSize(1280, 720))))
    }

    @Test
    fun `the preview is the smallest 4 to 3 size that covers the screen`() {
        // A 480 × 800 screen shows the preview 480 × 640: 640 along the long side.
        assertEquals(PixelSize(640, 480), CameraMath.previewSize(backSizes, 640))
        assertEquals(PixelSize(960, 720), CameraMath.previewSize(backSizes, 700))
        assertEquals(PixelSize(1440, 1080), CameraMath.previewSize(backSizes, 1300))
        assertEquals(PixelSize(3264, 2448), CameraMath.previewSize(backSizes, 5000))
    }

    @Test
    fun `zoom steps stop at the camera's maximum`() {
        assertEquals(listOf(1f, 1.25f, 1.5f, 2f, 2.5f, 3f, 4f), CameraMath.zoomSteps(4f))
        assertEquals(listOf(1f), CameraMath.zoomSteps(1f))
        assertEquals(listOf(1f), CameraMath.zoomSteps(0.5f))
    }

    @Test
    fun `zoom crops the middle of the sensor`() {
        val active = Box(0, 0, 3264, 2448)
        assertEquals(active, CameraMath.cropFor(active, 1f))
        assertEquals(Box(816, 612, 2448, 1836), CameraMath.cropFor(active, 2f))
        assertEquals(Box(10, 20, 110, 70), CameraMath.cropFor(Box(10, 20, 110, 70), 0.5f))
    }

    @Test
    fun `the focus square sits in the middle of the crop`() {
        val region = CameraMath.centerRegion(Box(0, 0, 3264, 2448))
        assertEquals(490, region.width)
        assertEquals(490, region.height)
        assertEquals(1632, region.centerX)
        assertEquals(1224, region.centerY)
    }

    @Test
    fun `orientation snaps to quarters and holds near the middle`() {
        assertEquals(0, CameraMath.roundOrientation(10, 0))
        assertEquals(0, CameraMath.roundOrientation(350, 0))
        assertEquals(90, CameraMath.roundOrientation(80, 0))
        // 50° from portrait: still within the 15° margin past halfway, so it stays.
        assertEquals(0, CameraMath.roundOrientation(50, 0))
        assertEquals(90, CameraMath.roundOrientation(40, 90))
        assertEquals(270, CameraMath.roundOrientation(275, 0))
        assertEquals(180, CameraMath.roundOrientation(185, 90))
        // Lying flat: the listener says -1; keep what it was.
        assertEquals(90, CameraMath.roundOrientation(-1, 90))
    }

    @Test
    fun `the jpeg turns with the phone`() {
        // Back camera, sensor at 90°: upright phone → 90, turned left (270) → 0.
        assertEquals(90, CameraMath.jpegOrientation(90, 0, frontFacing = false))
        assertEquals(180, CameraMath.jpegOrientation(90, 90, frontFacing = false))
        assertEquals(0, CameraMath.jpegOrientation(90, 270, frontFacing = false))
        // Front camera, sensor at 270°.
        assertEquals(270, CameraMath.jpegOrientation(270, 0, frontFacing = true))
        assertEquals(180, CameraMath.jpegOrientation(270, 90, frontFacing = true))
    }

    @Test
    fun `labels for the status line`() {
        assertEquals("", CameraMath.exposureLabel(0, 0.5f))
        assertEquals("+0.5 EV", CameraMath.exposureLabel(1, 0.5f))
        assertEquals("−1 EV", CameraMath.exposureLabel(-2, 0.5f))
        assertEquals("+2 EV", CameraMath.exposureLabel(4, 0.5f))
        assertEquals("", CameraMath.zoomLabel(1f))
        assertEquals("2×", CameraMath.zoomLabel(2f))
        assertEquals("1.25×", CameraMath.zoomLabel(1.25f))
        assertEquals("2.5×", CameraMath.zoomLabel(2.5f))
    }

    @Test
    fun `file names follow the other cameras`() {
        assertEquals("IMG_20261208_140507.jpg", CameraMath.fileName(LocalDateTime.of(2026, 12, 8, 14, 5, 7)))
    }

    @Test
    fun `sample size keeps at least the asked side`() {
        assertEquals(4, CameraMath.sampleSize(3264, 2448, 800))
        assertEquals(8, CameraMath.sampleSize(3264, 2448, 320))
        assertEquals(1, CameraMath.sampleSize(640, 480, 800))
    }
}
