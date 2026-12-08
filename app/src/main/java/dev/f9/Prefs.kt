package dev.f9

import android.content.Context
import life.furrer.nine.core.prefs.NinePrefs

/** The flash, as "1" cycles it. */
enum class Flash(val label: String) {
    OFF("off"),
    AUTO("auto"),
    ON("on"),
}

/** F9's own settings, in the same prefs file as core's so Settings' Backup exports them together. */
object Prefs {
    private const val KEY_SHUTTER_SOUND = "shutter_sound"
    private const val KEY_QUALITY = "jpeg_quality"
    private const val KEY_GRID = "grid"
    private const val KEY_FLASH = "flash"
    private const val KEY_TIMER = "timer_seconds"
    private const val KEY_FRONT = "front_camera"

    /** The self-timer's choices, as "2" cycles them; 0 is off. */
    val TIMERS = listOf(0, 3, 10)

    /** The JPEG qualities Settings offers. */
    val QUALITIES = listOf(85, 90, 95, 100)

    private fun prefs(context: Context) = NinePrefs.of(context)

    fun shutterSound(context: Context): Boolean = prefs(context).getBoolean(KEY_SHUTTER_SOUND, true)
    fun setShutterSound(context: Context, value: Boolean) = prefs(context).edit().putBoolean(KEY_SHUTTER_SOUND, value).apply()

    fun quality(context: Context): Int = prefs(context).getInt(KEY_QUALITY, 95).takeIf { it in QUALITIES } ?: 95
    fun setQuality(context: Context, value: Int) = prefs(context).edit().putInt(KEY_QUALITY, value).apply()

    fun grid(context: Context): Boolean = prefs(context).getBoolean(KEY_GRID, false)
    fun setGrid(context: Context, value: Boolean) = prefs(context).edit().putBoolean(KEY_GRID, value).apply()

    fun flash(context: Context): Flash =
        runCatching { Flash.valueOf(prefs(context).getString(KEY_FLASH, null) ?: "") }.getOrDefault(Flash.OFF)
    fun setFlash(context: Context, value: Flash) = prefs(context).edit().putString(KEY_FLASH, value.name).apply()

    fun timer(context: Context): Int = prefs(context).getInt(KEY_TIMER, 0).takeIf { it in TIMERS } ?: 0
    fun setTimer(context: Context, value: Int) = prefs(context).edit().putInt(KEY_TIMER, value).apply()

    /** Whether the last camera used was the front one, so F9 opens on it again. */
    fun front(context: Context): Boolean = prefs(context).getBoolean(KEY_FRONT, false)
    fun setFront(context: Context, value: Boolean) = prefs(context).edit().putBoolean(KEY_FRONT, value).apply()
}
