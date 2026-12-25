package dev.jarvis.ime

import org.junit.Assert.*
import org.junit.Test

class PersonalVoiceTest {
    private val origin = "https://voice-test.run.app"
    private val now = 1_800_000_000_000L
    private val token = "b".repeat(64)
    private val record = "JARVIS-PERSONAL-1\n$origin\n$token"

    @Test fun enrollmentMatchesServerVectorAndExpiresWithoutExposingSecrets() {
        val device = PersonalEnrollment.deviceHash(token)
        assertEquals("8b556f7c96f2afd434416cedfd4b4d26ec98e9101f3180c5ead6a0399ddeb4c9", device)
        val code = PersonalEnrollment.commitment(origin, now+300000, "a".repeat(64), device)
        assertEquals("1800000300000.aa6a4167c6983598779a8ecfeb6f9e7e969f3ac1653d971b47aced8aeb642e2f", code)
        val enrollment = PersonalEnrollment(origin, now)
        assertTrue(enrollment.valid(now))
        assertFalse(enrollment.valid(now-1))
        assertFalse(enrollment.valid(now+300000))
        assertNotEquals(enrollment.publicCode, PersonalEnrollment(origin, now).publicCode)
        assertTrue(enrollment.publicCode.matches(Regex("[0-9]{13}[.][a-f0-9]{64}")))
        assertFalse(enrollment.toString().contains(enrollment.publicCode))
    }

    @Test fun sealedCredentialHasNoTrialDeadlineAndCannotBeImportedAsATrial() {
        val device = requireNotNull(GatewayConfig.personal(record))
        assertTrue(device.valid(now+86400000L))
        assertEquals(GatewayRoute.PERSONAL, device.route)
        assertEquals("personal-voice-vertex-v1", device.mode)
        assertEquals("$origin/v1/personal/voice", device.endpoint)
        assertTrue(device.live && device.platformTls)
        assertFalse(device.toString().contains(token))
        assertNull(GatewayConfig.cloudVoice(record))
        assertNull(GatewayConfig.hostTest(record))
        assertNull(GatewayConfig.personal(record+"\nextra"))
        for (bad in listOf("http://voice-test.run.app", "$origin:443", "$origin/", "$origin?x",
            "https://user@voice-test.run.app", "https://example.org", "https://127.0.0.1")) {
            assertNull(GatewayConfig.personal(record.replace(origin, bad)))
        }
    }

    @Test fun existingRegistrationShowsTheCloudProviderAndCostBeforeSending() {
        val config = requireNotNull(GatewayConfig.personal(record))
        assertEquals("個人用 Gemini 3.5 Transcribe", config.destination)
        val message = config.personalConsent()
        for (expected in listOf("登録済みの中継", "Gemini 3.5 Transcribe", "日本国内に限定されません",
            "Google Cloud の利用料", "8発話", "8秒", "日本時間で1日60発話", "同意")) {
            assertTrue(message.contains(expected))
        }
        assertEquals("personal-voice-vertex-v1", config.mode)
        assertFalse(message.contains("Cloud Speech-to-Text"))
        assertFalse(message.contains(origin))
        assertFalse(message.contains("https://"))
        assertFalse(message.contains(token))
    }

    @Test fun promptIsConsumedOnStartAndInvalidatedByChangeTimeoutStopOrRestart() {
        val config = requireNotNull(GatewayConfig.personal(record))
        val other = requireNotNull(GatewayConfig.personal(record.replace(token,"c".repeat(64))))
        val prompt = SessionConsent()
        assertFalse(prompt.confirm(config,0))
        assertFalse(prompt.confirm(other,1))
        assertFalse(prompt.confirm(config,2))
        assertFalse(prompt.confirm(config,20002))
        assertTrue(prompt.confirm(config,20003))
        assertFalse(prompt.confirm(config,20004))
        prompt.clear()
        assertFalse(prompt.confirm(config,20005))
        assertFalse(SessionConsent().confirm(config,20006))
    }

    @Test fun failedUploadAndLateConfirmationLeaveTheDraftForOneExplicitCommit() {
        val draft = DraftSession()
        val input = mutableListOf<String>()
        val id = requireNotNull(draft.start(forVoice=true))
        assertEquals(VoiceResult.APPENDED, draft.finishSpeech(id,"明日は晴れ",1000))
        val interrupted = requireNotNull(draft.start(forVoice=true))
        val upload = GatewayUpload()
        upload.cancel()
        assertThrows(java.io.IOException::class.java) { upload.check() }
        draft.cancelCapture()
        assertEquals(VoiceResult.STALE, draft.finishSpeech(interrupted,"ジャービス、確定",2000))
        assertEquals("明日は晴れ",draft.text)
        assertTrue(input.isEmpty())
        val valid = requireNotNull(draft.start(forVoice=true))
        assertEquals(VoiceResult.CONFIRM,draft.finishSpeech(valid,"ジャービス、確定",3000))
        assertTrue(draft.confirm { input.add(it) })
        assertFalse(draft.confirm { input.add(it) })
        assertEquals(listOf("明日は晴れ"),input)
    }

    @Test fun quickStartRequiresMatchingPersonalFingerprintAndResetsOnAnyChange() {
        val personal = requireNotNull(GatewayConfig.personal(record))
        val rotatedToken = requireNotNull(GatewayConfig.personal(record.replace(token, "c".repeat(64))))
        val otherOrigin = requireNotNull(GatewayConfig.personal(record.replace(origin, "https://other-voice.run.app")))
        val cloudTrial = requireNotNull(
            GatewayConfig.cloudVoice("JARVIS-CLOUD-VOICE-1\n$origin/v1/voice\n$token\n${now + 60_000}", now)
        )
        val hostTrial = requireNotNull(
            GatewayConfig.hostTest("JARVIS-HOST-TEST-1\nhttps://127.0.0.1:8787/v1/transcribe\n$token\n${now + 60_000}", now)
        )

        val fp = requireNotNull(personal.quickStartFingerprint())
        assertTrue(fp.matches(Regex("[0-9a-f]{64}")))
        assertFalse(fp.contains(token))
        assertFalse(fp.contains(origin))

        assertFalse(PersonalQuickStartPolicy.isApproved(personal, null))
        assertFalse(PersonalQuickStartPolicy.isApproved(personal, ""))
        assertTrue(PersonalQuickStartPolicy.isApproved(personal, fp))
        assertFalse(PersonalQuickStartPolicy.isApproved(rotatedToken, fp))
        assertFalse(PersonalQuickStartPolicy.isApproved(otherOrigin, fp))
        assertFalse(PersonalQuickStartPolicy.isApproved(null, fp))
        assertNull(cloudTrial.quickStartFingerprint())
        assertNull(hostTrial.quickStartFingerprint())
        assertFalse(PersonalQuickStartPolicy.isApproved(cloudTrial, fp))
        assertFalse(PersonalQuickStartPolicy.isApproved(hostTrial, fp))
    }
}

