package com.zalorec.android.data

import android.content.Context
import android.content.SharedPreferences
import com.zalorec.android.model.AudioSourcePref

class AppSettings(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var autoRecordZalo: Boolean
        get() = prefs.getBoolean(KEY_AUTO_RECORD, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_RECORD, value).apply()

    /**
     * Automatically turns on phone speakerphone during recorded Zalo calls
     * (unless wired or Bluetooth headphones are connected) so both voices capture clearly without root.
     */
    var autoSpeakerphone: Boolean
        get() = prefs.getBoolean(KEY_AUTO_SPEAKER, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_SPEAKER, value).apply()

    var ignoreShortCalls: Boolean
        get() = prefs.getBoolean(KEY_IGNORE_SHORT, true)
        set(value) = prefs.edit().putBoolean(KEY_IGNORE_SHORT, value).apply()

    var minCallSeconds: Int
        get() = prefs.getInt(KEY_MIN_CALL_SEC, 5)
        set(value) = prefs.edit().putInt(KEY_MIN_CALL_SEC, value.coerceIn(1, 30)).apply()

    var vibrateFeedback: Boolean
        get() = prefs.getBoolean(KEY_VIBRATE, true)
        set(value) = prefs.edit().putBoolean(KEY_VIBRATE, value).apply()

    var audioSourcePref: AudioSourcePref
        get() = AudioSourcePref.fromKey(prefs.getString(KEY_AUDIO_SOURCE, AudioSourcePref.AUTO_OPTIMAL.key))
        set(value) = prefs.edit().putString(KEY_AUDIO_SOURCE, value.key).apply()

    /** 0 = keep forever; positive integer = delete non-favorite recordings older than N days. */
    var retentionDays: Int
        get() = prefs.getInt(KEY_RETENTION_DAYS, 0)
        set(value) = prefs.edit().putInt(KEY_RETENTION_DAYS, value.coerceAtLeast(0)).apply()

    var lastUpdateCheckMs: Long
        get() = prefs.getLong(KEY_LAST_UPDATE_CHECK_MS, 0L)
        set(value) = prefs.edit().putLong(KEY_LAST_UPDATE_CHECK_MS, value.coerceAtLeast(0L)).apply()

    var customUpdateUrl: String
        get() = prefs.getString(KEY_CUSTOM_UPDATE_URL, "")?.trim().orEmpty()
        set(value) = prefs.edit().putString(KEY_CUSTOM_UPDATE_URL, value.trim()).apply()

    companion object {
        private const val PREFS_NAME = "zalorec_settings"
        private const val KEY_AUTO_RECORD = "auto_record_zalo"
        private const val KEY_AUTO_SPEAKER = "auto_speakerphone"
        private const val KEY_IGNORE_SHORT = "ignore_short_calls"
        private const val KEY_MIN_CALL_SEC = "min_call_seconds"
        private const val KEY_VIBRATE = "vibrate_feedback"
        private const val KEY_AUDIO_SOURCE = "audio_source_pref"
        private const val KEY_RETENTION_DAYS = "retention_days"
        private const val KEY_LAST_UPDATE_CHECK_MS = "last_update_check_ms"
        private const val KEY_CUSTOM_UPDATE_URL = "custom_update_url"
    }
}
