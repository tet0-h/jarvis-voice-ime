package dev.jarvis.ime

import android.content.Context
import android.media.MediaRecorder

internal enum class MicSource(
    val key: String,
    val androidSource: Int,
    val label: String,
    val shortLabel: String,
) {
    MIC("mic", MediaRecorder.AudioSource.MIC, "標準マイク（MIC）", "MIC"),
    VOICE_RECOGNITION(
        "voice-recognition",
        MediaRecorder.AudioSource.VOICE_RECOGNITION,
        "音声認識向け（VOICE_RECOGNITION）",
        "VOICE",
    ),
    ;

    fun next(): MicSource = if (this == MIC) VOICE_RECOGNITION else MIC

    companion object {
        fun fromStored(value: String?): MicSource =
            entries.firstOrNull { it.key == value } ?: MIC
    }
}

/** Opt-in UX preferences only. Kept separate from Keystore-encrypted gateway credentials. */
internal class UiPreferences(context: Context) {
    private val prefs = context.getSharedPreferences("ui-prefs", Context.MODE_PRIVATE)

    var soundCueEnabled: Boolean
        get() = prefs.getBoolean(KEY_SOUND_CUE, false)
        set(value) {
            prefs.edit().putBoolean(KEY_SOUND_CUE, value).apply()
        }

    var micSource: MicSource
        get() = MicSource.fromStored(prefs.getString(KEY_MIC_SOURCE, null))
        set(value) {
            prefs.edit().putString(KEY_MIC_SOURCE, value.key).apply()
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
        private const val KEY_MIC_SOURCE = "mic-source"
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

