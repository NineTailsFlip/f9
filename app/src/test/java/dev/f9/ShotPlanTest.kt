package dev.f9

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ShotPlanTest {

    private val ms = 1_000_000L
    private val iso = 100..16000

    @Test
    fun `daylight keeps the auto exposure and picks the sharpest of three`() {
        val plan = ShotPlan.of(2 * ms, 100, 33 * ms, iso)
        assertEquals(ShotPlan(frames = 3, merge = false, exposureNs = 2 * ms, iso = 100), plan)
    }

    @Test
    fun `indoors in the hand the exposure grows to a thirtieth to lower the iso`() {
        // The camera chose 1/100 s at ISO 800; the hand allows 1/25 s.
        val plan = ShotPlan.of(10 * ms, 800, 40 * ms, iso)
        assertEquals(30 * ms, plan.exposureNs) // 33 ms cut to whole mains periods
        assertEquals(267, plan.iso)
        assertEquals(4, plan.frames)
    }

    @Test
    fun `a long exposure is shortened and the iso raised to the same brightness`() {
        val plan = ShotPlan.of(100 * ms, 400, 25 * ms, iso)
        assertEquals(20 * ms, plan.exposureNs)
        assertEquals(2000, plan.iso)
        assertTrue(plan.merge)
        assertEquals(6, plan.frames)
    }

    @Test
    fun `past the highest iso the exposure grows a little and no further`() {
        // 200 ms at ISO 3200: far too dark to hold.
        val plan = ShotPlan.of(200 * ms, 3200, 40 * ms, iso)
        assertEquals(ShotPlan.MAX_ISO, plan.iso)
        assertEquals(60 * ms, plan.exposureNs)
    }

    @Test
    fun `on a table the exposure grows to the limit and the iso falls`() {
        // What the thor2's auto-exposure chose in a dim room: 60 ms at ISO 971.
        val plan = ShotPlan.of(60 * ms, 971, 250 * ms, iso)
        assertEquals(250 * ms, plan.exposureNs) // ISO 100 would need 583 ms
        assertEquals(233, plan.iso)
        assertEquals(4, plan.frames)
    }

    @Test
    fun `under 60 hz lamps the exposure is whole periods of them`() {
        val plan = ShotPlan.of(10 * ms, 800, 40 * ms, iso, flickerPeriodNs = 8_333_333L)
        assertEquals(24_999_999L, plan.exposureNs)
    }

    @Test
    fun `the auto exposure's own choice is never cut`() {
        assertEquals(15 * ms, ShotPlan.antiBanding(15 * ms, 10 * ms, 15 * ms))
        assertEquals(10 * ms, ShotPlan.antiBanding(15 * ms, 10 * ms, 12 * ms))
        assertEquals(5 * ms, ShotPlan.antiBanding(5 * ms, 10 * ms, 1 * ms))
    }

    @Test
    fun `without the auto exposure's numbers the camera's own exposure is locked`() {
        val plan = ShotPlan.of(null, null, 33 * ms, iso)
        assertFalse(plan.manual)
        assertEquals(3, plan.frames)
    }

    @Test
    fun `more noise, more frames`() {
        assertEquals(listOf(3, 4, 5, 6), listOf(100, 300, 800, 2000).map(ShotPlan::framesFor))
    }
}
