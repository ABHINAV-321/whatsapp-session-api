package `in`.zenvx.wasession

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import java.security.SecureRandom

/**
 * Encrypted storage for the Supabase session + user settings.
 *
 * IMPORTANT (multi-process): EncryptedSharedPreferences is NOT safe to open
 * from two processes at once. This class must only be used from the MAIN
 * process (MainActivity). The ":node" process (WABridgeService) and
 * BootReceiver never touch it — they read plain files written by the main
 * process instead. See [BridgeFiles]:
 *   filesDir/bridge/config.json   session + settings snapshot for Node/service
 *   filesDir/bridge/boot.enabled  start-on-boot flag
 *   filesDir/bridge/stop.flag     user pressed Stop
 */
class Prefs(context: Context) {

    private val prefs: SharedPreferences = run {
        val masterKey = MasterKey.Builder(context.applicationContext)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        EncryptedSharedPreferences.create(
            context.applicationContext,
            FILE_NAME,
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    }

    // ---- Supabase connection / session -------------------------------------

    var supabaseUrl: String
        get() = prefs.getString(KEY_SUPABASE_URL, "") ?: ""
        set(v) = prefs.edit().putString(KEY_SUPABASE_URL, v.trim().trimEnd('/')).apply()

    var anonKey: String
        get() = prefs.getString(KEY_ANON_KEY, "") ?: ""
        set(v) = prefs.edit().putString(KEY_ANON_KEY, v.trim()).apply()

    var accessToken: String
        get() = prefs.getString(KEY_ACCESS_TOKEN, "") ?: ""
        set(v) = prefs.edit().putString(KEY_ACCESS_TOKEN, v).apply()

    var refreshToken: String
        get() = prefs.getString(KEY_REFRESH_TOKEN, "") ?: ""
        set(v) = prefs.edit().putString(KEY_REFRESH_TOKEN, v).apply()

    var turnstileSiteKey: String
        get() = prefs.getString(KEY_TURNSTILE_SITE_KEY, "") ?: ""
        set(v) = prefs.edit().putString(KEY_TURNSTILE_SITE_KEY, v.trim()).apply()

    var turnstileHostname: String
        get() = prefs.getString(KEY_TURNSTILE_HOSTNAME, "") ?: ""
        set(v) = prefs.edit().putString(KEY_TURNSTILE_HOSTNAME, v.trim().lowercase()).apply()

    var pkceVerifier: String
        get() = prefs.getString(KEY_PKCE_VERIFIER, "") ?: ""
        set(v) = prefs.edit().putString(KEY_PKCE_VERIFIER, v).apply()

    var userEmail: String
        get() = prefs.getString(KEY_USER_EMAIL, "") ?: ""
        set(v) = prefs.edit().putString(KEY_USER_EMAIL, v.trim().lowercase()).apply()

    /** True only for the single allowlisted account (see [ALLOWED_EMAIL]). */
    val hasAllowedSession: Boolean
        get() = isAllowedEmail(userEmail)

    val hasSession: Boolean
        get() = supabaseUrl.isNotEmpty() && anonKey.isNotEmpty() &&
            accessToken.isNotEmpty() && hasAllowedSession

    // ---- Local bridge token (authenticates calls to 127.0.0.1:47831) -------

    var bridgeToken: String
        get() = prefs.getString(KEY_BRIDGE_TOKEN, "") ?: ""
        private set(v) = prefs.edit().putString(KEY_BRIDGE_TOKEN, v).apply()

    /** Returns the existing bridge token, generating and storing one if absent. */
    fun ensureBridgeToken(): String {
        if (bridgeToken.isEmpty()) {
            val bytes = ByteArray(32)
            SecureRandom().nextBytes(bytes)
            bridgeToken = bytes.joinToString("") { "%02x".format(it) }
        }
        return bridgeToken
    }

    // ---- Sending settings ---------------------------------------------------

    var delayMinSec: Int
        get() = prefs.getInt(KEY_DELAY_MIN, DEFAULT_DELAY_MIN_SEC)
        set(v) = prefs.edit().putInt(KEY_DELAY_MIN, v).apply()

    var delayMaxSec: Int
        get() = prefs.getInt(KEY_DELAY_MAX, DEFAULT_DELAY_MAX_SEC)
        set(v) = prefs.edit().putInt(KEY_DELAY_MAX, v).apply()

    var dailyCap: Int
        get() = prefs.getInt(KEY_DAILY_CAP, DEFAULT_DAILY_CAP)
        set(v) = prefs.edit().putInt(KEY_DAILY_CAP, v).apply()

    var maxAgeHours: Int
        get() = prefs.getInt(KEY_MAX_AGE_HOURS, DEFAULT_MAX_AGE_HOURS)
        set(v) = prefs.edit().putInt(KEY_MAX_AGE_HOURS, v).apply()

    var perRecipientCooldownSec: Int
        get() = prefs.getInt(KEY_COOLDOWN_SEC, DEFAULT_COOLDOWN_SEC)
        set(v) = prefs.edit().putInt(KEY_COOLDOWN_SEC, v).apply()

    var startOnBoot: Boolean
        get() = prefs.getBoolean(KEY_START_ON_BOOT, true)
        set(v) = prefs.edit().putBoolean(KEY_START_ON_BOOT, v).apply()

    var onboarded: Boolean
        get() = prefs.getBoolean(KEY_ONBOARDED, false)
        set(v) = prefs.edit().putBoolean(KEY_ONBOARDED, v).apply()

    // ---- Session lifecycle --------------------------------------------------

    fun saveSession(url: String, anon: String, email: String, access: String, refresh: String) {
        prefs.edit()
            .putString(KEY_SUPABASE_URL, url.trim().trimEnd('/'))
            .putString(KEY_ANON_KEY, anon.trim())
            .putString(KEY_USER_EMAIL, email.trim().lowercase())
            .putString(KEY_ACCESS_TOKEN, access)
            .putString(KEY_REFRESH_TOKEN, refresh)
            .apply()
        ensureBridgeToken()
    }

    fun saveTokens(access: String, refresh: String) {
        prefs.edit()
            .putString(KEY_ACCESS_TOKEN, access)
            .putString(KEY_REFRESH_TOKEN, refresh)
            .apply()
    }

    /** Clears the session only; URL/anon key/settings stay for an easy re-login. */
    fun clearSession() {
        prefs.edit()
            .remove(KEY_ACCESS_TOKEN)
            .remove(KEY_REFRESH_TOKEN)
            .remove(KEY_USER_EMAIL)
            .remove(KEY_PKCE_VERIFIER)
            .apply()
    }

    companion object {
        /**
         * Single-account allowlist: only this Google account may use the
         * bridge. Enforced in the app after OAuth, again in the Node
         * worker before claiming, and in Supabase via
         * sql/supabase_setup.sql (RLS/RPC email check + auth trigger).
         * Keep all three in sync if this ever changes.
         */
        const val ALLOWED_EMAIL = "abhi.technophile@gmail.com"

        fun isAllowedEmail(email: String?): Boolean =
            email?.trim()?.lowercase() == ALLOWED_EMAIL

        private const val FILE_NAME = "wa_bridge_secure_prefs"
        private const val KEY_SUPABASE_URL = "supabaseUrl"
        private const val KEY_ANON_KEY = "anonKey"
        private const val KEY_ACCESS_TOKEN = "accessToken"
        private const val KEY_REFRESH_TOKEN = "refreshToken"
        private const val KEY_USER_EMAIL = "userEmail"
        private const val KEY_PKCE_VERIFIER = "pkceVerifier"
        private const val KEY_TURNSTILE_SITE_KEY = "turnstileSiteKey"
        private const val KEY_TURNSTILE_HOSTNAME = "turnstileHostname"
        private const val KEY_BRIDGE_TOKEN = "bridgeToken"
        private const val KEY_DELAY_MIN = "delayMinSec"
        private const val KEY_DELAY_MAX = "delayMaxSec"
        private const val KEY_DAILY_CAP = "dailyCap"
        private const val KEY_MAX_AGE_HOURS = "maxAgeHours"
        private const val KEY_COOLDOWN_SEC = "perRecipientCooldownSec"
        private const val KEY_START_ON_BOOT = "startOnBoot"
        private const val KEY_ONBOARDED = "onboarded"

        // Conservative anti-ban defaults for a spare number.
        const val DEFAULT_DELAY_MIN_SEC = 2
        const val DEFAULT_DELAY_MAX_SEC = 6
        const val DEFAULT_DAILY_CAP = 100
        const val DEFAULT_MAX_AGE_HOURS = 24
        const val DEFAULT_COOLDOWN_SEC = 3600
    }
}
