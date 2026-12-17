package dev.jarvis.ime

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.SocketTimeoutException
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class GatewayTest {
    @Test fun onlyCanonicalLocalHttpsEndpointsAreAccepted() {
        fun url(host: String) = "https://$host:10443/v1/transcribe"
        for (host in listOf("127.0.0.1", "192.168.0.4", "10.0.0.1", "172.31.5.6"))
            assertTrue(GatewayConfig.allowedEndpoint(url(host)))
        for (host in listOf("0.0.0.0", "172.32.0.1", "10.0.0.256", "10.0.01.2",
            "10.0.0.1@example.com", "example.com", "8.8.8.8", "127.1"))
            assertFalse(GatewayConfig.allowedEndpoint(url(host)))
        val local = url("192.168.1.2")
        for (bad in listOf(local.replace("https", "http"), local.replace("10443", "65536"),
            local.replace("10443", "0"), "$local?query", "$local#fragment", "$local/", "$local\n"))
            assertFalse(GatewayConfig.allowedEndpoint(bad))
    }

    @Test fun cancelledLateOversizedAndInvalidResponsesNeverReachTheDraft() {
        val upload = GatewayUpload()
        val full = "あ".repeat(4000)
        assertEquals(4000, readTranscript(full.byteInputStream(), upload).length)
        assertThrows(IOException::class.java) { readTranscript((full + "あ").byteInputStream(), upload) }
        assertThrows(IOException::class.java) { readTranscript(byteArrayOf(-1).inputStream(), upload) }
        var attempts = 0
        val stalled = object : InputStream() {
            override fun read(): Int {
                attempts++
                throw SocketTimeoutException()
            }
        }
        assertThrows(SocketTimeoutException::class.java) { readTranscript(stalled, upload) }
        assertEquals(1, attempts)
        val expired = GatewayUpload { false }
        assertThrows(IOException::class.java) { readTranscript(full.byteInputStream(), expired) }
        val draft = DraftSession()
        val token = draft.start(forVoice = true)!!
        val delayed = object : InputStream() {
            override fun read(): Int {
                draft.reset()
                draft.start(forVoice = true)
                upload.cancel()
                return -1
            }
        }
        assertThrows(IOException::class.java) { readTranscript(delayed, upload) }
        assertFalse(draft.finish(token, "古い応答"))
        assertTrue(draft.text.isEmpty())
    }

    // Exercise the same transport and provisioning format as the IME, without ADB or a provider.
    @Test(timeout = 30000) fun pinnedWifiRoundTripAndRouteIsolation() {
        val root = listOf(File("."), File("..")).first { File(it, "gateway/wifi-mock.mjs").isFile }
        val dir = Files.createTempDirectory("jarvis-android-test").toFile()
        val file = File(dir, "jarvis-wifi-mock")
        val script = """
            import {startMock} from './gateway/wifi-mock.mjs';
            import {writeFileSync} from 'node:fs';
            const close = await startMock('127.0.0.1', data =>
              writeFileSync(process.argv[1], data, {mode:0o600}));
            console.log('ready');
            process.stdin.resume();
            process.stdin.once('end', close);
        """.trimIndent()
        val process = ProcessBuilder("node", "--input-type=module", "-e", script, file.path)
            .directory(root).start()
        try {
            assertEquals("ready", process.inputStream.bufferedReader().readLine())
            fun wifi() = GatewayConfig.read(dir, wifi = true)
            fun usb() = GatewayConfig.read(dir, wifi = false)
            val config = requireNotNull(wifi())
            assertTrue(config.wifi && !config.live && config.matches(wifi()))
            assertNull(usb())
            val wav = PcmCapture(16000, 1).apply { add(shortArrayOf(500, -500), 2) }.wav()
            val client = HttpsTranscriber(config)
            val cancelled = GatewayUpload().apply { cancel() }
            assertThrows(IOException::class.java) { client.transcribe(wav, cancelled) }
            val draft = DraftSession()
            val clip = draft.start(forVoice = true)!!
            val result = client.transcribe(wav, GatewayUpload())
            assertTrue(result == "これは中継サーバーのテスト応答です。")
            assertTrue(draft.finish(clip, result))
            assertFalse(draft.finish(clip, result))
            val (url, token, _, pem) = file.readText().split('\n', limit = 4)
            File(dir, "jarvis-usb-cert.pem").writeText(pem)
            File(dir, "jarvis-usb-token").writeText(token)
            val mode = File(dir, "jarvis-mode")
            mode.writeText("gemini")
            val live = requireNotNull(usb())
            assertTrue(live.live && !live.wifi && !config.matches(live))
            assertTrue(config.matches(wifi()))
            mode.writeText("mock")
            assertFalse(requireNotNull(usb()).live)
            mode.writeText("live")
            assertNull(usb())
            val future = System.currentTimeMillis() + 300_000
            file.writeText("$url\n${"a".repeat(64)}\n$future\n$pem")
            val wrong = requireNotNull(wifi())
            assertFalse(config.matches(wrong))
            val error = assertThrows(IOException::class.java) {
                HttpsTranscriber(wrong).transcribe(wav, GatewayUpload())
            }
            assertEquals("Gateway HTTP 401", error.message)
            file.writeText("$url\n$token\n0\n$pem")
            assertNull(wifi())
            file.writeText("$url\n\n$future\n$pem")
            assertNull(wifi())
            file.writeText("$url\n$token\n$future\ninvalid")
            assertNull(wifi())
            file.delete()
            assertNull(wifi())
        } finally {
            process.outputStream.close()
            if (!process.waitFor(2, TimeUnit.SECONDS)) process.destroyForcibly()
            dir.deleteRecursively()
        }
    }
}
