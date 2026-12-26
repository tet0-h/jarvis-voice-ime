package dev.jarvis.ime

import org.junit.Assert.*
import org.junit.Test

class DraftSessionTest {
    @Test fun previewDoesNotCommitOrDuplicateFinal() {
        val draft = DraftSession()
        val token = draft.start()!!
        draft.preview(token, "こんに")
        assertEquals("こんに", draft.partial)
        assertEquals("", draft.text)
        assertFalse(draft.confirm { error("Must not write while listening") })
        assertTrue(draft.finish(token, "こんにちは。"))
        assertFalse(draft.finish(token, "重複"))
        assertEquals("こんにちは。", draft.text)
        assertEquals("", draft.partial)
    }

    @Test fun resetRejectsCallbacksFromOldInputField() {
        val draft = DraftSession()
        val old = draft.start()!!
        draft.reset()
        val now = draft.start()!!
        draft.preview(old, "古い値")
        assertFalse(draft.finish(old, "古い結果"))
        assertEquals("", draft.partial)
        assertTrue(draft.finish(now, "新しい値"))
        assertEquals("新しい値", draft.text)
    }

    @Test fun writeFailureRetainsDraftAndSuccessCannotDoubleCommit() {
        val draft = DraftSession()
        draft.finish(draft.start()!!, "本文")
        assertFalse(draft.confirm { false })
        assertEquals("本文", draft.text)
        assertTrue(draft.confirm { it == "本文" })
        assertFalse(draft.confirm { error("Must not write twice") })
    }

    @Test fun cancelCaptureKeepsOnlyFinalizedDraftAndUndoWorks() {
        val draft = DraftSession()
        draft.finish(draft.start()!!, "一。")
        draft.finish(draft.start()!!, "二。")
        val prior = draft.start()!!
        draft.preview(prior, "途中")
        draft.cancelCapture()
        assertFalse(draft.finish(prior, "遅い結果"))
        assertEquals("一。二。", draft.text)
        assertTrue(draft.undoLast())
        assertEquals("一。", draft.text)
    }

    @Test fun draftHasLengthLimitAndBlankResultsAreIgnored() {
        val draft = DraftSession()
        assertFalse(draft.finish(draft.start()!!, " "))
        assertTrue(draft.finish(draft.start()!!, "あ".repeat(4300)))
        assertEquals(4000, draft.text.length)
        assertNull(draft.start())
    }

    @Test fun insertsSpaceOnlyBetweenAsciiWordsWithoutAffectingJapanese() {
        val en = DraftSession()
        assertTrue(en.finish(en.start()!!, "TypeScript"))
        assertTrue(en.finish(en.start()!!, "Vite"))
        assertTrue(en.finish(en.start()!!, "3.5"))
        assertEquals("TypeScript Vite 3.5", en.text)

        val punctuated = DraftSession()
        assertTrue(punctuated.finish(punctuated.start()!!, "Hello."))
        assertTrue(punctuated.finish(punctuated.start()!!, "World"))
        assertEquals("Hello. World", punctuated.text)

        val ja = DraftSession()
        assertTrue(ja.finish(ja.start()!!, "今日は"))
        assertTrue(ja.finish(ja.start()!!, "TypeScript"))
        assertTrue(ja.finish(ja.start()!!, "を使います。"))
        assertTrue(ja.finish(ja.start()!!, "明日は晴れです。"))
        assertEquals("今日はTypeScriptを使います。明日は晴れです。", ja.text)

        val newline = DraftSession()
        assertTrue(newline.finish(newline.start()!!, "XREAL"))
        assertEquals(VoiceResult.NEWLINE, newline.finishSpeech(newline.start(forVoice = true)!!, "ジャービス、改行", 10))
        assertTrue(newline.finish(newline.start()!!, "AURA"))
        assertEquals("XREAL\nAURA", newline.text)

        val nearLimit = DraftSession()
        assertTrue(nearLimit.finish(nearLimit.start()!!, "a".repeat(3999)))
        assertFalse(nearLimit.finish(nearLimit.start()!!, "b"))
        assertEquals(3999, nearLimit.text.length)
    }
}

