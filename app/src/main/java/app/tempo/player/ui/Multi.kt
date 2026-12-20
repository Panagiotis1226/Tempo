package app.tempo.player.ui

import android.content.Context
import android.util.AttributeSet
import android.view.View
import android.view.ViewGroup

/** How multi-screen arranges its pictures, and what it concludes when a stream is cut off. */
object Multi {
    const val MAX = 4

    /** A screen's place, as fractions of the whole: left, top, right, bottom. */
    class Slot(val left: Float, val top: Float, val right: Float, val bottom: Float)

    private val WHOLE = Slot(0f, 0f, 1f, 1f)

    /**
     * Where screen [index] goes when [count] are shown. Every place has the shape of the whole,
     * so a 16:9 picture fills its place on a 16:9 television. Null for a screen that is not shown.
     *
     * @param expanded the screen that has been made full size, or -1
     */
    fun slot(count: Int, index: Int, expanded: Int = -1): Slot? {
        if (expanded >= 0) return if (index == expanded) WHOLE else null
        if (index !in 0 until count) return null
        return when (count) {
            // Side by side, each half the width and so half the height, in the middle.
            2 -> Slot(index * 0.5f, 0.25f, (index + 1) * 0.5f, 0.75f)
            // One large on the left, two small stacked on the right.
            3 -> if (index == 0) Slot(0f, 1 / 6f, 2 / 3f, 5 / 6f) else Slot(2 / 3f, 1 / 6f + (index - 1) / 3f, 1f, 1 / 6f + index / 3f)
            else -> Slot(index % 2 * 0.5f, index / 2 * 0.5f, index % 2 * 0.5f + 0.5f, index / 2 * 0.5f + 0.5f)
        }
    }

    /**
     * True when a stream that was playing stopped because the provider only lets the account
     * open so many at once: it was cut just after another screen opened a stream, and the
     * account's limit is lower than the number of streams that were then open. Opening it again
     * would only take the stream away from another screen in turn, so it is left closed.
     *
     * @param limit how many streams the provider said the account may open, 0 when it did not say
     * @param open how many screens had a stream open, this one included
     * @param cutAfterOtherMs how long after another screen last opened a stream this one was cut
     */
    fun cutOffByLimit(limit: Int, open: Int, cutAfterOtherMs: Long): Boolean =
        limit in 1 until open && cutAfterOtherMs in -1_000..LIMIT_WINDOW_MS

    // A cut is only noticed once the player reads the stream again, which can be several
    // seconds after it happened when plenty was held.
    const val LIMIT_WINDOW_MS = 30_000L
}

/** Lays the screens of multi-screen out in the places [Multi.slot] gives them. */
class ScreenGrid @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : ViewGroup(context, attrs) {
    var count = Multi.MAX
        set(value) {
            field = value; requestLayout()
        }

    /** The screen shown full size, or -1 for all of them. */
    var expanded = -1
        set(value) {
            field = value; requestLayout()
        }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = MeasureSpec.getSize(heightMeasureSpec)
        setMeasuredDimension(w, h)
        for (i in 0 until childCount) {
            val s = Multi.slot(count, i, expanded) ?: continue
            getChildAt(i).measure(
                MeasureSpec.makeMeasureSpec(Math.round(s.right * w) - Math.round(s.left * w), MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(Math.round(s.bottom * h) - Math.round(s.top * h), MeasureSpec.EXACTLY),
            )
        }
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val w = r - l
        val h = b - t
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            val s = Multi.slot(count, i, expanded)
            // A screen with no place is hidden by its owner; it keeps the bounds it had.
            if (s == null || child.visibility == View.GONE) continue
            child.layout(Math.round(s.left * w), Math.round(s.top * h), Math.round(s.right * w), Math.round(s.bottom * h))
        }
    }
}
