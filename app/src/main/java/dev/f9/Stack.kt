package dev.f9

import java.util.concurrent.Callable
import java.util.concurrent.ExecutorService
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToInt

/** One frame of a burst, as NV21: [width] × [height] bytes of luma, then the chroma at half the
 *  size each way as V,U pairs. Width and height are even. */
class Frame(val width: Int, val height: Int, val nv21: ByteArray) {
    init {
        require(width % 2 == 0 && height % 2 == 0 && nv21.size >= width * height * 3 / 2)
    }

    fun luma(x: Int, y: Int): Int = nv21[y * width + x].toInt() and 0xFF

    companion object {
        fun blank(width: Int, height: Int) = Frame(width, height, ByteArray(width * height * 3 / 2))
    }
}

/** A whole-pixel shift: the other frame's pixel (x + dx, y + dy) shows what the reference has at
 *  (x, y). */
data class Shift(val dx: Int, val dy: Int)

/** How the burst becomes one photo: the sharpest frame is the reference, frames blurred by the
 *  hand are left out, and the rest are aligned tile by tile and averaged into it where they show
 *  the same thing (moving things stay as the reference has them).
 *
 *  Plain arithmetic on byte arrays, tested on the JVM in StackTest. */
object Stack {

    /** Shifts are searched at a quarter of the size, on tiles this big there (128 pixels). */
    const val TILE4 = 32

    /** The merge decides per block of this many pixels whether a frame agrees with the reference. */
    const val BLOCK = 16

    /** A frame this much less sharp than the sharpest was blurred by the hand: left out. */
    const val BLURRED = 0.78

    // ── Sharpness ───────────────────────────────────────────────────────────────────────────

    /** How sharp the middle of [f] is: the mean squared difference between pixels two apart,
     *  across and down, over the middle 60% (where the subject usually is). Only comparable
     *  between frames of the same exposure. */
    fun sharpness(f: Frame): Double {
        val x0 = f.width / 5
        val x1 = f.width - x0 - 2
        val y0 = f.height / 5
        val y1 = f.height - y0 - 2
        var sum = 0L
        var n = 0L
        val w = f.width
        val px = f.nv21
        var y = y0
        while (y < y1) {
            var i = y * w + x0
            val end = y * w + x1
            while (i < end) {
                val c = px[i].toInt() and 0xFF
                val dx = (px[i + 2].toInt() and 0xFF) - c
                val dy = (px[i + 2 * w].toInt() and 0xFF) - c
                sum += dx * dx + dy * dy
                n++
                i += 2
            }
            y += 2
        }
        return if (n == 0L) 0.0 else sum.toDouble() / n
    }

    /** The mean luma of [f], 0–255, sampled. */
    fun meanLuma(f: Frame): Double {
        var sum = 0L
        var n = 0L
        var i = 0
        val size = f.width * f.height
        while (i < size) {
            sum += f.nv21[i].toInt() and 0xFF
            n++
            i += 37
        }
        return sum.toDouble() / n
    }

    /** Runs every stage once on small made-up frames, so the phone has them compiled before the
     *  first photo (cold, the first stack takes twice as long). */
    fun warmUp() {
        val w = 1024
        val h = 768
        val frames = (0 until 2).map { k ->
            Frame.blank(w, h).also { f ->
                for (y in 0 until h) for (x in 0 until w) f.nv21[y * w + x] = (((x + k * 3) * 7 xor y * 5) and 0xFF).toByte()
            }
        }
        val ref4 = shrink(frames[0], 4)
        repeat(4) {
            sharpness(frames[1])
            merge(frames[0], listOf(frames[1]), listOf(align(frames[0], ref4, frames[1])))
        }
    }

    /** Which frames to stack: the index of the sharpest first, then the others that aren't
     *  blurred, sharpest first. */
    fun choose(sharpness: List<Double>): List<Int> {
        if (sharpness.isEmpty()) return emptyList()
        val order = sharpness.indices.sortedByDescending { sharpness[it] }
        val best = sharpness[order[0]]
        return order.filter { it == order[0] || sharpness[it] >= best * BLURRED }
    }

