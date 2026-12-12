package com.callhandler.service.settings

import android.content.Context
import androidx.preference.PreferenceManager

enum class SpamAnnouncementPolicy(val prefValue: String) {
    NORMAL("normal"),
    WARNING("warning"),
    BLOCK("block");

    companion object {
        fun fromPref(value: String?): SpamAnnouncementPolicy =
            entries.firstOrNull { it.prefValue.equals(value, ignoreCase = true) } ?: BLOCK
    }
}

/**
 * Typed accessor over the app's SharedPreferences. Keys mirror
 * res/xml/preferences.xml, so the settings UI and the service always agree.
 */
class SettingsManager(context: Context) {

    private val prefs =
        PreferenceManager.getDefaultSharedPreferences(context.applicationContext)

    /** Listen for Answer/Reject/Silent/Speaker during cellular calls. */
    val voiceCommandsEnabled: Boolean
        get() = prefs.getBoolean(KEY_VOICE_COMMANDS, true)

    /** Announce caller ID through Bluetooth earphones when connected. */
    val announcementEnabled: Boolean
        get() = prefs.getBoolean(KEY_ANNOUNCEMENT, true)

    /** Whether announcement repeating is enabled. */
    val repeatAnnouncementEnabled: Boolean
        get() = prefs.getBoolean(KEY_REPEAT_ANNOUNCEMENT, false)

    /** TTS speech rate in percent (50..200; 100 = normal). */
    val speechRatePct: Int
        get() = prefs.getInt(KEY_SPEECH_RATE, 100).coerceIn(50, 200)

    /** Announcement volume as a percentage of the stream's max index (0..100). 0 = off. */
    val announcementVolumePct: Int
        get() = prefs.getInt(KEY_ANNOUNCEMENT_VOLUME, 100).coerceIn(0, 100)

    /** Announce VoIP calls (WhatsApp, Instagram, etc.) through Bluetooth. */
    val voipAnnouncementEnabled: Boolean
        get() = prefs.getBoolean(KEY_VOIP_ANNOUNCEMENT, true)

    /** Spam call announcement policy. */
    val spamAnnouncementPolicy: SpamAnnouncementPolicy
        get() = SpamAnnouncementPolicy.fromPref(prefs.getString(KEY_SPAM_POLICY, "block"))

    /** Whether announcement volume persists into the answered call. */
    val keepCallVolumeEnabled: Boolean
        get() = prefs.getBoolean(KEY_KEEP_CALL_VOLUME, true)

    /** Whether automatic update checks on startup are enabled. */
    val checkUpdatesEnabled: Boolean
        get() = prefs.getBoolean(KEY_CHECK_UPDATES, true)

    /** Update the check updates preference (for programmatic changes and testing). */
    fun setCheckUpdatesEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_CHECK_UPDATES, enabled).apply()
    }

    companion object {
        const val KEY_VOICE_COMMANDS = "pref_voice_commands_enabled"
        const val KEY_ANNOUNCEMENT = "pref_announcement_enabled"
        const val KEY_REPEAT_ANNOUNCEMENT = "pref_repeat_enabled"
        const val KEY_SPEECH_RATE = "pref_speech_rate_pct"
        const val KEY_ANNOUNCEMENT_VOLUME = "pref_announcement_volume_pct"
        const val KEY_KEEP_CALL_VOLUME = "pref_keep_call_volume_enabled"
        const val KEY_VOIP_ANNOUNCEMENT = "pref_voip_announcement_enabled"
        const val KEY_SPAM_POLICY = "pref_spam_announcement_policy"
        const val KEY_CHECK_UPDATES = "pref_check_updates_enabled"
    }
}
