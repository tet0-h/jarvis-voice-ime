package dev.jarvis.ime

internal sealed interface VoiceCommand {
    data object Await : VoiceCommand
    data object Confirm : VoiceCommand
    data object Undo : VoiceCommand
    data object Unknown : VoiceCommand
    data class Replace(val from: String, val to: String) : VoiceCommand
    data class Text(val value: String) : VoiceCommand
}

internal object VoiceCommandParser {
    private val prefix = Regex("^(ジャービス|JARVIS)", RegexOption.IGNORE_CASE)
    private val separators = setOf('、', ',', '，', '。', '.', '．', ':', '：', '！', '!', '?', '？')
    private val terminators = setOf('。', '.', '．', '！', '!')
    private val escape = Regex("^文字として入力[\\s　]*[:：]")
    private val replace = Regex("^(.{1,80})を(.{1,80})に(?:変更(?:して)?|置き換えて)$")

    fun parse(value: String, awaiting: Boolean = false): VoiceCommand {
        val text = value.trim()
        val match = prefix.find(text)
        if (match == null) return if (awaiting) {
            parseBody(text, allowEditing = true)
        } else VoiceCommand.Text(value)

        val rest = text.substring(match.range.last + 1)
        val separated = rest.firstOrNull()?.let { it.isWhitespace() || it in separators } ?: true
        val body = rest.dropWhile { it.isWhitespace() || it in separators }
        if (body.isEmpty()) return VoiceCommand.Await

        // Without a separator, only exact fixed phrases count; a name in prose is not a wake word.
        val parsed = parseBody(body, allowEditing = separated)
        return if (!separated && parsed == VoiceCommand.Unknown) VoiceCommand.Text(value) else parsed
    }

    private fun parseBody(body: String, allowEditing: Boolean): VoiceCommand {
        val escaped = if (allowEditing) escape.find(body) else null
        if (escaped != null) {
            val literal = body.substring(escaped.range.last + 1).trim()
            return if (literal.isEmpty()) VoiceCommand.Unknown else VoiceCommand.Text(literal)
        }
        // Questions are not commands. Strip only transcript punctuation, not payload text.
        val text = body.trimEnd { it.isWhitespace() || it in terminators }
        when (text) {
            "確定", "確定して" -> return VoiceCommand.Confirm
            "元に戻して", "戻して" -> return VoiceCommand.Undo
        }
        if (!allowEditing) return VoiceCommand.Unknown
        val match = replace.matchEntire(text) ?: return VoiceCommand.Unknown
        // Several particles or sentence boundaries make the intended edit ambiguous.
        val (from, to) = match.destructured
        val parts = listOf(from.trim(), to.trim())
        if (parts.any { it.isEmpty() || 'を' in it || it.any { c -> c in "。！？!?、,，" } }) {
            return VoiceCommand.Unknown
        }
        return VoiceCommand.Replace(parts[0], parts[1])
    }
}

internal data class VoiceCursor(val start: Int, val end: Int, val revision: Long) {
    fun canConfirm(recorded: VoiceCursor?) = start >= 0 && start == end && this == recorded
}
