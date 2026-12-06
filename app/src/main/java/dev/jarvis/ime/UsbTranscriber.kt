package dev.jarvis.ime

import android.content.Context
import java.io.IOException
import java.net.URL
import java.net.Proxy
import java.security.KeyStore
import java.security.cert.CertificateFactory
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory

internal sealed interface UsbConfig {
    data class Ready(val live: Boolean) : UsbConfig
    data object Missing : UsbConfig
}

internal class UsbUpload {
    private val cancelled = java.util.concurrent.atomic.AtomicBoolean()
    private val connection = java.util.concurrent.atomic.AtomicReference<HttpsURLConnection?>()

    fun check() {
        if (cancelled.get() || Thread.currentThread().isInterrupted) throw IOException("Cancelled")
    }

    fun attach(value: HttpsURLConnection) {
        connection.set(value)
        check()
    }

    fun detach() { connection.set(null) }

    fun cancel() {
        cancelled.set(true)
        connection.getAndSet(null)?.let { active ->
            // Do not wait for a blocked TLS/socket operation on the IME thread.
            Thread({ runCatching { active.disconnect() } }, "jarvis-usb-cancel").start()
        }
    }
}

internal class UsbTranscriber(private val context: Context) {
    fun config(): UsbConfig = try {
        val mode = context.openFileInput("jarvis-mode").bufferedReader().use { it.readLine() }
        if (mode in listOf("mock", "gemini") &&
            listOf("jarvis-usb-cert.pem", "jarvis-usb-token").all { context.getFileStreamPath(it).isFile }) {
            UsbConfig.Ready(mode == "gemini")
        } else UsbConfig.Missing
    } catch (_: IOException) { UsbConfig.Missing }

    fun transcribe(wav: ByteArray, live: Boolean, upload: UsbUpload): String {
        upload.check()
        val cert = context.openFileInput("jarvis-usb-cert.pem").use {
            CertificateFactory.getInstance("X.509").generateCertificate(it)
        }
        val token = context.openFileInput("jarvis-usb-token").bufferedReader().use { it.readLine() }
        require(token != null && token.matches(Regex("[a-f0-9]{64}")))
        val store = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            setCertificateEntry("jarvis-local-gateway", cert)
        }
        val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(store) }
        val tls = SSLContext.getInstance("TLS").apply { init(null, trust.trustManagers, null) }
        val c = URL("https://127.0.0.1:8787/v1/transcribe").openConnection(Proxy.NO_PROXY) as HttpsURLConnection
        try {
            upload.attach(c)
            c.sslSocketFactory = tls.socketFactory // Only trust the cert provisioned over ADB.
            c.connectTimeout = 3000
            c.readTimeout = 15000
            c.instanceFollowRedirects = false
            c.requestMethod = "POST"
            c.doOutput = true
            c.setRequestProperty("Authorization", "Bearer $token")
            c.setRequestProperty("Content-Type", "audio/wav")
            c.setRequestProperty("X-Jarvis-Mode", if (live) "gemini" else "mock")
            c.setFixedLengthStreamingMode(wav.size)
            upload.check()
            c.outputStream.use {
                upload.check()
                it.write(wav)
            }
            if (c.responseCode != 200) throw IOException("Gateway HTTP ${c.responseCode}")
            return c.inputStream.reader(Charsets.UTF_8).use { reader ->
                val text = StringBuilder()
                val chunk = CharArray(1024)
                while (true) {
                    val n = reader.read(chunk)
                    if (n < 0) break
                    if (text.length + n > 4000) throw IOException("Response too large")
                    text.append(chunk, 0, n)
                }
                text.toString().trim()
            }
        } finally {
            upload.detach()
            c.disconnect()
        }
    }
}

