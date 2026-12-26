package dev.jarvis.ime

import org.junit.Assert.*
import org.junit.Test

class VoiceCommandTest {
    private fun parse(text: String) = VoiceCommandParser.parse(text)
    private fun say(draft: DraftSession, text: String, now: Long = 100) =
        draft.finishSpeech(draft.start(forVoice = true)!!, text, now)

    @Test fun exactCommandsAllowKanaEnglishAndAsrPunctuation() {
        assertEquals(VoiceCommand.Confirm, parse(" ジャービス、確定。 "))
        assertEquals(VoiceCommand.Confirm, parse("jarvis　確定して！"))
        assertEquals(VoiceCommand.Undo, parse("ジャービス元に戻して"))
        assertEquals(VoiceCommand.Undo, parse("JARVIS, 戻して."))
        assertEquals(VoiceCommand.Replace("バイト", "Vite"), parse("ジャービス、バイトをViteに変更して。"))
    }

    @Test fun proseIsNotACommand() {
        listOf("このジャービス、確定。", "確定して", "ジャービスは便利。", "JARVISX", "元に戻してからもう一度").forEach {
            assertEquals(VoiceCommand.Text(it), parse(it))
        }
        assertEquals(VoiceCommand.Unknown, parse("ジャービス、確定？"))
        assertEquals(VoiceCommand.Unknown, parse("ジャービス、確定したい。"))
        assertEquals(VoiceCommand.Unknown, parse("ジャービス、あれをこれをそれに変更"))
    }

    @Test fun escapePreservesLiteralPayloadAndDoesNotExecuteIt() {
        val draft = DraftSession()
        assertEquals(VoiceResult.APPENDED, say(draft, "ジャービス、文字として入力：ジャービス、確定。"))
        assertEquals("ジャービス、確定。", draft.text)
    }

    @Test fun replaceEditsOnlyDraftAndIsUndoable() {
        val draft = DraftSession()
        assertEquals(VoiceResult.APPENDED, say(draft, "バイトを使います。"))
        assertEquals(VoiceResult.REPLACED, say(draft, "ジャービス、バイトをViteに変更。"))
        assertEquals("Viteを使います。", draft.text)
        assertEquals(VoiceResult.UNDONE, say(draft, "ジャービス、元に戻して。"))
        assertEquals("バイトを使います。", draft.text)
    }

    @Test fun ambiguousIncludingOverlappingAndMissingMatchesAreNoOps() {
        val draft = DraftSession()
        say(draft, "あああ")
        val revision = draft.revision
        assertEquals(VoiceResult.AMBIGUOUS, say(draft, "ジャービス、ああをいに変更"))
        assertEquals(VoiceResult.NOT_FOUND, say(draft, "ジャービス、かをきに変更"))
        assertEquals(VoiceResult.UNCHANGED, say(draft, "ジャービス、あああをあああに変更"))
        assertEquals("あああ", draft.text)
        assertEquals(revision, draft.revision)
    }

    @Test fun commandDoesNotAppendOrReexecuteFromDuplicateFinal() {
        val draft = DraftSession()
        say(draft, "晴れ。")
        val token = draft.start(forVoice = true)!!
        assertEquals(VoiceResult.CONFIRM, draft.finishSpeech(token, "ジャービス、確定。", 100))
        assertEquals(VoiceResult.STALE, draft.finishSpeech(token, "ジャービス、確定。", 100))
        var calls = 0
        assertTrue(draft.confirm { assertEquals("晴れ。", it); calls++; true })
        assertFalse(draft.confirm { calls++; true })
        assertEquals(1, calls)
    }

    @Test fun resetAndFailedCommitDoNotInsertStaleSpeechOrLoseDraft() {
        val draft = DraftSession()
        say(draft, "晴れ。")
        assertEquals(VoiceResult.CONFIRM, say(draft, "ジャービス確定。"))
        assertFalse(draft.confirm { false })
        assertEquals("晴れ。", draft.text)
        val token = draft.start(forVoice = true)!!
        draft.reset()
        assertEquals(VoiceResult.STALE, draft.finishSpeech(token, "ジャービス確定。", 100))
        assertEquals("", draft.text)
    }

    @Test fun triggerOnlyAppliesToOneFinalAndExpiresAtTheDeadline() {
        val draft = DraftSession()
        say(draft, "晴れ。")
        assertEquals(VoiceResult.WAITING, say(draft, "ジャービス。", 200))
        assertEquals(VoiceResult.CONFIRM, say(draft, "確定。", 10_199))
        assertEquals(VoiceResult.APPENDED, say(draft, "確定。", 10_200))
        assertEquals(VoiceResult.WAITING, say(draft, "JARVIS", 20_000))
        assertTrue(draft.expireCommandWait(30_000))
        assertEquals(VoiceResult.APPENDED, say(draft, "元に戻して。", 30_000))
    }

    @Test fun aFullDraftCanStillTakeCommandsWithoutGrowingPastItsLimit() {
        val draft = DraftSession()
        say(draft, "A" + "a".repeat(3999))
        assertEquals(VoiceResult.TOO_LONG, say(draft, "ジャービス、AをABCに変更"))
        assertEquals(4000, draft.text.length)
        assertNull(draft.start())
        assertEquals(VoiceResult.UNDONE, say(draft, "ジャービス戻して"))
    }

