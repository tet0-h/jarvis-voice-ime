package dev.jarvis.ime

import android.content.Context

/** Opt-in UX preferences only. Kept separate from Keystore-encrypted gateway credentials. */
internal class UiPreferences(context: Context) {
    private val prefs = context.getSharedPreferences("ui-prefs", Context.MODE_PRIVATE)

    var soundCueEnabled: Boolean
        get() = prefs.getBoolean(KEY_SOUND_CUE, false)
        set(value) {
            prefs.edit().putBoolean(KEY_SOUND_CUE, value).apply()
        }

    fun isPersonalQuickStartApproved(config: GatewayConfig?): Boolean =
        PersonalQuickStartPolicy.isApproved(config, prefs.getString(KEY_PERSONAL_QUICK_START, null))

    fun approvePersonalQuickStart(config: GatewayConfig): Boolean {
        val fingerprint = config.quickStartFingerprint() ?: return false
        return prefs.edit().putString(KEY_PERSONAL_QUICK_START, fingerprint).commit()
    }

    fun clearPersonalQuickStart(): Boolean =
        prefs.edit().remove(KEY_PERSONAL_QUICK_START).commit()

    companion object {
        private const val KEY_SOUND_CUE = "sound-cue-enabled"
        private const val KEY_PERSONAL_QUICK_START = "personal-quick-start-fingerprint"
    }
}

internal object PersonalQuickStartPolicy {
    fun isApproved(config: GatewayConfig?, storedFingerprint: String?): Boolean {
        if (config == null || config.route != GatewayRoute.PERSONAL || storedFingerprint.isNullOrEmpty()) {
            return false
        }
        val expected = config.quickStartFingerprint() ?: return false
        return expected == storedFingerprint
    }
}
