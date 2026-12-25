package dev.jarvis.ime

/** Presentation only. It cannot start the microphone or change session policy. */
internal enum class VoiceUiStatus(val label: String, val microphone: String) {
    OFF("音声入力は停止中", "マイクOFF"),
    BLOCKED("音声入力できない欄", "マイクOFF"),
    PREPARING("マイク準備中", "まだ話せません"),
    READY("話せます", "マイクON"),
    RECORDING("録音中", "マイクON"),
    TRANSCRIBING("文字起こし中", "マイクOFF"),
    ;

    companion object {
        fun from(
            active: Boolean,
            recorderOpen: Boolean,
            waitingForSpeech: Boolean,
            startingSession: Boolean,
            transcribing: Boolean,
        ): VoiceUiStatus = when {
            !active -> BLOCKED
            recorderOpen -> if (waitingForSpeech) READY else RECORDING
            transcribing -> TRANSCRIBING
            startingSession -> PREPARING
            else -> OFF
        }
    }
}

/** Point the visual preview to the appended tail or first changed character. */
internal fun draftPreviewAnchor(before: String, after: String): Int {
    if (after.isEmpty()) return 0
    val common = before.commonPrefixWith(after).length
    val offset = if (common == before.length) after.lastIndex else minOf(common, after.lastIndex)
    return if (offset > 0 && after[offset].isLowSurrogate() && after[offset - 1].isHighSurrogate()) {
        offset - 1
    } else offset
}

/** Allow one-tap draft actions while idle, waiting, or recording, but not during an active upload. */
internal data class DraftButtonState(
    val canUndo: Boolean,
    val canDiscard: Boolean,
    val canCommit: Boolean,
) {
    companion object {
        fun from(
            active: Boolean,
            diagnosticOpen: Boolean,
            transcribing: Boolean,
            hasDraft: Boolean,
            hasUndo: Boolean,
        ): DraftButtonState {
            val operable = active && !diagnosticOpen && !transcribing
            return DraftButtonState(
                canUndo = operable && hasUndo,
                canDiscard = operable && hasDraft,
                canCommit = operable && hasDraft,
            )
        }
    }
}

