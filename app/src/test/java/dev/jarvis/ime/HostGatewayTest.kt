package dev.jarvis.ime

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.TrustManagerFactory
import org.junit.Assert.*
import org.junit.Test

class HostGatewayTest {
    @Test fun settingsBindTheExactOriginAndNeverEnableLiveMode() {
        val now = 1_800_000_000_000L
        val url = "https://speech.example.org/v1/transcribe"
        val token = "a".repeat(64)
        val raw = "JARVIS-HOST-TEST-1\n$url\n$token\n${now + 600_000}\n"
        val config = requireNotNull(GatewayConfig.hostTest(raw, now))
        assertEquals(GatewayRoute.HOST_TEST, config.route)
        assertEquals("host-test", config.mode)
        assertFalse(config.live)
        assertNull(config.certificate)
        assertFalse(config.toString().contains(token))
        assertNull(GatewayConfig.hostTest(raw, now + 600_000))
        assertNull(GatewayConfig.hostTest(raw, now - 1))
        assertFalse(config.matches(GatewayConfig.hostTest(raw.replace("speech.", "other."), now)))
        assertFalse(config.matches(GatewayConfig.hostTest(raw.replace(token, "b".repeat(64)), now)))
        for (bad in listOf(raw.replace("TEST", "LIVE"), raw.replace(token, ""),
            raw.replace(token, "z".repeat(64)), raw + "untrusted CA", raw.replace("https:", "http:"),
            raw.replace("speech.", "user@speech."), raw.replace(url, "$url?secret"),
            raw.replace(url, "$url#fragment"), raw.replace(".org/", ".org:65536/"),
            raw.replace("v1/transcribe", "v2/transcribe"))) {
            assertNull(GatewayConfig.hostTest(bad, now))
        }
    }

    @Test(timeout = 30000) fun cliBundleToPlatformHttpsAndRevocation() {
        val root = listOf(File("."), File("..")).first { File(it, "gateway/host-test.mjs").isFile }
        val parent = Files.createTempDirectory("jarvis-host-jvm").toFile()
        val dir = File(parent, "test")
        fun launch(action: String, vararg args: String) =
            ProcessBuilder("node", "gateway/host-test.mjs", action, dir.path, *args)
                .directory(root).start()
        fun runCli(action: String, vararg args: String) {
            val process = launch(action, *args)
            try {
                assertTrue(process.waitFor(6, TimeUnit.SECONDS))
                assertEquals(0, process.exitValue())
            } finally {
                if (process.isAlive) process.destroyForcibly()
            }
        }
        val original = HttpsURLConnection.getDefaultSSLSocketFactory()
        var server: Process? = null
        try {
            runCli("init")
            runCli("issue", "aura")
            val config = requireNotNull(GatewayConfig.hostTest(File(dir, "aura.jarvis-host").readText()))
            assertFalse(config.live)
            val listener = launch("serve")
            server = listener
            assertTrue(listener.inputStream.bufferedReader().readLine().contains("ready"))
            val wav = PcmCapture(16000, 1).apply { add(shortArrayOf(500, -500), 2) }.wav()
            val client = HttpsTranscriber(config)
            assertThrows(SSLHandshakeException::class.java) { client.transcribe(wav, GatewayUpload()) }
            // Only this JVM test trusts the fixture leaf. Hostname checking stays enabled.
            val cert = File(dir, "tls.pem").inputStream().use {
                CertificateFactory.getInstance("X.509").generateCertificate(it)
            }
            val trustStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
                load(null, null)
                setCertificateEntry("fixture", cert)
            }
            val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            trust.init(trustStore)
            val context = SSLContext.getInstance("TLS")
            context.init(null, trust.trustManagers, null)
            HttpsURLConnection.setDefaultSSLSocketFactory(context.socketFactory)
            val draft = DraftSession()
            val id = draft.start(forVoice = true)!!
            val text = client.transcribe(wav, GatewayUpload())
            assertTrue(text == "ホスト中継のテスト応答です。")
            assertTrue(draft.finish(id, text))
            assertFalse(draft.finish(id, text))
            val cancelled = GatewayUpload().apply { cancel() }
            assertThrows(IOException::class.java) { client.transcribe(wav, cancelled) }
            runCli("revoke", "aura")
            val error = assertThrows(IOException::class.java) { client.transcribe(wav, GatewayUpload()) }
            assertEquals("Gateway HTTP 401", error.message)
        } finally {
            HttpsURLConnection.setDefaultSSLSocketFactory(original)
            server?.let {
                it.destroy()
                if (!it.waitFor(2, TimeUnit.SECONDS)) it.destroyForcibly()
            }
            parent.deleteRecursively()
        }
    }
}
