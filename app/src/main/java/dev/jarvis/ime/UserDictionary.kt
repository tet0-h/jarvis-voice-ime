package dev.jarvis.ime

import android.content.Context
import java.util.Base64

internal data class DictionaryEntry(val reading: String, val replacement: String) {
    companion object {
        const val MAX_ENTRIES = 64
        const val MAX_READING_LENGTH = 40
        const val MAX_REPLACEMENT_LENGTH = 60

        fun parse(readingRaw: String, replacementRaw: String): DictionaryEntry? {
            val reading = readingRaw.trim()
            val replacement = replacementRaw.trim()
            if (reading.isEmpty() || replacement.isEmpty()) return null
            if (reading.length > MAX_READING_LENGTH || replacement.length > MAX_REPLACEMENT_LENGTH) return null
            if (reading == replacement) return null
            if (hasControlOrTab(reading) || hasControlOrTab(replacement)) return null
            return DictionaryEntry(reading, replacement)
        }

        private fun hasControlOrTab(value: String): Boolean =
            value.any { it == '\t' || it == '\n' || it == '\r' || it.code < 0x20 || it.code == 0x7F }
    }
}

internal data class CandidateGroup(
    val revision: Long,
    val reading: String,
    val start: Int,
    val end: Int,
    val options: List<String>,
)

internal object UserDictionaryCodec {
    const val MAX_VOCABULARY_TERMS = 49
    const val MAX_VOCABULARY_HEADER_BYTES = 4096
    private const val BASE_TRIGGER_TERM = "ジャービス"

    fun encode(entries: List<DictionaryEntry>): String =
        entries.take(DictionaryEntry.MAX_ENTRIES)
            .joinToString("\n") { "${it.reading}\t${it.replacement}" }

    fun decode(raw: String?): List<DictionaryEntry> {
        if (raw.isNullOrBlank()) return emptyList()
        val result = LinkedHashSet<DictionaryEntry>()
        for (line in raw.split('\n')) {
            if (result.size >= DictionaryEntry.MAX_ENTRIES) break
            val tab = line.indexOf('\t')
            if (tab <= 0 || tab != line.lastIndexOf('\t')) continue
            val entry = DictionaryEntry.parse(line.substring(0, tab), line.substring(tab + 1)) ?: continue
            result.add(entry)
        }
        return result.toList()
    }

    /** Extracts unique replacement terms (excluding the fixed trigger) for customVocabulary hints. */
    fun vocabularyTerms(entries: List<DictionaryEntry>): List<String> {
        val terms = LinkedHashSet<String>()
        for (entry in entries) {
            if (terms.size >= MAX_VOCABULARY_TERMS) break
            val clean = entry.replacement.trim()
            if (clean.isEmpty() || clean == BASE_TRIGGER_TERM || clean.length > DictionaryEntry.MAX_REPLACEMENT_LENGTH) {
                continue
            }
            if (clean.any { it.code < 0x20 || it.code == 0x7F }) continue
            if (hasUnpairedSurrogate(clean)) continue
            terms.add(clean)
        }
        return terms.toList()
    }

    /** Encodes unique dictionary replacement terms as a base64url UTF-8 JSON array <= 4096 bytes. */
    fun encodeVocabularyHeader(entries: List<DictionaryEntry>): String? {
        val terms = vocabularyTerms(entries)
        if (terms.isEmpty()) return null
        val encoder = Base64.getUrlEncoder().withoutPadding()
        var count = terms.size
        while (count > 0) {
            val json = terms.take(count).joinToString(prefix = "[", postfix = "]", separator = ",") { jsonQuote(it) }
            val bytes = json.toByteArray(Charsets.UTF_8)
            if (bytes.size <= MAX_VOCABULARY_HEADER_BYTES) {
                val encoded = encoder.encodeToString(bytes)
                if (encoded.length <= MAX_VOCABULARY_HEADER_BYTES) return encoded
            }
            count--
        }
        return null
    }

    private fun jsonQuote(value: String): String = buildString(value.length + 2) {
        append('"')
        for (ch in value) {
            when (ch) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                else -> append(ch)
            }
        }
        append('"')
    }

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
}

internal object UserDictionaryMatcher {
    const val MAX_OPTIONS = 4

    fun findLatest(
        draft: String,
        revision: Long,
        entries: List<DictionaryEntry>,
        dismissedEndByReading: Map<String, Int> = emptyMap(),
    ): CandidateGroup? {
        if (draft.isEmpty() || entries.isEmpty()) return null
        val grouped = LinkedHashMap<String, LinkedHashSet<String>>()
        for (entry in entries) {
            val set = grouped.getOrPut(entry.reading) { LinkedHashSet() }
            if (set.size < MAX_OPTIONS) set.add(entry.replacement)
        }
        var best: CandidateGroup? = null
        for ((reading, options) in grouped) {
            if (options.isEmpty()) continue
            val dismissedUntil = dismissedEndByReading[reading] ?: 0
            var idx = draft.lastIndexOf(reading)
            while (idx >= 0) {
                val end = idx + reading.length
                if (end > dismissedUntil) {
                    val candidate = CandidateGroup(revision, reading, idx, end, options.toList())
                    val current = best
                    if (current == null ||
                        candidate.end > current.end ||
                        (candidate.end == current.end && candidate.reading.length > current.reading.length)
                    ) {
                        best = candidate
                    }
                    break
                }
                idx = if (idx > 0) draft.lastIndexOf(reading, idx - 1) else -1
            }
        }
        return best
    }
}

/** Device-local explicit user dictionary. Never backed up, synced, or logged. */
internal class UserDictionaryStore(context: Context) {
    private val prefs = context.getSharedPreferences("user-dictionary", Context.MODE_PRIVATE)

    fun entries(): List<DictionaryEntry> =
        UserDictionaryCodec.decode(prefs.getString(KEY_ENTRIES, null))

    fun add(reading: String, replacement: String): AddResult {
        val entry = DictionaryEntry.parse(reading, replacement) ?: return AddResult.INVALID
        val current = entries().toMutableList()
        if (entry in current) return AddResult.DUPLICATE
        if (current.size >= DictionaryEntry.MAX_ENTRIES) return AddResult.FULL
        current.add(entry)
        prefs.edit().putString(KEY_ENTRIES, UserDictionaryCodec.encode(current)).apply()
        return AddResult.ADDED
    }

    fun remove(entry: DictionaryEntry): Boolean {
        val current = entries().toMutableList()
        if (!current.remove(entry)) return false
        prefs.edit().putString(KEY_ENTRIES, UserDictionaryCodec.encode(current)).apply()
        return true
    }

    enum class AddResult { ADDED, DUPLICATE, FULL, INVALID }

    companion object {
        private const val KEY_ENTRIES = "entries-v1"
    }
}
