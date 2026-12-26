package dev.jarvis.ime

/** Presentation only. It cannot start the microphone or change session policy. */
internal enum class VoiceUiStatus(
    val label: String,
    val microphone: String,
    val accentRgb: Int,
    val bannerBgRgb: Int,
) {
    OFF("音声入力は停止中", "マイクOFF", 0xB0C4CE, 0x15232E),
    BLOCKED("音声入力できない欄", "マイクOFF", 0xFF8A80, 0x331B1E),
    PREPARING("マイク準備中", "まだ話せません", 0xFFD54F, 0x2C2616),
    READY("話せます", "マイクON", 0x64FFDA, 0x10322E),
    RECORDING("録音中", "マイクON", 0xFF6E6E, 0x3B1A1F),
    TRANSCRIBING("文字起こし中", "マイクOFF", 0x82B1FF, 0x18273B),
    ;

    val accentColor: Int get() = (0xFF shl 24) or accentRgb
    val bannerBgColor: Int get() = (0xFF shl 24) or bannerBgRgb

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

internal fun sessionProgressLabel(usedClips: Int, maxClips: Int): String? =
    if (maxClips > 0) "発話 ${usedClips.coerceIn(0, maxClips)}/$maxClips" else null

internal fun canFinishSegmentNow(
    active: Boolean,
    diagnosticOpen: Boolean,
    guidedActive: Boolean,
    recorderOpen: Boolean,
    transcribing: Boolean,
    speechDetected: Boolean,
    hasSignal: Boolean,
): Boolean = active && !diagnosticOpen && guidedActive && recorderOpen &&
    !transcribing && speechDetected && hasSignal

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


