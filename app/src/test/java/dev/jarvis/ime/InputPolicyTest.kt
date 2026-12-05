package dev.jarvis.ime

import android.text.InputType
import android.view.inputmethod.EditorInfo
import org.junit.Assert.*
import org.junit.Test

class InputPolicyTest {
    private val text = InputType.TYPE_CLASS_TEXT
    @Test fun standardText() {
        assertTrue(InputPolicy.allows(text, 0))
        assertTrue(InputPolicy.allows(text or InputType.TYPE_TEXT_VARIATION_WEB_EDIT_TEXT, 0))
    }
    @Test fun passwordVariations() {
        listOf(InputType.TYPE_TEXT_VARIATION_PASSWORD, InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
            InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD).forEach {
            assertFalse(InputPolicy.allows(text or it or InputType.TYPE_TEXT_FLAG_MULTI_LINE, 0))
        }
    }
    @Test fun numericAndUnmarkedFields() {
        assertFalse(InputPolicy.allows(InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD, 0))
        assertFalse(InputPolicy.allows(InputType.TYPE_CLASS_NUMBER, 0))
        assertFalse(InputPolicy.allows(InputType.TYPE_NULL, 0))
    }
    @Test fun privateFieldFlag() {
        assertFalse(InputPolicy.allows(text, EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING))
    }
    @Test fun doNotReplaceSelection() {
        assertTrue(InputPolicy.canInsert(0, 0))
        assertTrue(InputPolicy.canInsert(5, 5))
        assertFalse(InputPolicy.canInsert(0, 5))
        assertFalse(InputPolicy.canInsert(5, 0))
        assertFalse(InputPolicy.canInsert(-1, -1))
    }
}
