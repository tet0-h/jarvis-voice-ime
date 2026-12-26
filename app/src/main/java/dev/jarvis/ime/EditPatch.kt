package dev.jarvis.ime

internal enum class EditStatus { PROPOSAL, CLARIFY, NO_CHANGE }

internal data class EditPatch(
    val start: Int,
    val end: Int,
    val original: String,
    val replacement: String,
)

internal data class EditProposal(
    val status: EditStatus,
    val message: String,
    val patches: List<EditPatch>,
)

internal data class PendingEdit(
    val revision: Long,
    val proposal: EditProposal,
    val previewText: String,
)

/**
 * Pure-Kotlin JSON request encoder and strict structured-patch validator.
 * Mirrors gateway/cloud/vertex-edit.mjs so malformed or stale LLM patches are rejected twice.
 */
internal object EditProposalCodec {
    const val MAX_DRAFT_LENGTH = 4000
    const val MAX_INSTRUCTION_LENGTH = 200
    const val MAX_MESSAGE_LENGTH = 200
    const val MAX_PATCHES = 20
    const val MAX_REQUEST_BYTES = 16384

    fun encodeRequest(draft: String, instruction: String, vocabulary: List<String> = emptyList()): String {
        val cleanInstruction = instruction.trim()
        require(draft.isNotBlank() && draft.length <= MAX_DRAFT_LENGTH)
        require(cleanInstruction.isNotEmpty() && cleanInstruction.length <= MAX_INSTRUCTION_LENGTH)
        return buildString {
            append('{')
            append("\"draft\":")
            appendJsonString(this, draft)
            append(",\"instruction\":")
            appendJsonString(this, cleanInstruction)
            if (vocabulary.isNotEmpty()) {
                append(",\"vocabulary\":[")
                vocabulary.take(UserDictionaryCodec.MAX_VOCABULARY_TERMS).forEachIndexed { index, term ->
                    if (index > 0) append(',')
                    appendJsonString(this, term)
                }
                append(']')
            }
            append('}')
        }
    }

    fun parseAndValidate(json: String, draft: String): EditProposal? {
        if (json.length > 65536) return null
        val root = try {
            StrictJsonParser(json).parseObject()
        } catch (_: IllegalArgumentException) {
            return null
        } ?: return null
        if (root.keys.any { it != "status" && it != "message" && it != "patches" }) return null
        val status = when (root["status"] as? String) {
            "proposal" -> EditStatus.PROPOSAL
            "clarify" -> EditStatus.CLARIFY
            "no_change" -> EditStatus.NO_CHANGE
            else -> return null
        }
        val rawMessage = root["message"] as? String ?: return null
        val cleanMessage = rawMessage.trim()
        if (!validSingleLineText(cleanMessage, MAX_MESSAGE_LENGTH)) return null
        @Suppress("UNCHECKED_CAST")
        val rawPatches = root["patches"] as? List<Any?> ?: return null
        if (status != EditStatus.PROPOSAL) {
            if (rawPatches.isNotEmpty()) return null
            return EditProposal(status, cleanMessage, emptyList())
        }
        if (rawPatches.isEmpty() || rawPatches.size > MAX_PATCHES) return null
        val parsed = ArrayList<EditPatch>(rawPatches.size)
        for (item in rawPatches) {
            @Suppress("UNCHECKED_CAST")
            val obj = item as? Map<String, Any?> ?: return null
            if (obj.keys.any { it != "start" && it != "end" && it != "original" && it != "replacement" }) return null
            val start = obj["start"] as? Int ?: return null
            val end = obj["end"] as? Int ?: return null
            val original = obj["original"] as? String ?: return null
            val replacement = obj["replacement"] as? String ?: return null
            parsed.add(EditPatch(start, end, original, replacement))
        }
        val validated = validateAndSortPatches(draft, parsed) ?: return null
        if (applyValidatedPatches(draft, validated) == null) return null
        return EditProposal(status, cleanMessage, validated)
    }

    fun applyPatches(draft: String, patches: List<EditPatch>): String? {
        val validated = validateAndSortPatches(draft, patches) ?: return null
        return applyValidatedPatches(draft, validated)
    }

    fun buildPending(draft: String, revision: Long, proposal: EditProposal): PendingEdit? {
        if (proposal.status != EditStatus.PROPOSAL) return null
        val preview = applyPatches(draft, proposal.patches) ?: return null
        return PendingEdit(revision, proposal, preview)
    }

    private fun validateAndSortPatches(draft: String, patches: List<EditPatch>): List<EditPatch>? {
        if (patches.isEmpty() || patches.size > MAX_PATCHES) return null
        for (patch in patches) {
            if (patch.start < 0 || patch.end <= patch.start || patch.end > draft.length) return null
            if (splitsSurrogatePair(draft, patch.start) || splitsSurrogatePair(draft, patch.end)) return null
            if (draft.substring(patch.start, patch.end) != patch.original) return null
            if (!validMultilineText(patch.replacement, MAX_DRAFT_LENGTH)) return null
            if (patch.original == patch.replacement) return null
        }
        val sorted = patches.sortedBy { it.start }
        for (i in 1 until sorted.size) {
            if (sorted[i - 1].end > sorted[i].start) return null
        }
        return sorted
    }

    private fun applyValidatedPatches(draft: String, sorted: List<EditPatch>): String? {
        val builder = StringBuilder(draft)
        for (i in sorted.lastIndex downTo 0) {
            val p = sorted[i]
            builder.replace(p.start, p.end, p.replacement)
        }
        val result = builder.toString()
        if (result.length > MAX_DRAFT_LENGTH || result == draft || hasUnpairedSurrogate(result)) return null
        return result
    }

