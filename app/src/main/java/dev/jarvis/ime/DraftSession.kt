package dev.jarvis.ime

internal enum class VoiceResult {
    STALE, APPENDED, NO_TEXT, WAITING, UNKNOWN, CONFIRM, UNDONE, NO_UNDO,
    REPLACED, DELETED, DELETED_SENTENCE, NEWLINE, PAUSED,
    DISCARD_REQUEST, DISCARD_CONFIRM, DISCARD_CANCEL,
    CANDIDATE_APPLIED, CANDIDATES_DISMISSED, INVALID_CANDIDATE,
    AI_EDIT_REQUEST, APPLY_PENDING_EDIT, EDIT_APPLIED,
    NOT_FOUND, AMBIGUOUS, UNCHANGED, TOO_LONG
}

internal class DraftSession {
    companion object { const val COMMAND_WAIT_MILLIS = 10_000L }
    private var commandDeadline: Long? = null
    private val undo = ArrayDeque<String>()
    var text = ""
        private set
    var partial = ""
        private set
    var activeToken: Long? = null
        private set
    var revision = 0L
        private set
    var pendingAiInstruction: String? = null
        private set
    val canUndo: Boolean get() = undo.isNotEmpty()
    private var nextToken = 0L

    fun start(forVoice: Boolean = false): Long? {
        if (activeToken != null || (!forVoice && text.length >= 4000)) return null
        return (++nextToken).also { activeToken = it }
    }
    fun preview(token: Long, value: String) {
        if (activeToken == token) partial = value.take(4000 - text.length)
    }
    fun finish(token: Long, value: String): Boolean {
        if (activeToken != token) return false
        cancelCapture()
        clearCommandWait()
        pendingAiInstruction = null
        return append(value)
    }

    fun finishSpeech(
        token: Long,
        value: String,
        now: Long,
        activeCandidates: CandidateGroup? = null,
    ): VoiceResult {
        if (activeToken != token) return VoiceResult.STALE
        cancelCapture()
        val waiting = commandDeadline?.let { now < it } ?: false
        clearCommandWait()
        pendingAiInstruction = null
        return when (val command = VoiceCommandParser.parse(value, waiting)) {
            VoiceCommand.Await -> {
                if (waiting) VoiceResult.UNKNOWN
                else {
                    commandDeadline = now + COMMAND_WAIT_MILLIS
                    VoiceResult.WAITING
                }
            }
            VoiceCommand.Confirm -> VoiceResult.CONFIRM
            VoiceCommand.Undo -> if (undoLast()) VoiceResult.UNDONE else VoiceResult.NO_UNDO
            VoiceCommand.Pause -> VoiceResult.PAUSED
            VoiceCommand.Newline -> appendNewline()
            VoiceCommand.DeleteLastSentence -> deleteLastSentence()
            VoiceCommand.DiscardRequest -> VoiceResult.DISCARD_REQUEST
            VoiceCommand.DiscardConfirm -> VoiceResult.DISCARD_CONFIRM
            VoiceCommand.DiscardCancel -> VoiceResult.DISCARD_CANCEL
            VoiceCommand.DismissCandidates ->
                if (activeCandidates != null && activeCandidates.revision == revision) {
                    VoiceResult.CANDIDATES_DISMISSED
                } else VoiceResult.INVALID_CANDIDATE
            VoiceCommand.ApplyPendingEdit -> VoiceResult.APPLY_PENDING_EDIT
            is VoiceCommand.SelectCandidate ->
                if (activeCandidates == null) VoiceResult.INVALID_CANDIDATE
                else applyCandidate(activeCandidates, command.number)
            is VoiceCommand.AiEdit -> {
                if (text.isBlank()) VoiceResult.NOT_FOUND
                else {
                    pendingAiInstruction = command.instruction
                    VoiceResult.AI_EDIT_REQUEST
                }
            }
            VoiceCommand.Unknown -> VoiceResult.UNKNOWN
            is VoiceCommand.Text -> if (append(command.value)) VoiceResult.APPENDED else VoiceResult.NO_TEXT
            is VoiceCommand.Replace -> replaceUnique(command.from, command.to)
            is VoiceCommand.Delete -> deleteUnique(command.target)
        }
    }

    fun applyCandidate(group: CandidateGroup, number: Int): VoiceResult {
        if (activeToken != null || group.revision != revision) return VoiceResult.STALE
        val replacement = group.options.getOrNull(number - 1) ?: return VoiceResult.INVALID_CANDIDATE
        if (group.start < 0 || group.end > text.length || group.start >= group.end) return VoiceResult.STALE
        if (text.substring(group.start, group.end) != group.reading) return VoiceResult.STALE
        if (text.length - (group.end - group.start) + replacement.length > 4000) return VoiceResult.TOO_LONG
        change(text.replaceRange(group.start, group.end, replacement))
        return VoiceResult.CANDIDATE_APPLIED
    }

