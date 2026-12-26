package dev.jarvis.ime

import java.io.File
import java.net.URI
import java.security.MessageDigest
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate

internal const val PERSONAL_LABEL = "個人用 Gemini 3.5 Transcribe"

internal enum class GatewayRoute { USB, WIFI_MOCK, HOST_TEST, CLOUD_VOICE, PERSONAL }

// A snapshot binds the two consent taps, recording, upload and result to the same gateway.
internal class GatewayConfig private constructor(
    val route: GatewayRoute,
    val live: Boolean,
    val endpoint: String,
    val token: String,
    private val expiresAt: Long?,
    val certificate: X509Certificate?
) {
    val platformTls get() = route == GatewayRoute.HOST_TEST || route == GatewayRoute.CLOUD_VOICE || route == GatewayRoute.PERSONAL
    val wifi get() = route == GatewayRoute.WIFI_MOCK
    val destination get() = when (route) {
        GatewayRoute.PERSONAL -> PERSONAL_LABEL
        GatewayRoute.CLOUD_VOICE -> "クラウド Gemini"
        GatewayRoute.HOST_TEST -> "ホスト試験"
        GatewayRoute.WIFI_MOCK -> "Wi-Fiモック"
        GatewayRoute.USB -> if (live) "Gemini" else "Mac"
    }
    val mode get() = when {
        route == GatewayRoute.PERSONAL -> "personal-voice-vertex-v1"
        route == GatewayRoute.CLOUD_VOICE -> "cloud-voice"
        route == GatewayRoute.HOST_TEST -> "host-test"
        live -> "gemini"
        else -> "mock"
    }
    val editEndpoint: String? get() =
        if (route == GatewayRoute.PERSONAL && endpoint.endsWith("/v1/personal/voice")) {
            endpoint.removeSuffix("/voice") + "/edit"
        } else null
    val editMode: String? get() = if (route == GatewayRoute.PERSONAL) "personal-edit-vertex-v1" else null

    fun personalConsent(): String {
        require(route == GatewayRoute.PERSONAL)
        return "発話を登録済みの中継経由で Google Cloud の Gemini 3.5 Transcribe に自動送信します。" +
            "音声の処理は日本国内に限定されません。Google Cloud の利用料がかかります。\n" +
            "1セッション最大2分・8発話、各8秒まで。日本時間で1日60発話まで（端末ごと・全端末合計とも）。" +
            "送信先と料金に同意する場合だけもう一度押してください。"
    }

    fun valid(now: Long = System.currentTimeMillis()): Boolean =
        (expiresAt == null || (expiresAt > now && expiresAt <= now + (if (route == GatewayRoute.CLOUD_VOICE) 300_000L else 600_000L))) &&
            (if (certificate != null) now >= certificate.notBefore.time && now <= certificate.notAfter.time
            else platformTls && (expiresAt != null || route == GatewayRoute.PERSONAL))

    fun matches(other: GatewayConfig?): Boolean =
        other != null && route == other.route && live == other.live && endpoint == other.endpoint &&
            token == other.token && expiresAt == other.expiresAt && certificate == other.certificate

    fun quickStartFingerprint(): String? {
        if (route != GatewayRoute.PERSONAL) return null
        val payload = listOf("jarvis-quick-start-v1", route.name, mode, endpoint, token).joinToString("\n")
        return MessageDigest.getInstance("SHA-256")
            .digest(payload.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    companion object {
        private val hostName = Regex("""(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z]{2,63}""")

        fun personalOrigin(url: String): Boolean {
            if (!url.startsWith("https://") || !url.endsWith(".run.app") || url.length > 261) return false
            val host = url.removePrefix("https://")
            return host == host.lowercase() && hostName.matches(host)
        }

        // Internal Keystore plaintext only. Never accepted by either file importer.
        fun personal(record: String): GatewayConfig? {
            val fields = record.split('\n')
            if (fields.size != 3 || fields[0] != "JARVIS-PERSONAL-1" ||
                !personalOrigin(fields[1]) || !fields[2].matches(Regex("[0-9a-f]{64}"))) return null
            return GatewayConfig(GatewayRoute.PERSONAL, true, fields[1] + "/v1/personal/voice", fields[2], null, null)
        }

        // No CA, certificate override, mode selector or provider credentials in this format.
        fun hostTest(bundle: String, now: Long = System.currentTimeMillis()) =
            parseHosted(bundle, now, GatewayRoute.HOST_TEST)

        fun cloudVoice(bundle: String, now: Long = System.currentTimeMillis()) =
            parseHosted(bundle, now, GatewayRoute.CLOUD_VOICE)

        private fun parseHosted(bundle: String, now: Long, route: GatewayRoute): GatewayConfig? = try {
            val voice = route == GatewayRoute.CLOUD_VOICE
            require(bundle.length <= 1024)
            val fields = bundle.removeSuffix("\n").split('\n')
            val format = if (voice) "JARVIS-CLOUD-VOICE-1" else "JARVIS-HOST-TEST-1"
            require(fields.size == 4 && fields[0] == format)
            val (_, endpoint, token, deadline) = fields
            val uri = URI(endpoint)
            val host = requireNotNull(uri.host)
            require(host == "127.0.0.1" || (host.length <= 253 && hostName.matches(host)))
            require(uri.port == -1 || uri.port in 1..65535)
            val port = if (uri.port == -1) "" else ":${uri.port}"
            if (voice) {
                require(host.endsWith(".run.app") && host == host.lowercase() && uri.port == -1)
                require(endpoint == "https://$host/v1/voice")
            } else require(endpoint == "https://$host$port/v1/transcribe")
            require(token.matches(Regex("[a-f0-9]{64}")) && deadline.matches(Regex("[0-9]{13}")))
            GatewayConfig(route, voice, endpoint, token, deadline.toLong(), null)
                .takeIf { it.valid(now) }
        } catch (_: Exception) {
            null
        }

        private val wifiEndpoint = Regex("""https://([0-9.]{7,15}):([1-9][0-9]{0,4})/v1/transcribe""")

        fun allowedEndpoint(value: String): Boolean {
            val (host, port) = wifiEndpoint.matchEntire(value)?.destructured ?: return false
            val parts = host.split('.').map { it.toIntOrNull() ?: return false }
            if (parts.size != 4 || parts.any { it !in 0..255 } ||
                parts.joinToString(".") != host || port.toInt() > 65535) return false
            val (a, b) = parts
            return host == "127.0.0.1" || a == 10 || (a == 192 && b == 168) ||
                (a == 172 && b in 16..31)
        }

        fun read(directory: File, wifi: Boolean): GatewayConfig? = try {
            fun file(name: String): String {
                val f = File(directory, name)
                require(f.length() in 1L..8192L)
                return f.readText().trimEnd('\r', '\n')
            }
            val config = if (wifi) {
                val (url, token, deadline, pem) = file("jarvis-wifi-mock").split('\n', limit = 4)
                require(allowedEndpoint(url))
                GatewayConfig(GatewayRoute.WIFI_MOCK, false, url, token, deadline.toLong(), certificate(pem))
            } else {
                val mode = file("jarvis-mode")
                require(mode == "mock" || mode == "gemini")
                GatewayConfig(GatewayRoute.USB, mode == "gemini", "https://127.0.0.1:8787/v1/transcribe",
                    file("jarvis-usb-token"), null, certificate(file("jarvis-usb-cert.pem")))
            }
            config.takeIf { it.token.matches(Regex("[a-f0-9]{64}")) && it.valid() }
        } catch (_: Exception) {
            null // Absent, incomplete, malformed or expired provisioning.
        }

        private fun certificate(pem: String): X509Certificate {
            val cert = CertificateFactory.getInstance("X.509")
                .generateCertificate(pem.byteInputStream()) as X509Certificate
            require(cert.basicConstraints == -1)
            return cert
        }
    }
}

// A registration is not consent. The display and the second tap refer to the
// same route, endpoint, credential and deadline. Never persist this prompt.
internal class SessionConsent {
    companion object { const val WINDOW_MS = 20_000L }
    private var shown: GatewayConfig? = null
    private var until = 0L

    fun pending(now: Long) = shown?.takeIf { now < until }
    fun expired(now: Long) = shown != null && now >= until
    fun clear() { shown = null; until = 0L }

    fun confirm(config: GatewayConfig, now: Long): Boolean {
        if (config.matches(pending(now))) {
            clear()
            return true
        }
        shown = config
        until = now + WINDOW_MS
        return false
    }
}
