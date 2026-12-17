package dev.jarvis.ime

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

// Fixed and paid trials must never share credentials, preferences or Keystore keys.
internal class HostSettings(context: Context, private val route: GatewayRoute = GatewayRoute.HOST_TEST) {
    private val name = when (route) {
        GatewayRoute.HOST_TEST -> "host-test"
        GatewayRoute.CLOUD_VOICE -> "cloud-voice"
        GatewayRoute.PERSONAL -> "personal"
        else -> error("Not a hosted route")
    }
    private val prefs = context.getSharedPreferences(name, Context.MODE_PRIVATE)
    private val alias = "jarvis-$name-v1"

    fun parse(bundle: String) = when (route) {
        GatewayRoute.PERSONAL -> GatewayConfig.personal(bundle)
        GatewayRoute.CLOUD_VOICE -> GatewayConfig.cloudVoice(bundle)
        GatewayRoute.HOST_TEST -> GatewayConfig.hostTest(bundle)
        else -> null
    }

    private fun key(create: Boolean): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val existing = store.getKey(alias, null) as? SecretKey
        if (existing != null) return existing
        check(create)
        val spec = KeyGenParameterSpec.Builder(alias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256).build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
            .apply { init(spec) }.generateKey()
    }

    fun save(bundle: String): Boolean = try {
        requireNotNull(parse(bundle))
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key(true))
        require(cipher.iv.size == 12)
        val encrypted = cipher.iv + cipher.doFinal(bundle.toByteArray())
        prefs.edit().putString("bundle", Base64.encodeToString(encrypted, Base64.NO_WRAP)).commit()
    } catch (_: Exception) { false }

    fun read(): GatewayConfig? = try {
        val encrypted = Base64.decode(requireNotNull(prefs.getString("bundle", null)), Base64.NO_WRAP)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(false), GCMParameterSpec(128, encrypted, 0, 12))
        parse(String(cipher.doFinal(encrypted, 12, encrypted.size - 12), Charsets.UTF_8))
    } catch (_: Exception) { null }

    fun clear(): Boolean = try {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        if (store.containsAlias(alias)) store.deleteEntry(alias)
        prefs.edit().remove("bundle").commit()
    } catch (_: Exception) { false }
}
