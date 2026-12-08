package dev.f9

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.View
import android.widget.FrameLayout
import kotlin.math.roundToInt

/** Holds the preview at the photo's shape (3:4 upright), as large as the space allows and
 *  centered, with whatever sits on the picture (the grid, the countdown) sized to match. */
class PhotoFrame(context: Context) : FrameLayout(context) {

    /** Long side over short side; the frame stands upright, like the phone. */
    var aspect: Float = CameraMath.PHOTO_ASPECT
        set(value) {
            field = value
            requestLayout()
        }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val availableW = MeasureSpec.getSize(widthMeasureSpec)
        val availableH = MeasureSpec.getSize(heightMeasureSpec)
        var w = availableW
        var h = (w * aspect).roundToInt()
        if (h > availableH) {
            h = availableH
            w = (h / aspect).roundToInt()
        }
        super.onMeasure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY))
    }
}

/** Rule-of-thirds lines over the picture, faint enough not to get in the way. */
class GridView(context: Context) : View(context) {
    private val paint = Paint().apply {
        color = 0x66FFFFFF
        strokeWidth = 1f
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        for (i in 1..2) {
            canvas.drawLine(w * i / 3, 0f, w * i / 3, h, paint)
            canvas.drawLine(0f, h * i / 3, w, h * i / 3, paint)
        }
    }
}
