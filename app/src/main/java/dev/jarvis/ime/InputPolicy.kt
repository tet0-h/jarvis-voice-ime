package dev.jarvis.ime

import android.text.InputType
import android.view.inputmethod.EditorInfo

internal object InputPolicy {
    const val TEST_TEXT = "JARVIS テスト"
    fun allows(inputType: Int, imeOptions: Int): Boolean {
        if (imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING != 0) return false
        val variation = inputType and InputType.TYPE_MASK_VARIATION
        return when (inputType and InputType.TYPE_MASK_CLASS) {
            InputType.TYPE_CLASS_TEXT -> variation != InputType.TYPE_TEXT_VARIATION_PASSWORD &&
                variation != InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD &&
                variation != InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD
            InputType.TYPE_CLASS_NUMBER -> false // No text insertion or recording in numeric/PIN fields.
            else -> false
        }
    }
    fun canInsert(selectionStart: Int, selectionEnd: Int) =
        selectionStart >= 0 && selectionStart == selectionEnd
}

