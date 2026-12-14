package com.voiceclean.app.ime

import android.text.InputType
import android.view.inputmethod.EditorInfo
import com.voiceclean.app.ui.DictationInsert

/** Pure rules about the text field the keyboard is attached to. */
object EditorRules {
    fun isPassword(inputType: Int): Boolean {
        val variation = inputType and InputType.TYPE_MASK_VARIATION
        return when (inputType and InputType.TYPE_MASK_CLASS) {
            InputType.TYPE_CLASS_TEXT -> variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
                variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD ||
                variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD
            InputType.TYPE_CLASS_NUMBER -> variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD
            else -> false
        }
    }

    /** The app asked keyboards not to learn from this field (incognito etc.): keep it out of History. */
    fun isPrivate(imeOptions: Int): Boolean = imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING != 0

    /**
     * The string to `commitText`: [text] plus the spaces the Home editor would add ([DictationInsert]).
     * [before] / [after] are the characters around the caret or selection (the selection itself gets replaced).
     */
    fun commitString(before: CharSequence?, after: CharSequence?, text: String): String {
        val b = before?.toString().orEmpty()
        val old = b + after?.toString().orEmpty()
        val r = DictationInsert.apply(old, b.length, b.length, 0, text)
        return r.text.substring(b.length, b.length + r.insertedLen)
    }
}
