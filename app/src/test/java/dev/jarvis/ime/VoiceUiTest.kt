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

    @Test fun draftButtonsAllowOneTapActionsWhileListeningButNotWhileUploading() {
        val waitingOrRecording = DraftButtonState.from(
            active = true, diagnosticOpen = false, transcribing = false, hasDraft = true, hasUndo = true
        )
        assertEquals(DraftButtonState(canUndo = true, canDiscard = true, canCommit = true), waitingOrRecording)

        val uploading = DraftButtonState.from(
            active = true, diagnosticOpen = false, transcribing = true, hasDraft = true, hasUndo = true
        )
        assertEquals(DraftButtonState(canUndo = false, canDiscard = false, canCommit = false), uploading)

        val blocked = DraftButtonState.from(
            active = false, diagnosticOpen = false, transcribing = false, hasDraft = true, hasUndo = true
        )
        assertEquals(DraftButtonState(canUndo = false, canDiscard = false, canCommit = false), blocked)

        val diagnostic = DraftButtonState.from(
            active = true, diagnosticOpen = true, transcribing = false, hasDraft = true, hasUndo = true
        )
        assertEquals(DraftButtonState(canUndo = false, canDiscard = false, canCommit = false), diagnostic)

        val emptyDraft = DraftButtonState.from(
            active = true, diagnosticOpen = false, transcribing = false, hasDraft = false, hasUndo = false
        )
        assertEquals(DraftButtonState(canUndo = false, canDiscard = false, canCommit = false), emptyDraft)
    }

    @Test fun draftSessionCanUndoAndCommitImmediatelyAfterStoppingCapture() {
        val draft = DraftSession()
        val first = requireNotNull(draft.start(forVoice = true))
        assertEquals(VoiceResult.APPENDED, draft.finishSpeech(first, "明日の予定", 0))
        assertEquals(true, draft.canUndo)

        // Simulate active listening session when user taps 1-tap commit after cancelling capture.
        requireNotNull(draft.start(forVoice = true))
        draft.cancelCapture()
        val committed = mutableListOf<String>()
        assertEquals(true, draft.confirm { committed.add(it) })
        assertEquals(listOf("明日の予定"), committed)
        assertEquals(false, draft.canUndo)
    }
}

