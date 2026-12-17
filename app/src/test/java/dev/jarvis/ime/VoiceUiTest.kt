package dev.jarvis.ime

import org.junit.Assert.assertEquals
import org.junit.Test

class VoiceUiTest {
    private fun status(
        active: Boolean = true,
        recorder: Boolean = false,
        waiting: Boolean = false,
        session: Boolean = false,
        upload: Boolean = false,
    ) = VoiceUiStatus.from(active, recorder, waiting, session, upload)

    @Test fun microphoneStateFollowsTheActualRecorderNotTheSession() {
        assertEquals(VoiceUiStatus.OFF, status())
        assertEquals(VoiceUiStatus.PREPARING, status(session = true, waiting = true))
        assertEquals(VoiceUiStatus.READY, status(session = true, recorder = true, waiting = true))
        assertEquals(VoiceUiStatus.RECORDING, status(session = true, recorder = true))
        assertEquals(VoiceUiStatus.TRANSCRIBING, status(session = true, upload = true))
        assertEquals("マイクOFF", status(session = true, upload = true).microphone)
        assertEquals(VoiceUiStatus.BLOCKED, status(active = false, recorder = true, waiting = true))
    }

    @Test fun previewFollowsNewTextAndReturnsToAnEarlierReplacement() {
        val before = "赤いお皿を洗いました。".repeat(30)
        val appended = before + "つぎはコップを洗います。"
        assertEquals(appended.lastIndex, draftPreviewAnchor(before, appended))
        val after = appended.replaceFirst("赤い", "青い")
        assertEquals(0, draftPreviewAnchor(appended, after))
        assertEquals(2, draftPreviewAnchor("前置きと続き", "前置いた続き"))
    }

    @Test fun previewKeepsOffsetsValidAfterUndoAndAtAnEmoji() {
        assertEquals(0, draftPreviewAnchor("最後の発話", ""))
        assertEquals(1, draftPreviewAnchor("文章と追記", "文章"))
        assertEquals(2, draftPreviewAnchor("食器", "食器😀"))
        assertEquals(2, draftPreviewAnchor("食器😀", "食器😁"))
    }

    @Test fun stoppingWhileTranscribingKeepsDraftAndIgnoresLateResult() {
        val draft = DraftSession()
        val initial = requireNotNull(draft.start(forVoice = true))
        assertEquals(VoiceResult.APPENDED, draft.finishSpeech(initial, "青いお皿", 0))
        val late = requireNotNull(draft.start(forVoice = true))
        assertEquals(VoiceUiStatus.TRANSCRIBING, status(session = true, upload = true))
        draft.cancelCapture()
        assertEquals(VoiceUiStatus.OFF, status())
        assertEquals(VoiceResult.STALE, draft.finishSpeech(late, "ジャービス、確定", 1))
        assertEquals("青いお皿", draft.text)
    }
}