    fun applyPendingEdit(pending: PendingEdit): VoiceResult {
        if (activeToken != null || pending.revision != revision) return VoiceResult.STALE
        if (pending.proposal.status != EditStatus.PROPOSAL) return VoiceResult.STALE
        val updated = EditProposalCodec.applyPatches(text, pending.proposal.patches) ?: return VoiceResult.STALE
        if (updated.length > EditProposalCodec.MAX_DRAFT_LENGTH) return VoiceResult.TOO_LONG
        change(updated)
        return VoiceResult.EDIT_APPLIED
    }

    fun clearCommandWait() { commandDeadline = null }
    fun expireCommandWait(now: Long): Boolean {
        val deadline = commandDeadline ?: return false
        if (now < deadline) return false
        clearCommandWait()
        return true
    }

    private fun append(value: String): Boolean {
        val trimmed = value.trim()
        if (trimmed.isEmpty()) return false
        val sep = if (needsWordSpace(text, trimmed)) " " else ""
        val budget = 4000 - text.length - sep.length
        if (budget <= 0) return false
        val added = trimmed.take(budget).trimEnd { it.isHighSurrogate() }
        if (added.isEmpty()) return false
        change(text + sep + added)
        return true
    }

    private fun appendNewline(): VoiceResult {
        if (text.isEmpty()) return VoiceResult.NO_TEXT
        if (text.length >= 4000) return VoiceResult.TOO_LONG
        change(text + "\n")
        return VoiceResult.NEWLINE
    }

    private fun change(value: String) {
        if (undo.size == 32) undo.removeFirst()
        undo.addLast(text)
        text = value
        revision++
    }

    private fun replaceUnique(from: String, to: String): VoiceResult {
        val index = text.indexOf(from)
        if (index < 0) return VoiceResult.NOT_FOUND
        if (text.indexOf(from, index + 1) >= 0) return VoiceResult.AMBIGUOUS
        if (from == to) return VoiceResult.UNCHANGED
        if (text.length - from.length + to.length > 4000) return VoiceResult.TOO_LONG
        change(text.replaceRange(index, index + from.length, to))
        return VoiceResult.REPLACED
    }

    private fun deleteUnique(target: String): VoiceResult {
        val index = text.indexOf(target)
        if (index < 0) return VoiceResult.NOT_FOUND
        if (text.indexOf(target, index + 1) >= 0) return VoiceResult.AMBIGUOUS
        val before = text.substring(0, index)
        val after = text.substring(index + target.length)
        val joined = when {
            before.endsWith(' ') && after.startsWith(' ') -> before + after.drop(1)
            before.isEmpty() && after.startsWith(' ') -> after.drop(1)
            after.isEmpty() && before.endsWith(' ') -> before.dropLast(1)
            else -> before + after
        }
        change(joined)
        return VoiceResult.DELETED
    }

    private fun deleteLastSentence(): VoiceResult {
        if (text.isEmpty()) return VoiceResult.NOT_FOUND
        var end = text.length
        while (end > 0 && text[end - 1].isWhitespace()) end--
        if (end == 0) {
            change("")
            return VoiceResult.DELETED_SENTENCE
        }
        var bodyEnd = end
        while (bodyEnd > 0 && isSentenceEndAt(text, bodyEnd - 1)) bodyEnd--
        var boundary = -1
        for (i in bodyEnd - 1 downTo 0) {
            if (text[i] == '\n' || isSentenceEndAt(text, i)) {
                boundary = i
                break
            }
        }
        val remaining = when {
            boundary < 0 -> ""
            text[boundary] == '\n' -> text.substring(0, boundary)
            else -> text.substring(0, boundary + 1)
        }
        change(remaining)
        return VoiceResult.DELETED_SENTENCE
    }

    private fun isAsciiAlnum(c: Char): Boolean =
        c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9'

    private fun needsWordSpace(previous: String, next: String): Boolean {
        if (previous.isEmpty() || next.isEmpty()) return false
        val first = next.first()
        if (!isAsciiAlnum(first)) return false
        val last = previous.last()
        return isAsciiAlnum(last) || last in setOf('.', ',', '!', '?')
    }

    private fun isSentenceEndAt(value: String, index: Int): Boolean {
        val c = value[index]
        if (c in setOf('。', '！', '!', '？', '?')) return true
        if (c != '.') return false
        val prev = value.getOrNull(index - 1)
        val next = value.getOrNull(index + 1)
        if (prev != null && next != null && isAsciiAlnum(prev) && isAsciiAlnum(next)) return false
        return next == null || next.isWhitespace()
    }

    fun cancelCapture() {
        activeToken = null
        partial = ""
    }
    fun undoLast(): Boolean {
        if (activeToken != null || undo.isEmpty()) return false
        text = undo.removeLast()
        revision++
        return true
    }
    fun confirm(write: (String) -> Boolean): Boolean {
        if (activeToken != null || text.isEmpty()) return false
        if (!write(text)) return false
        reset()
        return true
    }
    fun reset() {
        cancelCapture()
        clearCommandWait()
        pendingAiInstruction = null
        text = ""
        undo.clear()
        revision++
    }
}


