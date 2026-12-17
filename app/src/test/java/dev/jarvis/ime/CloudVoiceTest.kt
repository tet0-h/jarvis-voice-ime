package dev.jarvis.ime

import org.junit.Assert.*
import org.junit.Test

class CloudVoiceTest {
    private val now = 1_800_000_000_000L
    private val host = "voice-trial-123.asia-northeast1.run.app"
    private val token = "a".repeat(64)
    private val bundle = "JARVIS-CLOUD-VOICE-1\nhttps://$host/v1/voice\n$token\n${now + 300_000}\n"

    @Test fun paidTrialIsDistinctAndBindsConsentToTheImportedSettings() {
        val config = requireNotNull(GatewayConfig.cloudVoice(bundle, now))
        assertEquals(GatewayRoute.CLOUD_VOICE, config.route)
        assertEquals("cloud-voice", config.mode)
        assertTrue(config.live)
        assertTrue(config.platformTls)
        assertNull(config.certificate)
        assertFalse(config.toString().contains(token))
        assertTrue(config.matches(GatewayConfig.cloudVoice(bundle, now + 1)))
        assertFalse(config.matches(null))
        assertFalse(config.matches(GatewayConfig.cloudVoice(bundle.replace(token, "b".repeat(64)), now)))
        assertFalse(config.matches(GatewayConfig.cloudVoice(bundle.replace(host, "other.run.app"), now)))
        val fixed = bundle.replace("CLOUD-VOICE", "HOST-TEST").replace("/v1/voice", "/v1/transcribe")
        assertFalse(config.matches(GatewayConfig.hostTest(fixed, now)))
        assertNull(GatewayConfig.cloudVoice(fixed, now))
        assertNull(GatewayConfig.hostTest(bundle, now))
        assertNull(GatewayConfig.cloudVoice(bundle, now - 1))
        assertNull(GatewayConfig.cloudVoice(bundle, now + 300_000))
        for (bad in listOf(bundle.replace("https:", "http:"), bundle.replace(host, "127.0.0.1"),
            bundle.replace(host, "$host.invalid"), bundle.replace(host, "$host:443"),
            bundle.replace(host, "user@$host"), bundle.replace(token, ""), bundle + "certificate",
            bundle.replace("/v1/voice", "/v1/transcribe"), bundle.replace("/v1/voice", "/v1/voice?x"))) {
            assertNull(GatewayConfig.cloudVoice(bad, now))
        }
    }

    @Test fun fourClipsKeepSpeechLocalUntilExplicitConfirmation() {
        val session = GuidedSession(0, 4)
        val draft = DraftSession()
        val written = mutableListOf<String>()
        fun speech(text: String): VoiceResult {
            assertTrue(session.reserve(1000))
            return draft.finishSpeech(requireNotNull(draft.start(forVoice = true)), text, 1000)
        }
        assertEquals(VoiceResult.APPENDED, speech("明日は晴れ"))
        assertEquals(VoiceResult.REPLACED, speech("ジャービス、晴れを雨に変更"))
        assertEquals("明日は雨", draft.text)
        assertTrue(written.isEmpty())
        assertEquals(VoiceResult.WAITING, speech("ジャービス"))
        assertEquals(VoiceResult.CONFIRM, speech("確定"))
        assertFalse(session.reserve(1001))
        assertTrue(written.isEmpty())
        assertTrue(draft.confirm { written.add(it) })
        assertFalse(draft.confirm { written.add(it) })
        assertEquals(listOf("明日は雨"), written)
    }
}
