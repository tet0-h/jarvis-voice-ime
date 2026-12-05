package dev.jarvis.ime

import java.io.IOException
import java.net.URI
import javax.net.ssl.HttpsURLConnection

internal fun interface FileTranscriber {
    fun transcribe(wav: ByteArray): String
}

internal object FakeTranscriber : FileTranscriber {
    override fun transcribe(wav: ByteArray): String {
        require(wav.size > 44)
        return "これは録音テスト用のサンプル文です。"
    }
}

// Not wired into the test APK. An explicitly configured network build can inject this
// using a scoped gateway token, never the provider's API key.
internal class HttpsTranscriber(endpoint: URI, private val token: String) : FileTranscriber {
    private val url = endpoint.also {
        require(it.scheme == "https" && it.host != null && it.userInfo == null &&
            it.query == null && it.fragment == null &&
            (it.path.isEmpty() || it.path == "/v1/transcribe"))
        require(token.length in 32..256 && token.all { c -> c.isLetterOrDigit() || c in "-_" })
    }.resolve("/v1/transcribe").toURL()

    override fun transcribe(wav: ByteArray): String {
        val connection = url.openConnection() as HttpsURLConnection
        try {
            connection.connectTimeout = 5000
            connection.readTimeout = 12000
            connection.instanceFollowRedirects = false
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.setRequestProperty("Authorization", "Bearer $token")
            connection.setRequestProperty("Content-Type", "audio/wav")
            connection.setFixedLengthStreamingMode(wav.size)
            connection.outputStream.use { it.write(wav) }
            if (connection.responseCode != 200) throw IOException("Transcription gateway rejected the request")
            return connection.inputStream.reader(Charsets.UTF_8).use { reader ->
                val out = StringBuilder()
                val block = CharArray(1024)
                while (true) {
                    val n = reader.read(block)
                    if (n < 0) break
                    if (out.length + n > 4000) throw IOException("Response too large")
                    out.append(block, 0, n)
                }
                out.toString().trim()
            }
        } finally {
            connection.disconnect()
        }
    }
}

