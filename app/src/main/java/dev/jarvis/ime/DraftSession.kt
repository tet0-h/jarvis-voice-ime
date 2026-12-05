package dev.jarvis.ime

internal class DraftSession {
    private val undo = ArrayDeque<String>()
    var text = ""
        private set
    var partial = ""
        private set
    var activeToken: Long? = null
        private set
    var revision = 0L
        private set
    private var nextToken = 0L

    fun start(): Long? {
        if (activeToken != null || text.length >= 4000) return null
        return (++nextToken).also { activeToken = it }
    }
    fun preview(token: Long, value: String) {
        if (activeToken == token) partial = value.take(4000 - text.length)
    }
    fun finish(token: Long, value: String): Boolean {
        if (activeToken != token) return false
        activeToken = null
        partial = ""
        val added = value.trim().take(4000 - text.length)
        if (added.isEmpty()) return false
        if (undo.size == 32) undo.removeFirst()
        undo.addLast(text)
        text += added
        revision++
        return true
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
        text = ""
        undo.clear()
        revision++
    }
}

