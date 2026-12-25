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

internal data class EditorTarget(
    val packageName: String,
    val fieldId: Int,
    val fieldName: String?,
    val inputType: Int,
    val imeOptions: Int,
    val hintText: String? = null,
    val label: String? = null,
) {
    val allowed: Boolean get() = InputPolicy.allows(inputType, imeOptions)

    fun sameRestartTarget(other: EditorTarget?, restarting: Boolean): Boolean =
        restarting && other != null && allowed && other.allowed && this == other

    companion object {
        fun from(info: EditorInfo?): EditorTarget? {
            val pkg = info?.packageName?.takeIf { it.isNotBlank() } ?: return null
            return EditorTarget(
                packageName = pkg,
                fieldId = info.fieldId,
                fieldName = info.fieldName?.toString(),
                inputType = info.inputType,
                imeOptions = info.imeOptions,
                hintText = info.hintText?.toString(),
                label = info.label?.toString(),
            )
        }
    }
}


