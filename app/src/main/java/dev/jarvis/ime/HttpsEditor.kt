package dev.jarvis.ime

import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.net.Proxy
import java.net.URL
import javax.net.ssl.HttpsURLConnection

internal class HttpsEditor(private val config: GatewayConfig) {
    fun propose(
        draft: String,
        instruction: String,
        vocabulary: List<String>,
        upload: GatewayUpload,
    ): EditProposal {
        require(config.route == GatewayRoute.PERSONAL && config.platformTls)
        val endpoint = requireNotNull(config.editEndpoint)
        val mode = requireNotNull(config.editMode)
        val bodyBytes = EditProposalCodec.encodeRequest(draft, instruction, vocabulary).toByteArray(Charsets.UTF_8)
        if (bodyBytes.size > EditProposalCodec.MAX_REQUEST_BYTES) throw IOException("Edit request too large")
        upload.check()
        val c = URL(endpoint).openConnection(Proxy.NO_PROXY) as HttpsURLConnection
        try {
            upload.attach(c)
            c.connectTimeout = 3000
            c.readTimeout = 15000
            c.instanceFollowRedirects = false
            c.useCaches = false
            c.requestMethod = "POST"
            c.doOutput = true
            c.setRequestProperty("Authorization", "Bearer ${config.token}")
            c.setRequestProperty("Content-Type", "application/json")
            c.setRequestProperty("X-Jarvis-Mode", mode)
            c.setFixedLengthStreamingMode(bodyBytes.size)
            upload.check()
            check(config.valid())
            c.outputStream.use {
                upload.check()
                check(config.valid())
                it.write(bodyBytes)
            }
            upload.check()
            val status = c.responseCode
            if (status != 200) throw IOException("Gateway HTTP $status")
            val raw = readJsonResponse(c.inputStream, upload)
            check(config.valid())
            return EditProposalCodec.parseAndValidate(raw, draft) ?: throw IOException("Invalid edit response")
        } finally {
            bodyBytes.fill(0)
            upload.detach()
            c.disconnect()
        }
    }

    private fun readJsonResponse(input: InputStream, upload: GatewayUpload): String =
        InputStreamReader(input, Charsets.UTF_8.newDecoder()).use { reader ->
            val text = StringBuilder()
            val chunk = CharArray(1024)
            while (true) {
                upload.check()
                val n = reader.read(chunk)
                if (n < 0) break
                if (text.length + n > 65536) throw IOException("Response too large")
                text.append(chunk, 0, n)
            }
            upload.check()
            text.toString()
        }
}
