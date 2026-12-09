package dev.f9

import android.app.Application
import io.github.ninetailsflip.update.SetupChoices
import life.furrer.nine.core.KeyHelp
import life.furrer.nine.core.Nine
import life.furrer.nine.core.NineApp
import life.furrer.nine.core.NineSurface

class F9Application : Application() {
    override fun onCreate() {
        super.onCreate()
        Nine.init(f9App)
        // The font and hint bar chosen in the phone's first-time setup. Updates come through the
        // phone's Settings → Updates (nine.update.repo in the manifest), not from F9 itself.
        SetupChoices.adopt(this)
    }
}

private val f9App = NineApp(
    id = "f9",
    name = "F9",
    tagline = "Camera on 9 keys",
    settingsActivity = SettingsActivity::class.java,
    websiteUrl = "https://github.com/NineTailsFlip/f9",
    sourceUrl = "https://github.com/NineTailsFlip/f9",
    trackerUrl = "https://github.com/NineTailsFlip/f9/issues",
    surfaces = listOf(
        NineSurface(
            id = "",
            name = "F9",
            introText = """
                F9 ("Foto on 9 keys") is the camera of a keypad phone with no touchscreen, in the
                look and with the keys of the Nine apps.

                The picture fills the screen at the photo's shape; OK, the camera key or a volume
                key takes the photo. It goes to DCIM/Camera, where the gallery and every app find
                it, and "0" opens it.

                Everything else is automatic. F9 waits for the first steady moment after the key,
                keeps each frame short enough for how much the hand shakes, and takes a short
                burst. It keeps the sharpest frame or, in dim light, stacks the frames into one
                with less noise.

                Up and Down zoom, Left and Right make the picture lighter or darker. The camera
                focuses by itself; "5" makes it focus on the middle. "1" sets the flash, "2" the
                self-timer, "3" switches between the back and front cameras, "#" shows a grid.

                Other apps can ask F9 for one photo (to attach it, say): after the shot F9 shows
                it, OK hands it over and Back takes another.
            """.trimIndent(),
            keyMap = listOf(
                KeyHelp("OK", "Take a photo."),
                KeyHelp("Camera key", "Take a photo."),
                KeyHelp("Volume up / down", "Take a photo."),
                KeyHelp("Up / Down", "Zoom in/out."),
                KeyHelp("Left / Right", "Darker/lighter."),
                KeyHelp("5", "Focus on the middle."),
                KeyHelp("1", "Flash: off, auto, on."),
                KeyHelp("2", "Self-timer: off, 3 s, 10 s."),
                KeyHelp("3", "Back or front camera."),
                KeyHelp("#", "Show or hide the grid."),
                KeyHelp("0", "Open the last photo."),
                KeyHelp("*", "Open the menu."),
                KeyHelp("Hold *", "Open Settings."),
                KeyHelp("Back", "Cancel the timer; without one, close."),
            ),
        ),
    ),
)
