package `in`.zenvx.wasession

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Plain-file contract shared between processes. This is the ONLY state the
 * ":node" process and BootReceiver may read, because EncryptedSharedPreferences
 * (see [Prefs]) is not multi-process safe.
 *
 *   filesDir/bridge/config.json   written by MainActivity (main process),
 *                                 read by WABridgeService and passed to Node.
 *   filesDir/bridge/boot.enabled  presence = start service on boot.
 *   filesDir/bridge/stop.flag     presence = user pressed Stop; the watchdog
 *                                 must not restart Node while this exists.
 *
 * config.json lives in app-private internal storage (filesDir), which other
 * apps cannot read on a non-rooted device. It contains the Supabase session
 * tokens because Node needs them; treat it as a secret and delete it on
 * sign-out (MainActivity does).
 */
object BridgeFiles {

    const val BRIDGE_PORT = 47831
    const val LOCAL_BASE_URL = "http://127.0.0.1:$BRIDGE_PORT"

    fun bridgeDir(context: Context): File =
        File(context.filesDir, "bridge").apply { mkdirs() }

    fun configFile(context: Context): File = File(bridgeDir(context), "config.json")

    fun bootFlagFile(context: Context): File = File(bridgeDir(context), "boot.enabled")

    fun stopFlagFile(context: Context): File = File(bridgeDir(context), "stop.flag")

    /** Directory Node should use for the WhatsApp auth state / session files. */
    fun waAuthDir(context: Context): File =
        File(bridgeDir(context), "wa-auth").apply { mkdirs() }

    // ---- config.json --------------------------------------------------------

    /**
     * Snapshots [prefs] into config.json (atomically, via temp file + rename)
     * so the ":node" process and Node itself can read it. Called from the main
     * process after login, after a token refresh, and after settings changes.
     *
     * Both flat keys and nested copies are written so the Node side can use
     * whichever shape it prefers; unknown keys are harmless.
     */
    fun writeConfig(context: Context, prefs: Prefs) {
        val settings = JSONObject()
            .put("delayMinSec", prefs.delayMinSec)
            .put("delayMaxSec", prefs.delayMaxSec)
            .put("dailyCap", prefs.dailyCap)
            .put("maxAgeHours", prefs.maxAgeHours)
            .put("perRecipientCooldownSec", prefs.perRecipientCooldownSec)
            .put("delay_min_sec", prefs.delayMinSec)
            .put("delay_max_sec", prefs.delayMaxSec)
            .put("daily_cap", prefs.dailyCap)
            .put("max_age_hours", prefs.maxAgeHours)
            .put("per_recipient_cooldown_sec", prefs.perRecipientCooldownSec)
            .put("startOnBoot", prefs.startOnBoot)

        val config = JSONObject()
            .put("supabaseUrl", prefs.supabaseUrl)
            .put("anonKey", prefs.anonKey)
            .put("supabaseAnonKey", prefs.anonKey)
            .put("accessToken", prefs.accessToken)
            .put("refreshToken", prefs.refreshToken)
            .put("bridgeToken", prefs.ensureBridgeToken())
            .put("port", BRIDGE_PORT)
            .put("dataDir", bridgeDir(context).absolutePath)
            .put("authDir", waAuthDir(context).absolutePath)
            .put("sessionDir", waAuthDir(context).absolutePath)
            .put("settings", settings)
            .put(
                "supabase", JSONObject()
                    .put("url", prefs.supabaseUrl)
                    .put("anonKey", prefs.anonKey)
            )
            .put(
                "auth", JSONObject()
                    .put("accessToken", prefs.accessToken)
                    .put("refreshToken", prefs.refreshToken)
                    .put("email", prefs.userEmail)
            )

        val target = configFile(context)
        val tmp = File(target.parentFile, "config.json.tmp")
        tmp.writeText(config.toString(2))
        if (!tmp.renameTo(target)) {
            // renameTo can fail across filesystems; same dir, so just overwrite.
            target.writeText(config.toString(2))
            tmp.delete()
        }
    }

    fun readConfig(context: Context): JSONObject? = try {
        val f = configFile(context)
        if (f.exists()) JSONObject(f.readText()) else null
    } catch (e: Exception) {
        null
    }

    /** Bridge token for authenticating localhost calls; "" if not signed in. */
    fun readBridgeToken(context: Context): String =
        readConfig(context)?.optString("bridgeToken", "") ?: ""

    fun hasConfig(context: Context): Boolean {
        val cfg = readConfig(context) ?: return false
        val email = cfg.optJSONObject("auth")?.optString("email") ?: ""
        return cfg.optString("supabaseUrl").isNotEmpty() &&
            cfg.optString("accessToken").isNotEmpty() &&
            Prefs.isAllowedEmail(email)
    }

    fun logFile(context: Context): File = File(bridgeDir(context), "bridge.log")

    @Synchronized
    fun appendLog(context: Context, message: String) {
        try {
            val f = logFile(context)
            if (f.exists() && f.length() > 512 * 1024) {
                val tail = f.readText().takeLast(128 * 1024)
                f.writeText(tail)
            }
            val ts = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
            f.appendText("[$ts] $message\n")
        } catch (e: Exception) { /* logging must never crash bridge */ }
    }

    fun readLog(context: Context): String = try {
        val f = logFile(context)
        if (f.exists()) f.readText().takeLast(64 * 1024) else ""
    } catch (e: Exception) { "" }

    fun deleteConfig(context: Context) {
        configFile(context).delete()
    }

    // ---- boot / stop flags ----------------------------------------------------

    fun setBootEnabled(context: Context, enabled: Boolean) {
        val f = bootFlagFile(context)
        if (enabled) {
            if (!f.exists()) f.writeText("1")
        } else {
            f.delete()
        }
    }

    fun isBootEnabled(context: Context): Boolean = bootFlagFile(context).exists()

    fun setStopFlag(context: Context) {
        val f = stopFlagFile(context)
        if (!f.exists()) f.writeText("1")
    }

    fun clearStopFlag(context: Context) {
        stopFlagFile(context).delete()
    }

    fun isStopFlagSet(context: Context): Boolean = stopFlagFile(context).exists()
}
