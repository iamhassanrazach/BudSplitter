package io.github.iamhassanrazach.babyaware

import android.content.Context
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo

/** Everything the app remembers between launches, stored on the phone only. */
object Prefs {

    private const val FILE = "babyaware"
    private const val KEY_SENSITIVITY = "sensitivity"
    private const val KEY_VOLUME = "volume"
    private const val KEY_EAR = "ear"
    private const val KEY_PAUSE_MUSIC = "pause_music"
    private const val KEY_EARBUDS_IN_NURSERY = "earbuds_in_nursery"
    private const val KEY_DISCLAIMER = "disclaimer_accepted"
    private const val KEY_PURCHASED = "purchased"
    private const val KEY_DEBUG_PREMIUM = "debug_premium"
    private const val KEY_LOG = "log"
    private const val MAX_LOG_LINES = 20

    private fun sp(context: Context): SharedPreferences =
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun sensitivity(context: Context): Int = sp(context).getInt(KEY_SENSITIVITY, 60)
    fun setSensitivity(context: Context, value: Int) = sp(context).edit().putInt(KEY_SENSITIVITY, value).apply()

    fun volume(context: Context): Int = sp(context).getInt(KEY_VOLUME, 50)
    fun setVolume(context: Context, value: Int) = sp(context).edit().putInt(KEY_VOLUME, value).apply()

    fun earMode(context: Context): Int = sp(context).getInt(KEY_EAR, AudioEngine.EAR_BOTH)
    fun setEarMode(context: Context, value: Int) = sp(context).edit().putInt(KEY_EAR, value).apply()

    fun pauseMusic(context: Context): Boolean = sp(context).getBoolean(KEY_PAUSE_MUSIC, false)
    fun setPauseMusic(context: Context, value: Boolean) = sp(context).edit().putBoolean(KEY_PAUSE_MUSIC, value).apply()

    /**
     * false = the phone stays in the nursery and you wear the earbuds (the original mode).
     * true  = the earbuds stay in the nursery as the microphone and the phone stays with you.
     */
    fun earbudsInNursery(context: Context): Boolean = sp(context).getBoolean(KEY_EARBUDS_IN_NURSERY, false)
    fun setEarbudsInNursery(context: Context, value: Boolean) =
        sp(context).edit().putBoolean(KEY_EARBUDS_IN_NURSERY, value).apply()

    fun disclaimerAccepted(context: Context): Boolean = sp(context).getBoolean(KEY_DISCLAIMER, false)
    fun setDisclaimerAccepted(context: Context) = sp(context).edit().putBoolean(KEY_DISCLAIMER, true).apply()

    // ---- Premium ----

    /** What Google Play last told us. Billing.kt keeps this up to date. */
    fun setPurchased(context: Context, value: Boolean) = sp(context).edit().putBoolean(KEY_PURCHASED, value).apply()

    /** True for builds run from Android Studio, false for the Play Store version. */
    fun isDebugBuild(context: Context): Boolean =
        (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0

    fun debugPremium(context: Context): Boolean = sp(context).getBoolean(KEY_DEBUG_PREMIUM, false)
    fun setDebugPremium(context: Context, value: Boolean) = sp(context).edit().putBoolean(KEY_DEBUG_PREMIUM, value).apply()

    fun isPremium(context: Context): Boolean =
        sp(context).getBoolean(KEY_PURCHASED, false) || (isDebugBuild(context) && debugPremium(context))

    // ---- Activity log (newest first) ----

    fun log(context: Context): List<String> =
        (sp(context).getString(KEY_LOG, "") ?: "").split('\n').filter { it.isNotBlank() }

    fun addLogLine(context: Context, line: String) {
        val lines = (listOf(line) + log(context)).take(MAX_LOG_LINES)
        sp(context).edit().putString(KEY_LOG, lines.joinToString("\n")).apply()
    }
}
