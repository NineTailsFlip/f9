package dev.f9

import life.furrer.nine.core.NineSurface
import life.furrer.nine.core.settings.NineSettingsActivity
import life.furrer.nine.core.settings.SettingsScreen

/** F9's Settings; Theme, Backup and About come from :core like in every Nine app. */
class SettingsActivity : NineSettingsActivity() {
    override fun buildAppSections(screen: SettingsScreen, surface: NineSurface) {
        screen.section("Photos") {
            toggle(
                label = "Shutter sound",
                get = { Prefs.shutterSound(this@SettingsActivity) },
                set = { Prefs.setShutterSound(this@SettingsActivity, it) },
                on = "on",
                off = "off",
            )
            choice(
                label = "JPEG quality",
                options = { Prefs.QUALITIES },
                get = { Prefs.quality(this@SettingsActivity) },
                set = { it?.let { q -> Prefs.setQuality(this@SettingsActivity, q) } },
                render = { "$it%" },
            )
            toggle(
                label = "Grid",
                get = { Prefs.grid(this@SettingsActivity) },
                set = { Prefs.setGrid(this@SettingsActivity, it) },
                on = "shown",
                off = "hidden",
            )
        }
    }
}
