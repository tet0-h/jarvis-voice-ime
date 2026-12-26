package dev.jarvis.ime

import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.net.Proxy
import java.net.URL
import java.security.KeyStore
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory

internal class GatewayUpload(private val withinDeadline: () -> Boolean = { true }) {
    private val cancelled = java.util.concurrent.atomic.AtomicBoolean()
    private val connection = java.util.concurrent.atomic.AtomicReference<HttpsURLConnection?>()

    fun check() {
        if (cancelled.get() || Thread.currentThread().isInterrupted || !withinDeadline()) {
            throw IOException("Cancelled or expired")
        }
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
            Thread({ runCatching { active.disconnect() } }, "jarvis-upload-cancel").start()
        }
    }
}

internal class HttpsTranscriber(private val config: GatewayConfig) {
    fun transcribe(wav: ByteArray, upload: GatewayUpload, vocabularyHeader: String? = null): String {
        require(wav.size in 46..(44 + 48000 * 8 * 2))
        upload.check()
        val c = URL(config.endpoint).openConnection(Proxy.NO_PROXY) as HttpsURLConnection
        try {
            upload.attach(c)
            if (!config.platformTls) {
                val store = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
                    load(null, null)
                    setCertificateEntry("jarvis-local-gateway", requireNotNull(config.certificate))
                }
                val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(store) }
                val tls = SSLContext.getInstance("TLS").apply { init(null, trust.trustManagers, null) }
                c.sslSocketFactory = tls.socketFactory
            } // Hosted tests always use the platform TLS and hostname verifier.
            c.connectTimeout = 3000
            c.readTimeout = 15000
            c.instanceFollowRedirects = false
            c.useCaches = false
            c.requestMethod = "POST"
            c.doOutput = true
            c.setRequestProperty("Authorization", "Bearer ${config.token}")
            c.setRequestProperty("Content-Type", "audio/wav")
            c.setRequestProperty("X-Jarvis-Mode", config.mode)
            if (config.route == GatewayRoute.PERSONAL && !vocabularyHeader.isNullOrEmpty()) {
                c.setRequestProperty("X-Jarvis-Vocabulary", vocabularyHeader)
            }
            if (!config.platformTls) c.setRequestProperty("Connection", "close")
            c.setFixedLengthStreamingMode(wav.size)
            upload.check()
            check(config.valid())
            c.outputStream.use {
                upload.check()
                check(config.valid())
                it.write(wav)
            }
            upload.check()
            val status = c.responseCode
            if (status != 200) throw IOException("Gateway HTTP $status")
            val text = readTranscript(c.inputStream, upload)
            check(config.valid())
            return text
        } finally {
            upload.detach()
            c.disconnect()
        }
    }
}

internal fun readTranscript(input: InputStream, upload: GatewayUpload): String =
    InputStreamReader(input, Charsets.UTF_8.newDecoder()).use { reader ->
        val text = StringBuilder()
        val chunk = CharArray(1024)
        while (true) {
            upload.check()
            val n = reader.read(chunk)
            if (n < 0) break
            if (text.length + n > 4000) throw IOException("Response too large")
            text.append(chunk, 0, n)
        }
        upload.check()
        text.toString().trim()
    }
