package io.github.iammaplezeng.voicecall.keepalive

import android.content.SharedPreferences
import android.os.Build

internal object ModuleSettings {
    const val SYSTEM = "system"
    const val GEMINI = "com.google.android.apps.bard"
    const val GOOGLE = "com.google.android.googlequicksearchbox"
    const val LIVE_SERVICE =
        "com.google.android.apps.search.assistant.surfaces.voice.robin.ui.conversationmode.service.LiveService"
    const val GOOGLE_SEARCH = "$GOOGLE:search"
    const val FLOATY_ACTIVITY =
        "com.google.android.apps.search.assistant.surfaces.voice.robin.ui.floaty.activity.FloatyActivity"
    const val VERIFIED_CODE = 301831138L
    const val VERIFIED_VERSION = "17.72.17.ve.arm64"
    data class GoogleBuild(
        val timer: String, val continuation: String, val delay: String,
        val unit: String, val suspended: String, val taskHandler: String? = null,
        val privacyTimer: String? = null, val privacyLabel: String = "c",
    )

    fun googleBuild(code: Long, name: String?): GoogleBuild? = when {
        code == VERIFIED_CODE && name == VERIFIED_VERSION ->
            GoogleBuild("blnr", "hiiq", "hitf", "hifr", "hija")
        code == 301841514L && name == "17.78.14.ve.arm64" ->
            GoogleBuild("bnpr", "hmwl", "hnhg", "hmtm", "hmwv", "bokh")
        code == 301844502L && name == "17.80.14.ve.arm64" ->
            GoogleBuild("boqq", "hvxd", "hwhx", "hvud", "hvxn", "bplr", "boqp", "c")
        code == 301847836L && name == "17.82.15.ve.arm64" ->
            GoogleBuild("bpsf", "icej", "icpd", "icbi", "icet", "bqqz", "bpse", "c")
        code == 301851796L && name == "17.84.16.ve.arm64" ->
            GoogleBuild("bqge", "ihmu", "ihxm", "ihjt", "ihne", "brfa", "bqgd", "c")
        else -> null
    }

    val targetPackages = setOf(GEMINI, GOOGLE)

    const val TAG = "GeminiLiveKeep"
    const val PREFS = "diagnostics"
    const val MANUAL = "power_button_grace"
    const val AUTOMATIC = "screen_timeout_grace"
    const val FLOATY_LOCK = "floaty_lock_grace"
    const val AWAKE = "screen_on_grace"
    const val PRIVACY_GRACE = "privacy_timeout_grace"
    const val AWAKE_GRACE_MINUTES = "screen_on_grace_minutes"
    const val GRACE_MINUTES = "inactivity_grace_minutes"
    const val UNLIMITED_GRACE_MINUTES = 0
    const val MAX_GRACE_MINUTES = 120
    val graceMinuteOptions = listOf(5, 10, 15, 20, 30, 45, 60, 90, 120, UNLIMITED_GRACE_MINUTES)
    const val DEFAULT_GRACE_MINUTES = 20
    const val AUDIO = "audio_monitor"
    const val DEBUG = "debug_logs"
    const val STATUS_AUTHORITY = "io.github.iammaplezeng.voicecall.keepalive.hookstatus"
    const val REPORT_HOOKS = "report_hooks"

    fun graceMinutes(preferences: SharedPreferences, key: String): Int {
        val stored = preferences.all[key] as? Int ?: return DEFAULT_GRACE_MINUTES
        return if (stored == UNLIMITED_GRACE_MINUTES || stored in 1..MAX_GRACE_MINUTES) stored else DEFAULT_GRACE_MINUTES
    }

    fun isVerifiedDevice(): Boolean = Build.VERSION.SDK_INT == 37 && Build.DEVICE == "xuanyuan" &&
        Build.VERSION.INCREMENTAL == "OS4.0.3.0.XOACNXM"
}