    // ── Pyramid ─────────────────────────────────────────────────────────────────────────────

    /** A small grey picture for the search. */
    class Plane(val width: Int, val height: Int, val px: IntArray) {
        operator fun get(x: Int, y: Int) = px[y * width + x]
    }

    /** The luma of [f] shrunk [factor] times each way by averaging. */
    fun shrink(f: Frame, factor: Int): Plane {
        val w = f.width / factor
        val h = f.height / factor
        val out = IntArray(w * h)
        val area = factor * factor
        for (y in 0 until h) {
            for (x in 0 until w) {
                var s = 0
                for (yy in 0 until factor) {
                    val row = (y * factor + yy) * f.width + x * factor
                    for (xx in 0 until factor) s += f.nv21[row + xx].toInt() and 0xFF
                }
                out[y * w + x] = s / area
            }
        }
        return Plane(w, h, out)
    }

    /** The plane shrunk two times more. */
    fun halve(p: Plane): Plane {
        val w = p.width / 2
        val h = p.height / 2
        val out = IntArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            val i = 2 * y * p.width + 2 * x
            out[y * w + x] = (p.px[i] + p.px[i + 1] + p.px[i + p.width] + p.px[i + p.width + 1]) / 4
        }
        return Plane(w, h, out)
    }

    /** The mean absolute difference between [ref] over [x0]..[x1) × [y0]..[y1) and [other] shifted
     *  by ([dx], [dy]), sampling every [step]th pixel; MAX_VALUE when the shift leaves too little. */
    fun sad(ref: Plane, other: Plane, x0: Int, y0: Int, x1: Int, y1: Int, dx: Int, dy: Int, step: Int = 1): Double {
        val ax = maxOf(x0, -dx)
        val bx = minOf(x1, other.width - dx)
        val ay = maxOf(y0, -dy)
        val by = minOf(y1, other.height - dy)
        if ((bx - ax) * 2 < (x1 - x0) || (by - ay) * 2 < (y1 - y0)) return Double.MAX_VALUE
        var s = 0L
        var n = 0
        var y = ay
        while (y < by) {
            val r = y * ref.width
            val o = (y + dy) * other.width + dx
            var x = ax
            while (x < bx) {
                s += abs(ref.px[r + x] - other.px[o + x])
                n++
                x += step
            }
            y += step
        }
        return if (n == 0) Double.MAX_VALUE else s.toDouble() / n
    }

    /** The best shift of [other] against [ref] over a region, within [radius] of [around]. */
    fun search(ref: Plane, other: Plane, x0: Int, y0: Int, x1: Int, y1: Int, around: Shift, radius: Int, step: Int = 1): Shift {
        var best = around
        var bestScore = Double.MAX_VALUE
        for (dy in around.dy - radius..around.dy + radius) {
            for (dx in around.dx - radius..around.dx + radius) {
                val s = sad(ref, other, x0, y0, x1, y1, dx, dy, step)
                // Ties go to the smaller shift, so a flat picture doesn't wander.
                if (s < bestScore - 1e-9 || (abs(s - bestScore) < 1e-9 && abs(dx) + abs(dy) < abs(best.dx) + abs(best.dy))) {
                    bestScore = s
                    best = Shift(dx, dy)
                }
            }
        }
        return best
    }

    /** How much detail a region of [p] has to align on: the mean absolute step between
     *  neighbours. */
    fun texture(p: Plane, x0: Int, y0: Int, x1: Int, y1: Int): Double {
        var s = 0L
        var n = 0
        for (y in y0 until y1 - 1) for (x in x0 until x1 - 1) {
            val c = p[x, y]
            s += abs(p[x + 1, y] - c) + abs(p[x, y + 1] - c)
            n++
        }
        return if (n == 0) 0.0 else s.toDouble() / n
    }

    // ── Alignment ───────────────────────────────────────────────────────────────────────────

    /** The shift of each tile of [other] against [ref], in full-size pixels: [cols] × [rows]
     *  tiles of [TILE4] × 4 pixels. */
    class Field(val cols: Int, val rows: Int, val dx: FloatArray, val dy: FloatArray) {
        private val size get() = TILE4 * 4

        /** The shift at full-size pixel ([x], [y]), interpolated between the tile centres. */
        fun at(x: Int, y: Int): Shift {
            val fx = (x.toFloat() / size - 0.5f).coerceIn(0f, (cols - 1).toFloat())
            val fy = (y.toFloat() / size - 0.5f).coerceIn(0f, (rows - 1).toFloat())
            val c0 = floor(fx).toInt().coerceAtMost(cols - 1)
            val r0 = floor(fy).toInt().coerceAtMost(rows - 1)
            val c1 = minOf(c0 + 1, cols - 1)
            val r1 = minOf(r0 + 1, rows - 1)
            val tx = fx - c0
            val ty = fy - r0
            fun lerp(a: FloatArray): Float {
                val top = a[r0 * cols + c0] * (1 - tx) + a[r0 * cols + c1] * tx
                val bottom = a[r1 * cols + c0] * (1 - tx) + a[r1 * cols + c1] * tx
                return top * (1 - ty) + bottom * ty
            }
            return Shift(lerp(dx).roundToInt(), lerp(dy).roundToInt())
        }
    }

    /** Aligns [other] to [ref], whose quarter-size plane is [ref4]: a global shift found coarse to
     *  fine, then each tile's own within a few pixels of it (the hand turns the phone a little,
     *  so the corners move differently from the middle). */
    /** Where the stages' times go, when someone listens (the camera's log). */
    @Volatile
    var trace: ((String) -> Unit)? = null

    fun align(ref: Frame, ref4: Plane, other: Frame): Field {
        val t0 = System.nanoTime()
        val other4 = shrink(other, 4)
        val ref16 = halve(halve(ref4))
        val other16 = halve(halve(other4))
        val t1 = System.nanoTime()
        // Global: ±8 at 1/32 is ±256 pixels, more than any hand moves in a burst (and never more
        // than an eighth of the picture, where a repeating pattern could match the wrong copy);
        // then ±2 at 1/16.
        val g16 = if (ref16.width >= 128 && ref16.height >= 96) {
            val ref32 = halve(ref16)
            val other32 = halve(other16)
            val g32 = search(ref32, other32, 1, 1, ref32.width - 1, ref32.height - 1, Shift(0, 0), 8, 1)
            search(ref16, other16, 2, 2, ref16.width - 2, ref16.height - 2, Shift(g32.dx * 2, g32.dy * 2), 2, 1)
        } else {
            // A small picture (the tests'): one level, within an eighth of it.
            val radius = minOf(16, ref16.width / 8, ref16.height / 8).coerceAtLeast(2)
            search(ref16, other16, 2, 2, ref16.width - 2, ref16.height - 2, Shift(0, 0), radius, 1)
        }
        val g4 = search(ref4, other4, ref4.width / 4, ref4.height / 4, ref4.width * 3 / 4, ref4.height * 3 / 4, Shift(g16.dx * 4, g16.dy * 4), 3, 2)
        val t2 = System.nanoTime()

        val cols = maxOf(1, ref4.width / TILE4)
        val rows = maxOf(1, ref4.height / TILE4)
        val dx = FloatArray(cols * rows)
        val dy = FloatArray(cols * rows)
        val valid = BooleanArray(cols * rows)
        // Every second tile each way is measured: the motion fit needs a hundred, not five hundred,
        // and the rest take their neighbours' shift.
        val sparse = cols >= 8 && rows >= 8
        for (r in 0 until rows) for (c in 0 until cols) {
            if (sparse && (r % 2 == 1 || c % 2 == 1)) continue
            val x0 = c * TILE4
            val y0 = r * TILE4
            val x1 = if (c == cols - 1) ref4.width else x0 + TILE4
            val y1 = if (r == rows - 1) ref4.height else y0 + TILE4
            val k = r * cols + c
            if (texture(ref4, x0, y0, x1, y1) < 1.2) continue // flat: nothing to align on
            val s4 = search(ref4, other4, x0, y0, x1, y1, g4, 2, 1)
            // Then to the pixel, at full size, on every second pixel of the tile.
            val (fx, fy) = refine(ref, other, x0 * 4, y0 * 4, x1 * 4, y1 * 4, Shift(s4.dx * 4, s4.dy * 4))
            dx[k] = fx
            dy[k] = fy
            valid[k] = true
        }
        val t3 = System.nanoTime()
        fillAndSmooth(cols, rows, dx, dy, valid, Shift(g4.dx * 4, g4.dy * 4))
        fitMotion(cols, rows, dx, dy, valid)
        val t4 = System.nanoTime()
        trace?.invoke("align: shrink ${(t1 - t0) / 1_000_000} global ${(t2 - t1) / 1_000_000} tiles ${(t3 - t2) / 1_000_000} fit ${(t4 - t3) / 1_000_000} ms, ${valid.count { it }} tiles, g16 $g16")
        return Field(cols, rows, dx, dy)
    }

    /** The hand moves the whole picture at once (a shift and a slight turn), so the tiles' shifts
     *  are replaced by the plane through them that most agree with: a least-squares fit of
     *  dx and dy to the tile centres, refitted without the tiles more than 1.5 pixels off
     *  (something that moved, or a tile that matched wrongly). Where too few tiles had detail,
     *  the tiles stay as measured. */
    private fun fitMotion(cols: Int, rows: Int, dx: FloatArray, dy: FloatArray, valid: BooleanArray) {
        val use = valid.copyOf()
        var fit: Pair<DoubleArray, DoubleArray>? = null
        repeat(4) {
            val fx = planeFit(cols, rows, dx, use) ?: return@repeat
            val fy = planeFit(cols, rows, dy, use) ?: return@repeat
            fit = fx to fy
            for (k in 0 until cols * rows) {
                if (!valid[k]) continue
                val c = (k % cols).toDouble()
                val r = (k / cols).toDouble()
                val ex = abs(fx[0] + fx[1] * c + fx[2] * r - dx[k])
                val ey = abs(fy[0] + fy[1] * c + fy[2] * r - dy[k])
                use[k] = ex <= 1.5 && ey <= 1.5
            }
        }
        val (fx, fy) = fit ?: return
        if (use.count { it } < 6) return
        for (k in 0 until cols * rows) {
            val c = (k % cols).toDouble()
            val r = (k / cols).toDouble()
            dx[k] = (fx[0] + fx[1] * c + fx[2] * r).toFloat()
            dy[k] = (fy[0] + fy[1] * c + fy[2] * r).toFloat()
        }
    }

    /** a + b·col + c·row through [v] at the tiles in [use], by least squares; null with too few. */
    private fun planeFit(cols: Int, rows: Int, v: FloatArray, use: BooleanArray): DoubleArray? {
        // The normal equations of the 3 × 3 system.
        var n = 0.0; var sc = 0.0; var sr = 0.0; var scc = 0.0; var srr = 0.0; var scr = 0.0
        var sv = 0.0; var scv = 0.0; var srv = 0.0
        for (k in 0 until cols * rows) {
            if (!use[k]) continue
            val c = (k % cols).toDouble()
            val r = (k / cols).toDouble()
            val y = v[k].toDouble()
            n += 1; sc += c; sr += r; scc += c * c; srr += r * r; scr += c * r
            sv += y; scv += c * y; srv += r * y
        }
        if (n < 6) return null
        val m = arrayOf(doubleArrayOf(n, sc, sr), doubleArrayOf(sc, scc, scr), doubleArrayOf(sr, scr, srr))
        val rhs = doubleArrayOf(sv, scv, srv)
        return solve3(m, rhs)
    }

    private fun solve3(m: Array<DoubleArray>, b: DoubleArray): DoubleArray? {
        fun det(a: Array<DoubleArray>) =
            a[0][0] * (a[1][1] * a[2][2] - a[1][2] * a[2][1]) -
                a[0][1] * (a[1][0] * a[2][2] - a[1][2] * a[2][0]) +
                a[0][2] * (a[1][0] * a[2][1] - a[1][1] * a[2][0])
        val d = det(m)
        if (abs(d) < 1e-9) return null
        return DoubleArray(3) { i ->
            val mi = Array(3) { r -> DoubleArray(3) { c -> if (c == i) b[r] else m[r][c] } }
            det(mi) / d
        }
    }

    /** The shift of a full-size tile to a fraction of a pixel: the best whole shift within 2 of
     *  [around], then the V through its neighbours' scores each way (the absolute differences
     *  grow in a V, not a parabola, around the true shift). The fractions matter:
     *  the motion fit averages hundreds of tiles, and whole pixels alone would round it wrong. */
    private fun refine(ref: Frame, other: Frame, x0: Int, y0: Int, x1: Int, y1: Int, around: Shift): Pair<Float, Float> {
        val r = 2
        val side = 2 * r + 1
        val scores = DoubleArray(side * side) { Double.MAX_VALUE }
        for (dy in -r..r) for (dx in -r..r) {
            if (abs(dx) == r && abs(dy) == r) continue
            scores[(dy + r) * side + dx + r] = tileSad(ref, other, x0, y0, x1, y1, around.dx + dx, around.dy + dy)
        }
        val bi = scores.indices.minByOrNull { scores[it] } ?: return around.dx.toFloat() to around.dy.toFloat()
        val bx = bi % side - r
        val by = bi / side - r
        fun at(dx: Int, dy: Int): Double {
            if (abs(dx) > r || abs(dy) > r) return Double.MAX_VALUE
            return scores[(dy + r) * side + dx + r]
        }
        fun vertex(minus: Double, mid: Double, plus: Double): Double {
            if (minus == Double.MAX_VALUE || plus == Double.MAX_VALUE) return 0.0
            val rise = maxOf(minus, plus) - mid
            return if (rise <= 1e-9) 0.0 else ((minus - plus) / (2 * rise)).coerceIn(-0.5, 0.5)
        }
        val fx = vertex(at(bx - 1, by), at(bx, by), at(bx + 1, by))
        val fy = vertex(at(bx, by - 1), at(bx, by), at(bx, by + 1))
        return (around.dx + bx + fx).toFloat() to (around.dy + by + fy).toFloat()
    }

    private fun tileSad(ref: Frame, other: Frame, x0: Int, y0: Int, x1: Int, y1: Int, dx: Int, dy: Int): Double {
        val w = ref.width
        val ax = maxOf(x0, -dx)
        val bx = minOf(x1, other.width - dx)
        val ay = maxOf(y0, -dy)
        val by = minOf(y1, other.height - dy)
        if ((bx - ax) * 2 < (x1 - x0) || (by - ay) * 2 < (y1 - y0)) return Double.MAX_VALUE
        var s = 0L
        var n = 0L
        var y = ay
        while (y < by) {
            val rr = y * w
            val o = (y + dy) * w + dx
            for (x in ax until bx) {
                s += abs((ref.nv21[rr + x].toInt() and 0xFF) - (other.nv21[o + x].toInt() and 0xFF))
            }
            n += bx - ax
            y += 4
        }
        return if (n == 0L) Double.MAX_VALUE else s.toDouble() / n
    }

    /** Tiles without detail take their neighbours' shift (or the global one); then a 3 × 3
     *  median evens out the odd tile that matched the wrong thing. */
    private fun fillAndSmooth(cols: Int, rows: Int, dx: FloatArray, dy: FloatArray, valid: BooleanArray, global: Shift) {
        val n = cols * rows
        val vx = dx.copyOf()
        val vy = dy.copyOf()
        for (k in 0 until n) {
            if (valid[k]) continue
            val r = k / cols
            val c = k % cols
            val xs = ArrayList<Float>()
            val ys = ArrayList<Float>()
            for (rr in r - 1..r + 1) for (cc in c - 1..c + 1) {
                if (rr !in 0 until rows || cc !in 0 until cols) continue
                val j = rr * cols + cc
                if (valid[j]) { xs += dx[j]; ys += dy[j] }
            }
            vx[k] = if (xs.isEmpty()) global.dx.toFloat() else median(xs)
            vy[k] = if (ys.isEmpty()) global.dy.toFloat() else median(ys)
        }
        for (k in 0 until n) {
            val r = k / cols
            val c = k % cols
            val xs = ArrayList<Float>()
            val ys = ArrayList<Float>()
            for (rr in r - 1..r + 1) for (cc in c - 1..c + 1) {
                if (rr !in 0 until rows || cc !in 0 until cols) continue
                xs += vx[rr * cols + cc]
                ys += vy[rr * cols + cc]
            }
            dx[k] = median(xs)
            dy[k] = median(ys)
        }
    }

    private fun median(values: MutableList<Float>): Float {
        values.sort()
        return values[values.size / 2]
    }

    // ── Merge ───────────────────────────────────────────────────────────────────────────────

    /** Averages [others] into [ref] where they agree with it, each through its [fields] shift;
     *  returns the new frame. The work is split by rows of blocks over [pool]. */
    fun merge(ref: Frame, others: List<Frame>, fields: List<Field>, pool: ExecutorService? = null): Frame {
        val w = ref.width
        val h = ref.height
        val bw = (w + BLOCK - 1) / BLOCK
        val bh = (h + BLOCK - 1) / BLOCK
        // Per frame, per block: its shift and how much it differs from the reference.
        val shifts = others.indices.map { i -> Array(bw * bh) { k -> fields[i].at((k % bw) * BLOCK + BLOCK / 2, (k / bw) * BLOCK + BLOCK / 2) } }
        val diffs = others.indices.map { i -> FloatArray(bw * bh) { k -> blockDiff(ref, others[i], k % bw, k / bw, shifts[i][k]) } }
        // The weight, 0–16: the frame's own typical difference is the noise; well above it, the
        // block shows something that moved and keeps the reference alone.
        val weights = others.indices.map { i ->
            val d = diffs[i]
            val sorted = d.filter { it.isFinite() }.sorted()
            val noise = if (sorted.isEmpty()) 1f else maxOf(sorted[sorted.size / 2], 0.5f)
            val raw = IntArray(bw * bh) { k ->
                val v = d[k]
                when {
                    !v.isFinite() -> 0
                    v <= noise * 1.6f -> 16
                    v >= noise * 3.2f -> 0
                    else -> ((noise * 3.2f - v) / (noise * 1.6f) * 16).roundToInt().coerceIn(0, 16)
                }
            }
            // A block next to a moving one may hold its edge: take the lowest of the 3 × 3.
            IntArray(bw * bh) { k ->
                val bx = k % bw
                val by = k / bw
                var m = 16
                for (yy in by - 1..by + 1) for (xx in bx - 1..bx + 1) {
                    if (yy in 0 until bh && xx in 0 until bw) m = minOf(m, raw[yy * bw + xx])
                }
                m
            }
        }
        val out = Frame.blank(w, h)
        val rowsOfBlocks = (0 until bh).toList()
        val task = { by: Int -> mergeBlockRow(ref, others, shifts, weights, out, by, bw) }
        if (pool == null) {
            rowsOfBlocks.forEach(task)
        } else {
            pool.invokeAll(rowsOfBlocks.map { by -> Callable { task(by) } }).forEach { it.get() }
        }
        return out
    }

    /** The mean absolute luma difference of block ([bx], [by]) between [ref] and [other] shifted
     *  by [s]; infinite when the shift takes it off the frame. */
    fun blockDiff(ref: Frame, other: Frame, bx: Int, by: Int, s: Shift): Float {
        val w = ref.width
        val x0 = bx * BLOCK
        val y0 = by * BLOCK
        val x1 = minOf(x0 + BLOCK, w)
        val y1 = minOf(y0 + BLOCK, ref.height)
        if (x0 + s.dx < 0 || x1 + s.dx > other.width || y0 + s.dy < 0 || y1 + s.dy > other.height) return Float.POSITIVE_INFINITY
        var sum = 0
        var n = 0
        val a = ref.nv21
        val b = other.nv21
        var y = y0
        while (y < y1) {
            val r = y * w
            val o = (y + s.dy) * w + s.dx
            for (x in x0 until x1) sum += abs((a[r + x].toInt() and 0xFF) - (b[o + x].toInt() and 0xFF))
            n += x1 - x0
            y += 2
        }
        return sum.toFloat() / n
    }

    private fun mergeBlockRow(ref: Frame, others: List<Frame>, shifts: List<Array<Shift>>, weights: List<IntArray>, out: Frame, by: Int, bw: Int) {
        val w = ref.width
        val h = ref.height
        val lumaSize = w * h
        val y0 = by * BLOCK
        val y1 = minOf(y0 + BLOCK, h)
        val acc = IntArray(BLOCK)
        val accU = IntArray(BLOCK / 2)
        val accV = IntArray(BLOCK / 2)
        val totals = IntArray(BLOCK / 2)
        val src = ref.nv21
        val dst = out.nv21
        // The frames that count in a block, their pixels and shifts, gathered once per block.
        val use = arrayOfNulls<ByteArray>(others.size)
        val wt = IntArray(others.size)
        val sx = IntArray(others.size)
        val sy = IntArray(others.size)
        for (bx in 0 until bw) {
            val k = by * bw + bx
            val x0 = bx * BLOCK
            val x1 = minOf(x0 + BLOCK, w)
            val n = x1 - x0
            var count = 0
            var total = 16
            for (i in others.indices) {
                val weight = weights[i][k]
                if (weight == 0) continue
                use[count] = others[i].nv21
                wt[count] = weight
                sx[count] = shifts[i][k].dx
                sy[count] = shifts[i][k].dy
                total += weight
                count++
            }
            if (count == 0) {
                for (y in y0 until y1) System.arraycopy(src, y * w + x0, dst, y * w + x0, n)
                for (cy in y0 / 2 until y1 / 2) System.arraycopy(src, lumaSize + cy * w + x0, dst, lumaSize + cy * w + x0, n)
                continue
            }
            val half = total / 2
            // Luma: the frames one after another along each row, so every read runs straight.
            for (y in y0 until y1) {
                val row = y * w + x0
                for (x in 0 until n) acc[x] = (src[row + x].toInt() and 0xFF) * 16
                for (j in 0 until count) {
                    val px = use[j]!!
                    val o = (y + sy[j]) * w + x0 + sx[j]
                    val weight = wt[j]
                    for (x in 0 until n) acc[x] += (px[o + x].toInt() and 0xFF) * weight
                }
                for (x in 0 until n) dst[row + x] = ((acc[x] + half) / total).toByte()
            }
            // Chroma: the block's half-size V,U pairs, each frame shifted by half its luma shift.
            val c0 = x0 / 2
            val cn = n / 2
            for (cy in y0 / 2 until y1 / 2) {
                val row = lumaSize + cy * w + 2 * c0
                for (c in 0 until cn) {
                    accV[c] = (src[row + 2 * c].toInt() and 0xFF) * 16
                    accU[c] = (src[row + 2 * c + 1].toInt() and 0xFF) * 16
                    totals[c] = 16
                }
                for (j in 0 until count) {
                    val oy = cy + Math.floorDiv(sy[j] + 1, 2)
                    if (oy < 0 || oy >= h / 2) continue
                    val ox0 = c0 + Math.floorDiv(sx[j] + 1, 2)
                    val px = use[j]!!
                    val weight = wt[j]
                    val base = lumaSize + oy * w
                    for (c in 0 until cn) {
                        val ox = ox0 + c
                        if (ox < 0 || ox >= w / 2) continue
                        accV[c] += (px[base + 2 * ox].toInt() and 0xFF) * weight
                        accU[c] += (px[base + 2 * ox + 1].toInt() and 0xFF) * weight
                        totals[c] += weight
                    }
                }
                for (c in 0 until cn) {
                    val t = totals[c]
                    dst[row + 2 * c] = ((accV[c] + t / 2) / t).toByte()
                    dst[row + 2 * c + 1] = ((accU[c] + t / 2) / t).toByte()
                }
            }
        }
    }
}
