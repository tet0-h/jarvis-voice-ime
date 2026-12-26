package dev.jarvis.ime

import org.junit.Assert.*
import org.junit.Test

class EditPatchTest {
    @Test fun codecEncodesRequestAndValidatesStructuredProposalClarifyAndNoChange() {
        val draft = "タイプスクリプトとバイトを使います。"
        val req = EditProposalCodec.encodeRequest(draft, "技術用語を英語表記にして", listOf("TypeScript", "Vite"))
        assertTrue(req.contains("\"draft\":\"タイプスクリプトとバイトを使います。\""))
        assertTrue(req.contains("\"instruction\":\"技術用語を英語表記にして\""))
        assertTrue(req.contains("\"vocabulary\":[\"TypeScript\",\"Vite\"]"))

        val proposalJson = """
            {
              "status": "proposal",
              "message": "技術用語を英語表記に変換しました",
              "patches": [
                {"start": 9, "end": 12, "original": "バイト", "replacement": "Vite"},
                {"start": 0, "end": 8, "original": "タイプスクリプト", "replacement": "TypeScript"}
              ]
            }
        """.trimIndent()
        val proposal = requireNotNull(EditProposalCodec.parseAndValidate(proposalJson, draft))
        assertEquals(EditStatus.PROPOSAL, proposal.status)
        assertEquals(2, proposal.patches.size)
        // Sorted ascending by start.
        assertEquals(0, proposal.patches[0].start)
        assertEquals(9, proposal.patches[1].start)

        val pending = requireNotNull(EditProposalCodec.buildPending(draft, revision = 3, proposal = proposal))
        assertEquals("TypeScriptとViteを使います。", pending.previewText)

        val clarify = requireNotNull(
            EditProposalCodec.parseAndValidate(
                """{"status":"clarify","message":"どちらの文を短くしますか？","patches":[]}""",
                draft,
            ),
        )
        assertEquals(EditStatus.CLARIFY, clarify.status)
        assertTrue(clarify.patches.isEmpty())
        assertNull(EditProposalCodec.buildPending(draft, 3, clarify))

        val noChange = requireNotNull(
            EditProposalCodec.parseAndValidate(
                """{"status":"no_change","message":"変更は不要です","patches":[]}""",
                draft,
            ),
        )
        assertEquals(EditStatus.NO_CHANGE, noChange.status)
    }

    @Test fun codecRejectsMalformedOverlappingOutOfBoundsOriginalMismatchAndSurrogateSplit() {
        val draft = "😀テスト文字列"
        // Surrogate pair: index 0 is high surrogate, index 1 is low surrogate.
        assertNull(
            EditProposalCodec.parseAndValidate(
                """{"status":"proposal","message":"bad","patches":[{"start":0,"end":1,"original":"\uD83D","replacement":"A"}]}""",
                draft,
            ),
        )
        assertNull(
            EditProposalCodec.parseAndValidate(
                """{"status":"proposal","message":"bad","patches":[{"start":1,"end":3,"original":"\uDE00テ","replacement":"A"}]}""",
                draft,
            ),
        )
        // Replacing the full emoji (0..2) is valid.
        val validEmoji = requireNotNull(
            EditProposalCodec.parseAndValidate(
                """{"status":"proposal","message":"絵文字を変更","patches":[{"start":0,"end":2,"original":"😀","replacement":"🎉"}]}""",
                draft,
            ),
        )
        assertEquals("🎉テスト文字列", EditProposalCodec.applyPatches(draft, validEmoji.patches))

        // Overlapping patches rejected.
        assertNull(
            EditProposalCodec.parseAndValidate(
                """{"status":"proposal","message":"overlap","patches":[
                    {"start":2,"end":5,"original":"テスト","replacement":"A"},
                    {"start":4,"end":6,"original":"ト文","replacement":"B"}
                ]}""",
                draft,
            ),
        )
        // Original mismatch rejected.
        assertNull(
            EditProposalCodec.parseAndValidate(
                """{"status":"proposal","message":"mismatch","patches":[{"start":2,"end":5,"original":"ちがう","replacement":"A"}]}""",
                draft,
            ),
        )
        // Out of bounds rejected.
        assertNull(
            EditProposalCodec.parseAndValidate(
                """{"status":"proposal","message":"oob","patches":[{"start":2,"end":99,"original":"テスト","replacement":"A"}]}""",
                draft,
            ),
        )
        // Patches present on clarify rejected.
        assertNull(
            EditProposalCodec.parseAndValidate(
                """{"status":"clarify","message":"確認","patches":[{"start":2,"end":5,"original":"テスト","replacement":"A"}]}""",
                draft,
            ),
        )
        // Unknown key rejected.
        assertNull(
            EditProposalCodec.parseAndValidate(
                """{"status":"no_change","message":"ok","patches":[],"exec":"rm"}""",
                draft,
            ),
        )
        // Control char in replacement rejected.
        assertNull(
            EditProposalCodec.parseAndValidate(
                """{"status":"proposal","message":"ctrl","patches":[{"start":2,"end":5,"original":"テスト","replacement":"A\u0007B"}]}""",
                draft,
            ),
        )
        // Over 4000-char result rejected.
        val longDraft = "あ".repeat(3999) + "い"
        assertNull(
            EditProposalCodec.parseAndValidate(
                """{"status":"proposal","message":"long","patches":[{"start":3999,"end":4000,"original":"い","replacement":"いい"}]}""",
                longDraft,
            ),
        )
    }

