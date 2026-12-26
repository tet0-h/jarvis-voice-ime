package dev.jarvis.ime

import org.junit.Assert.*
import org.junit.Test

class UserDictionaryTest {
    private val sampleEntries = listOf(
        DictionaryEntry("バイト", "Vite"),
        DictionaryEntry("バイト", "byte"),
        DictionaryEntry("タイプスクリプト", "TypeScript"),
        DictionaryEntry("ビュー", "Vue"),
    )

    @Test fun entryValidationAndCodecEnforceLimitsAndSanitization() {
        assertNull(DictionaryEntry.parse("", "Vite"))
        assertNull(DictionaryEntry.parse("バイト", ""))
        assertNull(DictionaryEntry.parse("Vite", "Vite"))
        assertNull(DictionaryEntry.parse("バイ\tト", "Vite"))
        assertNull(DictionaryEntry.parse("バイト", "Vi\nte"))
        assertNull(DictionaryEntry.parse("あ".repeat(41), "Vite"))
        assertNull(DictionaryEntry.parse("バイト", "a".repeat(61)))
        assertEquals(DictionaryEntry("バイト", "Vite"), DictionaryEntry.parse(" バイト ", " Vite "))

        val encoded = UserDictionaryCodec.encode(sampleEntries + sampleEntries.first())
        val decoded = UserDictionaryCodec.decode("$encoded\ninvalid-line\n\tmissing\n同じ\t同じ")
        assertEquals(sampleEntries, decoded)

        val tooMany = (1..80).map { DictionaryEntry("語$it", "Word$it") }
        assertEquals(DictionaryEntry.MAX_ENTRIES, UserDictionaryCodec.decode(UserDictionaryCodec.encode(tooMany)).size)
    }

    @Test fun matcherPrefersLatestOccurrenceLongestMatchAndRespectsDismissal() {
        val draft = "タイプスクリプトとバイトの話"
        val first = requireNotNull(UserDictionaryMatcher.findLatest(draft, revision = 1, entries = sampleEntries))
        assertEquals("バイト", first.reading)
        assertEquals(listOf("Vite", "byte"), first.options)
        assertEquals("バイト", draft.substring(first.start, first.end))

        // Dismissing バイト reveals the earlier タイプスクリプト match.
        val afterDismiss = requireNotNull(
            UserDictionaryMatcher.findLatest(
                draft = draft,
                revision = 1,
                entries = sampleEntries,
                dismissedEndByReading = mapOf(first.reading to first.end),
            ),
        )
        assertEquals("タイプスクリプト", afterDismiss.reading)
        assertEquals(listOf("TypeScript"), afterDismiss.options)

        // Speaking a new バイト later in the same draft surfaces candidates again.
        val extended = "$draft。次のバイトも試す"
        val resurfaced = requireNotNull(
            UserDictionaryMatcher.findLatest(
                draft = extended,
                revision = 2,
                entries = sampleEntries,
                dismissedEndByReading = mapOf(first.reading to first.end),
            ),
        )
        assertEquals("バイト", resurfaced.reading)
        assertTrue(resurfaced.start > first.end)

        // Longer reading wins at the same end position.
        val longerEntries = listOf(
            DictionaryEntry("バイト", "Vite"),
            DictionaryEntry("アルバイト", "part-time"),
        )
        val longest = requireNotNull(UserDictionaryMatcher.findLatest("これはアルバイト", 1, longerEntries))
        assertEquals("アルバイト", longest.reading)
        assertEquals(listOf("part-time"), longest.options)
    }

    @Test fun candidateVoiceCommandsParseNaturalFormsAndRejectUnprefixedOrQuestions() {
        assertEquals(VoiceCommand.SelectCandidate(1), VoiceCommandParser.parse("ジャービス、候補1。"))
        assertEquals(VoiceCommand.SelectCandidate(2), VoiceCommandParser.parse("JARVIS 候補２番にして"))
        assertEquals(VoiceCommand.SelectCandidate(3), VoiceCommandParser.parse("ジャービス候補三"))
        assertEquals(VoiceCommand.SelectCandidate(1), VoiceCommandParser.parse("ジャービス、候補の1を選んで"))
        assertEquals(VoiceCommand.DismissCandidates, VoiceCommandParser.parse("ジャービス、そのまま。"))
        assertEquals(VoiceCommand.DismissCandidates, VoiceCommandParser.parse("JARVIS候補を閉じて"))

        assertEquals(VoiceCommand.Text("候補1を選んで"), VoiceCommandParser.parse("候補1を選んで"))
        assertEquals(VoiceCommand.Text("そのまま"), VoiceCommandParser.parse("そのまま"))
        assertEquals(VoiceCommand.Unknown, VoiceCommandParser.parse("ジャービス、候補1？"))
        assertEquals(VoiceCommand.Unknown, VoiceCommandParser.parse("ジャービス、候補0"))
    }

