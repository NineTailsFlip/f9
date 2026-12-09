package dev.f9

import java.util.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SteadyTest {

    private val ms = 1_000_000L

    /** Feeds [seconds] of 200 Hz samples: gravity on z plus noise of [amplitude] (m/s²). */
    private fun ShakeMath.feed(fromNs: Long, seconds: Double, amplitude: Float, random: Random = Random(1)): Long {
        var t = fromNs
        val end = fromNs + (seconds * 1e9).toLong()
        while (t < end) {
            add(
                (random.nextGaussian() * amplitude).toFloat(),
                (random.nextGaussian() * amplitude).toFloat(),
                9.81f + (random.nextGaussian() * amplitude).toFloat(),
                t,
            )
            t += 5 * ms
        }
        return t
    }

    @Test
    fun `the shake is the noise around gravity`() {
        val math = ShakeMath()
        val t = math.feed(0, 2.0, 0.1f)
        val rms = math.rms(t, 200 * ms)!!
        // Three axes of 0.1 each: about 0.17.
        assertEquals(0.17f, rms, 0.04f)
    }

    @Test
    fun `holding the phone at an angle is not shake`() {
        val math = ShakeMath()
        var t = 0L
        while (t < 1_000 * ms) {
            math.add(0f, 6.9f, 6.9f, t)
            t += 5 * ms
        }
        assertTrue(math.rms(t, 100 * ms)!! < 0.01f)
    }

    @Test
    fun `too few samples say nothing`() {
        val math = ShakeMath()
        math.add(0f, 0f, 9.81f, 0)
        math.add(0f, 0f, 9.81f, 5 * ms)
        assertEquals(null, math.rms(5 * ms, 100 * ms))
    }

    @Test
    fun `the baseline ignores the jolt of the key`() {
        val math = ShakeMath()
        var t = math.feed(0, 1.5, 0.05f)
        t = math.feed(t, 0.1, 1.5f, Random(2))
        val baseline = math.baseline(t)
        assertNotNull(baseline)
        assertTrue("baseline $baseline", baseline!! < 0.2f)
    }

    @Test
    fun `it fires once the hand is back to its usual calm`() {
        assertFalse(SteadyRules.fire(50 * ms, 0.01f, 0.1f)) // too soon after the key
        assertTrue(SteadyRules.fire(150 * ms, 0.12f, 0.1f))
        assertFalse(SteadyRules.fire(150 * ms, 0.4f, 0.1f))
        assertTrue(SteadyRules.fire(SteadyRules.MAX_WAIT_NS, 3f, 0.1f)) // never waits forever
        assertTrue(SteadyRules.fire(150 * ms, null, 0.1f)) // no sensor
        assertTrue(SteadyRules.fire(150 * ms, 0.02f, null)) // lying still
    }

    @Test
    fun `the exposure limit follows the shake`() {
        assertEquals(250 * ms, SteadyRules.exposureLimitNs(0.02f))
        assertEquals(65 * ms, SteadyRules.exposureLimitNs(0.04f))
        assertEquals(66 * ms, SteadyRules.exposureLimitNs(0.036f))
        assertEquals(26 * ms, SteadyRules.exposureLimitNs(0.1f))
        assertEquals(25 * ms, SteadyRules.exposureLimitNs(0.5f))
        assertEquals(1_000_000_000L / 30, SteadyRules.exposureLimitNs(null))
    }
}
