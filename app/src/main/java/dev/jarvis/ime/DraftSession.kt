package dev.jarvis.ime

internal enum class VoiceResult {
    STALE, APPENDED, NO_TEXT, WAITING, UNKNOWN, CONFIRM, UNDONE, NO_UNDO,
    REPLACED, NOT_FOUND, AMBIGUOUS, UNCHANGED, TOO_LONG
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
        return append(value)
    }

    fun finishSpeech(token: Long, value: String, now: Long): VoiceResult {
        if (activeToken != token) return VoiceResult.STALE
        cancelCapture()
        val waiting = commandDeadline?.let { now < it } ?: false
        clearCommandWait()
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
            VoiceCommand.Unknown -> VoiceResult.UNKNOWN
            is VoiceCommand.Text -> if (append(command.value)) VoiceResult.APPENDED else VoiceResult.NO_TEXT
            is VoiceCommand.Replace -> replaceUnique(command.from, command.to)
        }
    }

    fun clearCommandWait() { commandDeadline = null }
    fun expireCommandWait(now: Long): Boolean {
        val deadline = commandDeadline ?: return false
        if (now < deadline) return false
        clearCommandWait()
        return true
    }

    private fun append(value: String): Boolean {
        val added = value.trim().take(4000 - text.length).trimEnd { it.isHighSurrogate() }
        if (added.isEmpty()) return false
        change(text + added)
        return true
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
        text = ""
        undo.clear()
        revision++
    }
}

