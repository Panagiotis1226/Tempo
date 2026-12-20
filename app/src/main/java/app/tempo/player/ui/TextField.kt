package app.tempo.player.ui

import android.content.Context
import android.os.Build
import android.util.AttributeSet
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.widget.EditText

/**
 * Every text field in the app. It tells the on-screen keyboard what the field is for.
 *
 * Fire TV's keyboard covers the whole screen, so the label beside a field cannot be seen while
 * typing. The keyboard has a text area of its own that shows the field's hint and what has been
 * typed, but leaves it out for a field that asks for no "extract" view, which is how fields are
 * set up for keyboards that only cover part of the screen. On Amazon devices that request is
 * therefore taken back, and the keyboard is always given a name for the field.
 */
class TextField @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null, defStyle: Int = android.R.attr.editTextStyle) :
    EditText(context, attrs, defStyle) {

    /** What the field holds, in a word or two. The hint is used when this is not set. */
    var fieldName: CharSequence? = null

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
        val connection = super.onCreateInputConnection(outAttrs)
        describe(outAttrs, fieldName ?: hint, coversScreen)
        return connection
    }

    companion object {
        /** Replaced in tests. */
        var coversScreen: Boolean = Build.MANUFACTURER.equals("Amazon", ignoreCase = true)

        fun describe(info: EditorInfo, name: CharSequence?, coversScreen: Boolean) {
            if (!name.isNullOrEmpty()) {
                info.label = name
                if (info.hintText.isNullOrEmpty()) info.hintText = name
            }
            if (coversScreen) {
                info.imeOptions = info.imeOptions and (EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN).inv()
            }
        }
    }
}
