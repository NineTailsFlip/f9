package dev.f9

import java.util.Random
import java.util.concurrent.Executors
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StackTest {

    private val w = 640
    private val h = 480

    /** A scene with detail everywhere: smooth blobs and sharp-edged squares. */
    private fun scene(x: Int, y: Int): Int {
        val blobs = 128 + 50 * Math.sin(x / 23.0) * Math.cos(y / 17.0) + 30 * Math.sin((x + 2 * y) / 41.0)
        val squares = if (((x / 24) + (y / 24)) % 2 == 0) 25 else -25
        return (blobs + squares).toInt().coerceIn(0, 255)
    }

    /** The scene seen shifted by ([sx], [sy]) (the frame's pixel (x, y) shows scene (x - sx, y - sy)),
     *  with noise of [noise]. */
    private fun frame(sx: Int, sy: Int, noise: Double, seed: Long, blur: Boolean = false): Frame {
        val random = Random(seed)
        val f = Frame.blank(w, h)
        for (y in 0 until h) for (x in 0 until w) {
            val v = if (blur) {
                var s = 0
                for (k in -4..4) s += scene(x - sx + k, y - sy)
                s / 9.0
            } else {
                scene(x - sx, y - sy).toDouble()
            }
            f.nv21[y * w + x] = (v + random.nextGaussian() * noise).toInt().coerceIn(0, 255).toByte()
        }
        for (i in w * h until w * h * 3 / 2) f.nv21[i] = (128 + random.nextGaussian() * noise).toInt().coerceIn(0, 255).toByte()
        return f
    }

    private fun clean(sx: Int, sy: Int) = frame(sx, sy, 0.0, 0)

    /** The RMS luma error of [f] against [truth] over the middle (away from shifted-in edges). */
    private fun error(f: Frame, truth: Frame): Double {
        var s = 0.0
        var n = 0
        for (y in 40 until h - 40) for (x in 40 until w - 40) {
            val d = f.luma(x, y) - truth.luma(x, y)
            s += d * d
            n++
        }
        return sqrt(s / n)
    }

    @Test
    fun `a blurred frame is less sharp`() {
        val sharp = Stack.sharpness(frame(0, 0, 2.0, 1))
        val blurred = Stack.sharpness(frame(0, 0, 2.0, 1, blur = true))
        assertTrue("$sharp vs $blurred", blurred < sharp * Stack.BLURRED)
    }

    @Test
    fun `the sharpest leads and the blurred are left out`() {
        assertEquals(listOf(1, 2, 0), Stack.choose(listOf(80.0, 100.0, 90.0)))
        assertEquals(listOf(1), Stack.choose(listOf(50.0, 100.0, 60.0)))
        assertEquals(emptyList<Int>(), Stack.choose(emptyList()))
    }

    @Test
    fun `a shifted frame is found where it went`() {
        val ref = clean(0, 0)
        val other = clean(13, -7)
        val field = Stack.align(ref, Stack.shrink(ref, 4), other)
        // The middle of the frame: the other's (x + 13, y - 7) shows what the reference has at (x, y).
        assertEquals(Shift(13, -7), field.at(w / 2, h / 2))
        assertEquals(Shift(13, -7), field.at(100, 100))
    }

    @Test
    fun `a big shift is found too`() {
        val ref = clean(0, 0)
        // A third of the frame (at 640 × 480 the search reaches ±48; on the photo, ±256).
        val other = clean(-45, 31)
        val field = Stack.align(ref, Stack.shrink(ref, 4), other)
        assertEquals(Shift(-45, 31), field.at(w / 2, h / 2))
    }

    @Test
    fun `stacking aligned frames takes the noise out`() {
        val truth = clean(0, 0)
        val ref = frame(0, 0, 8.0, 1)
        val shifts = listOf(Shift(5, 3), Shift(-9, 2), Shift(4, -11), Shift(0, 7), Shift(12, 12))
        val others = shifts.mapIndexed { i, s -> frame(s.dx, s.dy, 8.0, 10L + i) }
        val ref4 = Stack.shrink(ref, 4)
        val fields = others.map { Stack.align(ref, ref4, it) }
        val pool = Executors.newFixedThreadPool(4)
        val merged = Stack.merge(ref, others, fields, pool)
        pool.shutdown()
        val before = error(ref, truth)
        val after = error(merged, truth)
        // Six frames: the noise should fall by about √6 ≈ 2.4; quantisation keeps a little.
        assertTrue("before $before after $after", after < before / 2)
    }

    @Test
    fun `something that moved stays as the reference has it`() {
        val ref = frame(0, 0, 3.0, 1)
        val other = frame(0, 0, 3.0, 2)
        // A white square appears in the other frame only.
        for (y in 200 until 260) for (x in 300 until 360) other.nv21[y * w + x] = 250.toByte()
        val ref4 = Stack.shrink(ref, 4)
        val merged = Stack.merge(ref, listOf(other), listOf(Stack.align(ref, ref4, other)))
        var worst = 0
        for (y in 200 until 260) for (x in 300 until 360) worst = maxOf(worst, kotlin.math.abs(merged.luma(x, y) - ref.luma(x, y)))
        assertTrue("worst $worst", worst <= 2)
    }

    @Test
    fun `the chroma is stacked with the luma`() {
        val ref = frame(0, 0, 8.0, 1)
        val others = (0 until 3).map { frame(0, 0, 8.0, 20L + it) }
        val ref4 = Stack.shrink(ref, 4)
        val merged = Stack.merge(ref, others, others.map { Stack.align(ref, ref4, it) })
        fun spread(f: Frame): Double {
            var s = 0.0
            var n = 0
            for (i in w * h until w * h * 3 / 2) {
                val d = (f.nv21[i].toInt() and 0xFF) - 128
                s += d * d
                n++
            }
            return sqrt(s / n)
        }
        assertTrue("${spread(ref)} vs ${spread(merged)}", spread(merged) < spread(ref) * 0.7)
    }

    @Test
    fun `the field interpolates between tiles`() {
        val size = Stack.TILE4 * 4
        val field = Stack.Field(2, 1, floatArrayOf(0f, 10f), floatArrayOf(0f, 0f))
        assertEquals(Shift(0, 0), field.at(size / 2, 10))
        assertEquals(Shift(10, 0), field.at(size + size / 2, 10))
        assertEquals(Shift(5, 0), field.at(size, 10))
    }
}
