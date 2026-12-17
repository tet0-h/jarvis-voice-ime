package dev.jarvis.ime

import java.net.Proxy
import java.net.URL
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.HttpsURLConnection

// Only the public commitment is displayed. Pending secrets never leave RAM
// except for the one-time proof sent over verified HTTPS.
internal class PersonalEnrollment(val origin: String, now: Long = System.currentTimeMillis()) {
    init { require(GatewayConfig.personalOrigin(origin)) }

    private val until = now + 300_000L
    private val random = SecureRandom()
    private fun secret() = ByteArray(32).let { random.nextBytes(it); hex(it) }
    private val proof = secret()
    private val token = secret()
    private val device = deviceHash(token)
    private val submitted = AtomicBoolean()
    val publicCode = commitment(origin, until, proof, device)

    fun valid(now: Long = System.currentTimeMillis()) = now < until && now >= until - 300_000L

    // One attempt. An uncertain response must be revoked by the operator.
    fun exchange(): String {
        check(valid() && submitted.compareAndSet(false, true))
        val connection = URL("$origin/v1/personal/register").openConnection(Proxy.NO_PROXY) as HttpsURLConnection
        try {
            connection.connectTimeout = 3000
            connection.readTimeout = 12000
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.setRequestProperty("Authorization", "Bearer $proof")
            connection.setRequestProperty("X-Jarvis-Mode", "personal-enroll")
            connection.setRequestProperty("X-Jarvis-Expires", until.toString())
            connection.setRequestProperty("Content-Type", "text/plain")
            connection.setRequestProperty("Connection", "close")
            val bytes = device.toByteArray(Charsets.US_ASCII)
            connection.setFixedLengthStreamingMode(bytes.size)
            connection.outputStream.use { check(valid()); it.write(bytes) }
            check(connection.responseCode == 204 && valid())
            return "JARVIS-PERSONAL-1\n$origin\n$token"
        } finally {
            connection.disconnect()
        }
    }

    companion object {
        private const val digits = "0123456789abcdef"
        private fun hex(bytes: ByteArray) = buildString {
            for (b in bytes) {
                append(digits[(b.toInt() and 255) ushr 4])
                append(digits[b.toInt() and 15])
            }
        }
        private fun sha(value: String) = hex(MessageDigest.getInstance("SHA-256").digest(value.toByteArray()))
        fun deviceHash(token: String) = sha("jarvis-device-v1\n$token")
        fun commitment(origin: String, until: Long, proof: String, device: String) =
            "$until." + sha("jarvis-pair-v1\n$origin\n$until\n$proof\n$device")
    }
}
