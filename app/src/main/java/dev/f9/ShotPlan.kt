package dev.f9

import kotlin.math.roundToInt

/** How a photo is shot: [frames] frames of [exposureNs] at [iso] (both null: the camera's own
 *  exposure, locked for the burst), stacked into one when [merge], else the sharpest kept. */
data class ShotPlan(
    val frames: Int,
    val merge: Boolean,
    val exposureNs: Long?,
    val iso: Int?,
) {
    val manual: Boolean get() = exposureNs != null && iso != null

    companion object {
        /** The highest ISO a frame gets: above it the sensor only multiplies its noise, and more
         *  frames do better. */
        const val MAX_ISO = 3200

        /** A hand-held exposure is made no longer than this to lower the ISO: moving people stay
         *  sharp at 1/30 s. On a table the whole limit is used. */
        const val HANDHELD_LENGTHEN_NS = 33_000_000L

        /** A limit at least this long means the phone rests on something. */
        const val RESTING_LIMIT_NS = 200_000_000L

        /** Builds the plan from the exposure the camera's auto-exposure settled on in the preview
         *  ([aeExposureNs] at [aeIso]) and the longest exposure the hand allows ([limitNs]).
         *
         *  The brightness stays the auto-exposure's; only how it is reached changes. An exposure
         *  longer than the limit is shortened and the ISO raised; one shorter than the hand
         *  allows is lengthened to bring the ISO down (to 1/30 s in the hand, to the limit on a
         *  table), as long as the ISO is above its lowest. Past [MAX_ISO] the exposure grows again
         *  a little (up to half as long again as the limit) before the photo is let get darker.
         *  Exposures of 10 ms and more are whole periods of the mains [flickerPeriodNs], so lamps
         *  don't band. The noisier the frames, the more of them are averaged. */
        fun of(aeExposureNs: Long?, aeIso: Int?, limitNs: Long, isoRange: IntRange, flickerPeriodNs: Long = 10_000_000L): ShotPlan {
            if (aeExposureNs == null || aeIso == null || aeExposureNs <= 0 || aeIso <= 0) {
                return ShotPlan(frames = 3, merge = false, exposureNs = null, iso = null)
            }
            val light = aeExposureNs.toDouble() * aeIso
            val lengthen = if (limitNs >= RESTING_LIMIT_NS) limitNs else minOf(limitNs, HANDHELD_LENGTHEN_NS)
            val atLowestIso = (light / isoRange.first).toLong()
            var exposure = minOf(maxOf(aeExposureNs, minOf(lengthen, atLowestIso)), limitNs)
            exposure = antiBanding(exposure, flickerPeriodNs, aeExposureNs)
            var iso = (light / exposure).roundToInt()
            val maxIso = minOf(MAX_ISO, isoRange.last)
            if (iso > maxIso) {
                iso = maxIso
                exposure = antiBanding(minOf((light / iso).toLong(), limitNs * 3 / 2), flickerPeriodNs, aeExposureNs)
            }
            iso = iso.coerceIn(isoRange)
            val frames = framesFor(iso)
            return ShotPlan(frames = frames, merge = frames > 3, exposureNs = exposure, iso = iso)
        }

        /** [exposure] cut to whole periods of the flicker when it is at least one period long (and
         *  wasn't already the auto-exposure's own choice). */
        fun antiBanding(exposure: Long, periodNs: Long, aeExposureNs: Long): Long {
            if (exposure == aeExposureNs || periodNs <= 0 || exposure < periodNs) return exposure
            return exposure / periodNs * periodNs
        }

        /** Bright light: three frames, the sharpest kept. Dimmer: more frames, stacked; noise
         *  falls with the square root of their number. */
        fun framesFor(iso: Int): Int = when {
            iso <= 160 -> 3
            iso <= 400 -> 4
            iso <= 1000 -> 5
            else -> 6
        }
    }
}
