package dev.jarvis.ime

internal sealed interface VoiceCommand {
    data object Await : VoiceCommand
    data object Confirm : VoiceCommand
    data object Undo : VoiceCommand
    data object Pause : VoiceCommand
    data object Newline : VoiceCommand
    data object DeleteLastSentence : VoiceCommand
    data object DiscardRequest : VoiceCommand
    data object DiscardConfirm : VoiceCommand
    data object DiscardCancel : VoiceCommand
    data object DismissCandidates : VoiceCommand
    data object ApplyPendingEdit : VoiceCommand
    data object Unknown : VoiceCommand
    data class SelectCandidate(val number: Int) : VoiceCommand
    data class Replace(val from: String, val to: String) : VoiceCommand
    data class Delete(val target: String) : VoiceCommand
    data class AiEdit(val instruction: String) : VoiceCommand
    data class Text(val value: String) : VoiceCommand
}

internal object VoiceCommandParser {
    private val prefix = Regex("^(ジャービス|JARVIS)", RegexOption.IGNORE_CASE)
    private val separators = setOf('、', ',', '，', '。', '.', '．', ':', '：', '！', '!', '?', '？')
    private val terminators = setOf('。', '.', '．', '！', '!')
    private val escape = Regex("^文字として入力[\\s　]*[:：]")
    private val candidate = Regex("^候補(?:の)?[\\s　]*([0-9０-９一二三四五六七八九])(?:番)?(?:にして|を選んで|を選択|で)?$")
    private val replace = Regex("^(.{1,80})を(.{1,80})に(?:変更(?:して)?|置き換えて)$")
    private val delete = Regex("^(.{1,80})を(?:消して|削除(?:して)?)$")
    private val aiEditFreeform = Regex("^(?:AI(?:で)?|スマート)?(?:編集|修正|整形|書き換え)(?:して)?[\\s　]*[:：][\\s　]*(.{1,160})$")
    private val aiEditPresets = setOf(
        "技術用語を英語表記にして", "技術用語を英語にして", "英語表記にして", "カタカナを英語にして",
        "もう少し簡潔にして", "簡潔にして", "短くして",
        "丁寧にして", "敬語にして", "ビジネス調にして",
        "誤字を直して", "誤字脱字を直して", "句読点を整えて", "文章を整えて",
    )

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
            "一時停止", "一時停止して", "マイク停止", "録音停止" -> return VoiceCommand.Pause
            "改行", "改行して" -> return VoiceCommand.Newline
            "最後の一文を消して", "最後の一文を削除", "最後の一文を削除して",
            "最後の文を消して", "最後の文を削除", "最後の文を削除して" -> return VoiceCommand.DeleteLastSentence
            "キャンセル", "破棄", "全部消して", "下書きを破棄", "下書きを消して" -> return VoiceCommand.DiscardRequest
            "破棄して", "キャンセルして" -> return VoiceCommand.DiscardConfirm
            "取り消し", "取り消して", "やめて" -> return VoiceCommand.DiscardCancel
            "そのまま", "候補を閉じて", "候補を閉じる", "候補を消して" -> return VoiceCommand.DismissCandidates
            "適用", "適用して", "編集を適用", "編集を適用して", "変更を適用", "変更を適用して" ->
                return VoiceCommand.ApplyPendingEdit
        }
        candidate.matchEntire(text)?.let { match ->
            val number = parseCandidateDigit(match.groupValues[1][0])
            return if (number != null) VoiceCommand.SelectCandidate(number) else VoiceCommand.Unknown
        }
        if (!allowEditing) return VoiceCommand.Unknown
        if (text in aiEditPresets) return VoiceCommand.AiEdit(text)
        aiEditFreeform.matchEntire(text)?.let { match ->
            val instruction = match.groupValues[1].trim()
            if (instruction.isEmpty() || instruction.endsWith('?') || instruction.endsWith('？')) {
                return VoiceCommand.Unknown
            }
            return VoiceCommand.AiEdit(instruction)
        }
        replace.matchEntire(text)?.let { match ->
            // Several particles or sentence boundaries make the intended edit ambiguous.
            val (from, to) = match.destructured
            val parts = listOf(from.trim(), to.trim())
            if (parts.any { !validEditOperand(it) }) return VoiceCommand.Unknown
            return VoiceCommand.Replace(parts[0], parts[1])
        }
        delete.matchEntire(text)?.let { match ->
            val target = match.groupValues[1].trim()
            if (!validEditOperand(target)) return VoiceCommand.Unknown
            return VoiceCommand.Delete(target)
        }
        return VoiceCommand.Unknown
    }

    private fun parseCandidateDigit(ch: Char): Int? = when (ch) {
        in '1'..'9' -> ch - '0'
        in '１'..'９' -> ch - '０'
        '一' -> 1
        '二' -> 2
        '三' -> 3
        '四' -> 4
        '五' -> 5
        '六' -> 6
        '七' -> 7
        '八' -> 8
        '九' -> 9
        else -> null
    }

    private fun validEditOperand(value: String): Boolean =
        value.isNotEmpty() && 'を' !in value && value.none { c -> c in "。！？!?、,，" }
}

internal data class VoiceCursor(val start: Int, val end: Int, val revision: Long) {
    fun canConfirm(recorded: VoiceCursor?) = start >= 0 && start == end && this == recorded
}