    private fun splitsSurrogatePair(text: String, index: Int): Boolean {
        if (index <= 0 || index >= text.length) return false
        return Character.isHighSurrogate(text[index - 1]) && Character.isLowSurrogate(text[index])
    }

    private fun validSingleLineText(value: String, maxLength: Int): Boolean =
        value.isNotEmpty() && value.length <= maxLength &&
            !hasUnpairedSurrogate(value) &&
            value.none { it.code < 0x20 || it.code == 0x7F }

    private fun validMultilineText(value: String, maxLength: Int): Boolean =
        value.length <= maxLength &&
            !hasUnpairedSurrogate(value) &&
            value.none { it != '\n' && (it.code < 0x20 || it.code == 0x7F) }

    private fun hasUnpairedSurrogate(value: String): Boolean {
        var i = 0
        while (i < value.length) {
            val ch = value[i]
            if (Character.isHighSurrogate(ch)) {
                if (i + 1 >= value.length || !Character.isLowSurrogate(value[i + 1])) return true
                i += 2
            } else if (Character.isLowSurrogate(ch)) {
                return true
            } else {
                i++
            }
        }
        return false
    }

    private fun appendJsonString(out: StringBuilder, value: String) {
        out.append('"')
        for (ch in value) {
            when (ch) {
                '"' -> out.append("\\\"")
                '\\' -> out.append("\\\\")
                '\n' -> out.append("\\n")
                '\r' -> out.append("\\r")
                '\t' -> out.append("\\t")
                else -> if (ch.code < 0x20) {
                    out.append(String.format("\\u%04x", ch.code))
                } else {
                    out.append(ch)
                }
            }
        }
        out.append('"')
    }
}

private class StrictJsonParser(private val src: String) {
    private var pos = 0

    fun parseObject(): Map<String, Any?>? {
        skipWs()
        val obj = readObject()
        skipWs()
        if (pos != src.length) fail()
        return obj
    }

    private fun readValue(depth: Int): Any? {
        if (depth > 8) fail()
        skipWs()
        if (pos >= src.length) fail()
        return when (src[pos]) {
            '{' -> readObject(depth + 1)
            '[' -> readArray(depth + 1)
            '"' -> readString()
            '-', in '0'..'9' -> readInt()
            't' -> { expect("true"); true }
            'f' -> { expect("false"); false }
            'n' -> { expect("null"); null }
            else -> fail()
        }
    }

    private fun readObject(depth: Int = 0): Map<String, Any?> {
        if (pos >= src.length || src[pos] != '{') fail()
        pos++
        val map = LinkedHashMap<String, Any?>()
        skipWs()
        if (pos < src.length && src[pos] == '}') {
            pos++
            return map
        }
        while (true) {
            skipWs()
            if (pos >= src.length || src[pos] != '"') fail()
            val key = readString()
            if (key in map) fail()
            skipWs()
            if (pos >= src.length || src[pos] != ':') fail()
            pos++
            map[key] = readValue(depth + 1)
            skipWs()
            if (pos >= src.length) fail()
            when (src[pos]) {
                ',' -> pos++
                '}' -> { pos++; return map }
                else -> fail()
            }
        }
    }

    private fun readArray(depth: Int): List<Any?> {
        if (pos >= src.length || src[pos] != '[') fail()
        pos++
        val list = ArrayList<Any?>()
        skipWs()
        if (pos < src.length && src[pos] == ']') {
            pos++
            return list
        }
        while (true) {
            list.add(readValue(depth + 1))
            skipWs()
            if (pos >= src.length) fail()
            when (src[pos]) {
                ',' -> pos++
                ']' -> { pos++; return list }
                else -> fail()
            }
        }
    }

    private fun readString(): String {
        if (pos >= src.length || src[pos] != '"') fail()
        pos++
        val out = StringBuilder()
        while (pos < src.length) {
            val ch = src[pos++]
            when (ch) {
                '"' -> return out.toString()
                '\\' -> {
                    if (pos >= src.length) fail()
                    when (val esc = src[pos++]) {
                        '"', '\\', '/' -> out.append(esc)
                        'b' -> out.append('\b')
                        'f' -> out.append('\u000C')
                        'n' -> out.append('\n')
                        'r' -> out.append('\r')
                        't' -> out.append('\t')
                        'u' -> {
                            if (pos + 4 > src.length) fail()
                            val code = src.substring(pos, pos + 4).toIntOrNull(16) ?: fail()
                            pos += 4
                            out.append(code.toChar())
                        }
                        else -> fail()
                    }
                }
                else -> {
                    if (ch.code < 0x20) fail()
                    out.append(ch)
                }
            }
        }
        fail()
    }

    private fun readInt(): Int {
        val start = pos
        if (src[pos] == '-') pos++
        val digitsStart = pos
        while (pos < src.length && src[pos] in '0'..'9') pos++
        if (pos == digitsStart) fail()
        if (pos < src.length && (src[pos] == '.' || src[pos] == 'e' || src[pos] == 'E')) fail()
        return src.substring(start, pos).toIntOrNull() ?: fail()
    }

    private fun expect(token: String) {
        if (!src.startsWith(token, pos)) fail()
        pos += token.length
    }

    private fun skipWs() {
        while (pos < src.length && src[pos] in " \t\r\n") pos++
    }

    private fun fail(): Nothing = throw IllegalArgumentException("Invalid JSON")
}