    @Test fun voiceAndButtonCandidateSelectionAreRevisionSafeUndoableAndBounded() {
        val draft = DraftSession()
        val t1 = requireNotNull(draft.start(forVoice = true))
        assertEquals(VoiceResult.APPENDED, draft.finishSpeech(t1, "タイプスクリプトとバイトを使います。", 100))

        val group1 = requireNotNull(UserDictionaryMatcher.findLatest(draft.text, draft.revision, sampleEntries))
        assertEquals("バイト", group1.reading)

        // Out-of-range number is a safe no-op.
        val tBad = requireNotNull(draft.start(forVoice = true))
        assertEquals(VoiceResult.INVALID_CANDIDATE, draft.finishSpeech(tBad, "ジャービス、候補5", 200, group1))
        assertEquals("タイプスクリプトとバイトを使います。", draft.text)

        // Selecting 候補1 replaces バイト -> Vite and is undoable.
        val tApply = requireNotNull(draft.start(forVoice = true))
        assertEquals(VoiceResult.CANDIDATE_APPLIED, draft.finishSpeech(tApply, "ジャービス、候補1", 300, group1))
        assertEquals("タイプスクリプトとViteを使います。", draft.text)

        // Stale candidate group from old revision is rejected.
        assertEquals(VoiceResult.STALE, draft.applyCandidate(group1, 2))
        assertEquals("タイプスクリプトとViteを使います。", draft.text)

        // Next undismissed candidate (タイプスクリプト -> TypeScript) is now selectable via button/direct call.
        val group2 = requireNotNull(UserDictionaryMatcher.findLatest(draft.text, draft.revision, sampleEntries))
        assertEquals("タイプスクリプト", group2.reading)
        assertEquals(VoiceResult.CANDIDATE_APPLIED, draft.applyCandidate(group2, 1))
        assertEquals("TypeScriptとViteを使います。", draft.text)

        // Undo restores step by step.
        val tUndo = requireNotNull(draft.start(forVoice = true))
        assertEquals(VoiceResult.UNDONE, draft.finishSpeech(tUndo, "ジャービス、元に戻して", 400))
        assertEquals("タイプスクリプトとViteを使います。", draft.text)

        // Dismissing candidates leaves text intact.
        val group3 = requireNotNull(UserDictionaryMatcher.findLatest(draft.text, draft.revision, sampleEntries))
        val tDismiss = requireNotNull(draft.start(forVoice = true))
        assertEquals(VoiceResult.CANDIDATES_DISMISSED, draft.finishSpeech(tDismiss, "ジャービス、そのまま", 500, group3))
        assertEquals("タイプスクリプトとViteを使います。", draft.text)

        // Respects 4000-char limit.
        val full = DraftSession()
        assertTrue(full.finish(full.start()!!, "あ".repeat(3997) + "バイト"))
        val fullGroup = requireNotNull(UserDictionaryMatcher.findLatest(full.text, full.revision, sampleEntries))
        assertEquals(VoiceResult.TOO_LONG, full.applyCandidate(fullGroup, 1))
        assertEquals(4000, full.text.length)
    }

    @Test fun vocabularyHeaderEncodesUniqueReplacementsWithinTermAndByteLimits() {
        assertNull(UserDictionaryCodec.encodeVocabularyHeader(emptyList()))
        assertNull(UserDictionaryCodec.encodeVocabularyHeader(listOf(DictionaryEntry("じゃーびす", "ジャービス"))))

        val entries = listOf(
            DictionaryEntry("バイト", "Vite"),
            DictionaryEntry("びーと", "Vite"),
            DictionaryEntry("じゃーびす", "ジャービス"),
            DictionaryEntry("いんよう", "Quote\"Back\\Slash"),
            DictionaryEntry("タイプスクリプト", "TypeScript"),
        )
        assertEquals(listOf("Vite", "Quote\"Back\\Slash", "TypeScript"), UserDictionaryCodec.vocabularyTerms(entries))

        val header = requireNotNull(UserDictionaryCodec.encodeVocabularyHeader(entries))
        assertTrue(header.matches(Regex("^[A-Za-z0-9_-]+$")))
        assertTrue(header.length <= UserDictionaryCodec.MAX_VOCABULARY_HEADER_BYTES)
        val decoded = String(java.util.Base64.getUrlDecoder().decode(header), Charsets.UTF_8)
        assertEquals("""["Vite","Quote\"Back\\Slash","TypeScript"]""", decoded)

        // Caps at 49 terms (leaving slot 0 for fixed ジャービス) and <= 4096 bytes even with long UTF-8 terms.
        val many = (1..64).map { DictionaryEntry("よみ$it", "用語$it" + "漢".repeat(30)) }
        assertEquals(UserDictionaryCodec.MAX_VOCABULARY_TERMS, UserDictionaryCodec.vocabularyTerms(many).size)
        val boundedHeader = requireNotNull(UserDictionaryCodec.encodeVocabularyHeader(many))
        assertTrue(boundedHeader.length <= UserDictionaryCodec.MAX_VOCABULARY_HEADER_BYTES)
        val boundedDecoded = String(java.util.Base64.getUrlDecoder().decode(boundedHeader), Charsets.UTF_8)
        assertTrue(boundedDecoded.startsWith("[") && boundedDecoded.endsWith("]"))
        assertTrue(boundedDecoded.contains("用語1"))
    }
}