    @Test fun draftSessionAppliesPendingEditAtomicallyRejectsStaleRevisionAndSupportsUndo() {
        val draft = DraftSession()
        val t1 = requireNotNull(draft.start(forVoice = true))
        assertEquals(VoiceResult.APPENDED, draft.finishSpeech(t1, "タイプスクリプトを使います。", 100))

        val proposal = requireNotNull(
            EditProposalCodec.parseAndValidate(
                """{"status":"proposal","message":"英語表記に変更","patches":[{"start":0,"end":8,"original":"タイプスクリプト","replacement":"TypeScript"}]}""",
                draft.text,
            ),
        )
        val pending = requireNotNull(EditProposalCodec.buildPending(draft.text, draft.revision, proposal))

        // While recording is active, applying pending edit is rejected.
        val tRec = requireNotNull(draft.start(forVoice = true))
        assertEquals(VoiceResult.STALE, draft.applyPendingEdit(pending))
        draft.cancelCapture()

        assertEquals(VoiceResult.EDIT_APPLIED, draft.applyPendingEdit(pending))
        assertEquals("TypeScriptを使います。", draft.text)

        // Re-applying stale pending edit from older revision is rejected.
        assertEquals(VoiceResult.STALE, draft.applyPendingEdit(pending))

        // Undo restores the original draft cleanly.
        assertTrue(draft.undoLast())
        assertEquals("タイプスクリプトを使います。", draft.text)
    }

    @Test fun voiceCommandsParseAiEditAndApplyWhileRejectingProseAndQuestions() {
        assertEquals(VoiceCommand.AiEdit("技術用語を英語表記にして"), VoiceCommandParser.parse("ジャービス、技術用語を英語表記にして。"))
        assertEquals(VoiceCommand.AiEdit("もう少し簡潔にして"), VoiceCommandParser.parse("JARVIS, もう少し簡潔にして"))
        assertEquals(VoiceCommand.AiEdit("箇条書きにまとめて"), VoiceCommandParser.parse("ジャービス、編集して：箇条書きにまとめて。"))
        assertEquals(VoiceCommand.AiEdit("柔らかくして"), VoiceCommandParser.parse("ジャービス、AI修正:柔らかくして"))
        assertEquals(VoiceCommand.ApplyPendingEdit, VoiceCommandParser.parse("ジャービス、適用して。"))
        assertEquals(VoiceCommand.ApplyPendingEdit, VoiceCommandParser.parse("JARVIS適用"))

        // Unprefixed imperatives remain plain text.
        assertEquals(VoiceCommand.Text("もう少し簡潔にして"), VoiceCommandParser.parse("もう少し簡潔にして"))
        assertEquals(VoiceCommand.Text("適用して"), VoiceCommandParser.parse("適用して"))
        // Questions and malformed freeform edits are rejected.
        assertEquals(VoiceCommand.Unknown, VoiceCommandParser.parse("ジャービス、簡潔にして？"))
        assertEquals(VoiceCommand.Unknown, VoiceCommandParser.parse("ジャービス、編集して：どうですか？"))
        assertEquals(VoiceCommand.Unknown, VoiceCommandParser.parse("ジャービス、編集して："))

        // Empty draft rejects AI edit request safely.
        val empty = DraftSession()
        val t0 = requireNotNull(empty.start(forVoice = true))
        assertEquals(VoiceResult.NOT_FOUND, empty.finishSpeech(t0, "ジャービス、簡潔にして", 100))
        assertNull(empty.pendingAiInstruction)

        val nonEmpty = DraftSession()
        assertTrue(nonEmpty.finish(nonEmpty.start()!!, "バイトを使います。"))
        val t1 = requireNotNull(nonEmpty.start(forVoice = true))
        assertEquals(VoiceResult.AI_EDIT_REQUEST, nonEmpty.finishSpeech(t1, "ジャービス、技術用語を英語表記にして", 200))
        assertEquals("技術用語を英語表記にして", nonEmpty.pendingAiInstruction)
    }

    @Test fun personalGatewayConfigDerivesEditEndpointAndModeOnlyForPersonalRoute() {
        val personal = requireNotNull(
            GatewayConfig.personal("JARVIS-PERSONAL-1\nhttps://voice-test.run.app\n" + "a".repeat(64)),
        )
        assertEquals("https://voice-test.run.app/v1/personal/edit", personal.editEndpoint)
        assertEquals("personal-edit-vertex-v1", personal.editMode)

        val now = 1_800_000_000_000L
        val host = requireNotNull(
            GatewayConfig.hostTest(
                "JARVIS-HOST-TEST-1\nhttps://voice-test.run.app/v1/transcribe\n${"b".repeat(64)}\n${now + 60_000}",
                now,
            ),
        )
        assertNull(host.editEndpoint)
        assertNull(host.editMode)
    }
}