    @Test fun noVoiceCommitIfTheRecordedCursorMovedOrWasNotCollapsed() {
        assertTrue(VoiceCursor(4, 4, 1).canConfirm(VoiceCursor(4, 4, 1)))
        assertFalse(VoiceCursor(4, 4, 2).canConfirm(VoiceCursor(4, 4, 1)))
        assertFalse(VoiceCursor(5, 5, 1).canConfirm(VoiceCursor(4, 4, 1)))
        assertFalse(VoiceCursor(4, 5, 1).canConfirm(VoiceCursor(4, 5, 1)))
        assertFalse(VoiceCursor(-1, -1, 1).canConfirm(VoiceCursor(-1, -1, 1)))
    }

    @Test fun extendedLocalCommandsParseStrictlyAndIgnoreUnprefixedImperatives() {
        assertEquals(VoiceCommand.Pause, parse("ジャービス、一時停止。"))
        assertEquals(VoiceCommand.Pause, parse("JARVIS一時停止して"))
        assertEquals(VoiceCommand.Pause, parse("ジャービス、マイク停止"))
        assertEquals(VoiceCommand.Newline, parse("ジャービス、改行。"))
        assertEquals(VoiceCommand.Newline, parse("jarvis 改行して"))
        assertEquals(VoiceCommand.DeleteLastSentence, parse("ジャービス、最後の一文を消して。"))
        assertEquals(VoiceCommand.DeleteLastSentence, parse("ジャービス最後の一文を削除して"))
        assertEquals(VoiceCommand.Delete("バイト"), parse("ジャービス、バイトを消して。"))
        assertEquals(VoiceCommand.Delete("テスト"), parse("JARVIS, テストを削除して"))
        assertEquals(VoiceCommand.DiscardRequest, parse("ジャービス、キャンセル"))
        assertEquals(VoiceCommand.DiscardRequest, parse("ジャービス、下書きを破棄。"))
        assertEquals(VoiceCommand.DiscardConfirm, parse("ジャービス、破棄して。"))
        assertEquals(VoiceCommand.DiscardCancel, parse("ジャービス、取り消し"))

        // M-05: imperative without wake word must be treated as plain text.
        assertEquals(VoiceCommand.Text("最後の一文を削除して"), parse("最後の一文を削除して"))
        assertEquals(VoiceCommand.Text("一時停止して"), parse("一時停止して"))
        assertEquals(VoiceCommand.Text("ジャービスを消して"), parse("ジャービスを消して"))
        assertEquals(VoiceCommand.Unknown, parse("ジャービス、一時停止？"))
        assertEquals(VoiceCommand.Unknown, parse("ジャービス、あれをこれを消して"))
    }

    @Test fun deletePhraseAndLastSentenceAndNewlineAreUndoableAndSafe() {
        val draft = DraftSession()
        assertEquals(VoiceResult.NO_TEXT, say(draft, "ジャービス、改行"))
        assertEquals(VoiceResult.NOT_FOUND, say(draft, "ジャービス、最後の一文を消して"))

        assertEquals(VoiceResult.APPENDED, say(draft, "今日は晴れです。"))
        assertEquals(VoiceResult.APPENDED, say(draft, "明日は雨です。"))
        assertEquals(VoiceResult.DELETED_SENTENCE, say(draft, "ジャービス、最後の一文を消して"))
        assertEquals("今日は晴れです。", draft.text)
        assertEquals(VoiceResult.UNDONE, say(draft, "ジャービス、戻して"))
        assertEquals("今日は晴れです。明日は雨です。", draft.text)

        assertEquals(VoiceResult.NEWLINE, say(draft, "ジャービス、改行"))
        assertEquals(VoiceResult.APPENDED, say(draft, "二行目"))
        assertEquals("今日は晴れです。明日は雨です。\n二行目", draft.text)
        assertEquals(VoiceResult.DELETED_SENTENCE, say(draft, "ジャービス、最後の一文を削除して"))
        assertEquals("今日は晴れです。明日は雨です。", draft.text)

        assertEquals(VoiceCommand.Unknown, parse("ジャービス、明日は雨です。を消して"))
        assertEquals(VoiceResult.UNKNOWN, say(draft, "ジャービス、明日は雨です。を消して"))
        assertEquals(VoiceResult.DELETED, say(draft, "ジャービス、明日はを消して"))
        assertEquals("今日は晴れです。雨です。", draft.text)
        assertEquals(VoiceResult.AMBIGUOUS, say(draft, "ジャービス、ですを消して"))
        assertEquals(VoiceResult.NOT_FOUND, say(draft, "ジャービス、雪を消して"))
        assertEquals(VoiceResult.PAUSED, say(draft, "ジャービス、一時停止"))
        assertEquals("今日は晴れです。雨です。", draft.text)
    }

    @Test fun deleteLastSentenceHandlesTechDotsAndEnglishSentencesAndSingleSentence() {
        val draft = DraftSession()
        say(draft, "Node.jsを使います。Viteも使います。")
        assertEquals(VoiceResult.DELETED_SENTENCE, say(draft, "ジャービス、最後の一文を消して"))
        assertEquals("Node.jsを使います。", draft.text)
        assertEquals(VoiceResult.DELETED_SENTENCE, say(draft, "ジャービス、最後の一文を消して"))
        assertEquals("", draft.text)
        assertEquals(VoiceResult.UNDONE, say(draft, "ジャービス、元に戻して"))
        assertEquals("Node.jsを使います。", draft.text)

        val en = DraftSession()
        say(en, "Hello world. Next sentence.")
        assertEquals(VoiceResult.DELETED_SENTENCE, say(en, "ジャービス、最後の一文を消して"))
        assertEquals("Hello world.", en.text)

        val spaced = DraftSession()
        say(spaced, "Use Vite now")
        assertEquals(VoiceResult.DELETED, say(spaced, "ジャービス、Viteを消して"))
        assertEquals("Use now", spaced.text)
    }
}

