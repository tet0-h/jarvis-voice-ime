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
}
