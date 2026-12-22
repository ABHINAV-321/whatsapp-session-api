package `in`.zenvx.wasession

import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.ScrollView
import androidx.appcompat.app.AlertDialog

/**
 * OEM battery/autostart survival guide. Aggressive OEM battery managers are
 * the #1 reason a phone-hosted bridge silently dies overnight, so this is
 * part of onboarding, not a buried help page.
 */
object OemGuide {

    private data class Guide(
        val brand: String,
        val steps: List<String>,
        /** Candidate autostart settings screens, tried in order. */
        val autostartComponents: List<ComponentName>
    )

    private fun guideFor(manufacturer: String): Guide {
        val m = manufacturer.lowercase()
        return when {
            m.contains("xiaomi") || m.contains("redmi") || m.contains("poco") -> Guide(
                "Xiaomi / Redmi / POCO",
                listOf(
                    "Settings → Apps → Manage apps → WA Bridge → Autostart: turn ON.",
                    "Same screen → Battery saver: choose \"No restrictions\".",
                    "Open Recents, long-press the WA Bridge card and tap the lock icon so it is never swiped away.",
                    "Settings → Apps → Manage apps → WA Bridge → turn OFF \"Pause app activity if unused\" if shown."
                ),
                listOf(
                    ComponentName(
                        "com.miui.securitycenter",
                        "com.miui.permcenter.autostart.AutoStartManagementActivity"
                    ),
                    ComponentName(
                        "com.miui.securitycenter",
                        "com.miui.powercenter.PowerSettings"
                    )
                )
            )
            m.contains("oppo") || m.contains("realme") -> Guide(
                "OPPO / realme",
                listOf(
                    "Settings → Apps → Auto-launch (or App management → WA Bridge → Auto-launch): turn ON for WA Bridge.",
                    "Settings → Battery → More settings / App battery management → WA Bridge: allow background activity, turn OFF \"Sleep standby optimization\" if present.",
                    "Open Recents, long-press WA Bridge and lock it.",
                    "Turn OFF \"Pause app activity if unused\" for WA Bridge in App info."
                ),
                listOf(
                    ComponentName(
                        "com.coloros.safecenter",
                        "com.coloros.safecenter.permission.startup.StartupAppListActivity"
                    ),
                    ComponentName(
                        "com.oppo.safe",
                        "com.oppo.safe.permission.startup.StartupAppListActivity"
                    )
                )
            )
            m.contains("vivo") || m.contains("iqoo") -> Guide(
                "vivo / iQOO",
                listOf(
                    "Settings → Apps → Autostart (or iManager → App manager → Autostart): turn ON for WA Bridge.",
                    "Settings → Battery → Background power consumption management → WA Bridge: allow high background power usage.",
                    "Open Recents and lock the WA Bridge card (swipe down / lock icon).",
                    "Turn OFF \"Pause app activity if unused\" for WA Bridge in App info."
                ),
                listOf(
                    ComponentName(
                        "com.vivo.permissionmanager",
                        "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"
                    ),
                    ComponentName(
                        "com.iqoo.secure",
                        "com.iqoo.secure.ui.phoneoptimize.BgStartUpManager"
                    )
                )
            )
            m.contains("oneplus") -> Guide(
                "OnePlus",
                listOf(
                    "Settings → Apps → Auto-launch (or Battery → App battery management): allow WA Bridge to auto-launch.",
                    "Settings → Battery → Battery optimization → WA Bridge: choose \"Don't optimize\".",
                    "Open Recents, long-press WA Bridge and lock it.",
                    "Turn OFF \"Pause app activity if unused\" for WA Bridge in App info."
                ),
                listOf(
                    ComponentName(
                        "com.oneplus.security",
                        "com.oneplus.security.chainlaunch.view.ChainLaunchAppListActivity"
                    )
                )
            )
            m.contains("samsung") -> Guide(
                "Samsung",
                listOf(
                    "Settings → Apps → WA Bridge → Battery: choose \"Unrestricted\".",
                    "Settings → Battery → Background usage limits: make sure WA Bridge is NOT in \"Sleeping apps\" or \"Deep sleeping apps\"; add it to \"Never auto sleeping apps\".",
                    "Open Recents, tap the WA Bridge icon → \"Keep open\" / lock it.",
                    "Turn OFF \"Pause app activity if unused\" (App info → \"Remove permissions if app is unused\") for WA Bridge."
                ),
                emptyList()
            )
            else -> Guide(
                "Your phone",
                listOf(
                    "Allow WA Bridge to autostart / auto-launch if your phone has that setting.",
                    "Set WA Bridge battery usage to \"Unrestricted\" / \"No restrictions\" / \"Don't optimize\".",
                    "Lock WA Bridge in Recents so it is not swiped away.",
                    "Turn OFF \"Pause app activity if unused\" for WA Bridge in App info."
                ),
                emptyList()
            )
        }
    }

    /** Steps text for the detected manufacturer, for embedding in dialogs. */
    fun stepsText(): String {
        val guide = guideFor(Build.MANUFACTURER ?: "")
        val sb = StringBuilder()
        sb.append("Keep WA Bridge alive on ").append(guide.brand).append(":\n\n")
        guide.steps.forEachIndexed { i, step ->
            sb.append(i + 1).append(". ").append(step).append("\n\n")
        }
        sb.append(
            "Also: keep the phone plugged in overnight and on Wi-Fi. " +
                "If the bridge still stops, check that the persistent " +
                "\"WhatsApp bridge running\" notification is visible — if it is " +
                "gone, the system killed the app."
        )
        return sb.toString()
    }

    /** Full guide dialog with deep-link buttons (with fallbacks). */
    fun show(activity: Activity) {
        val scroll = ScrollView(activity).apply {
            val pad = activity.dp(20)
            setPadding(pad, pad / 2, pad, 0)
            addView(Ui.body(activity, stepsText(), 14f))
        }
        AlertDialog.Builder(activity)
            .setTitle("Battery & autostart guide")
            .setView(scroll)
            .setPositiveButton("Open autostart settings") { _, _ -> openAutostartSettings(activity) }
            .setNeutralButton("App info") { _, _ -> openAppInfo(activity) }
            .setNegativeButton("Close", null)
            .show()
    }

    /** Tries OEM autostart screens in order; falls back to App info. */
    fun openAutostartSettings(activity: Activity) {
        val guide = guideFor(Build.MANUFACTURER ?: "")
        for (component in guide.autostartComponents) {
            try {
                activity.startActivity(
                    Intent().setComponent(component)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
                return
            } catch (e: Exception) {
                // Screen missing/renamed on this ROM — try the next candidate.
            }
        }
        openAppInfo(activity)
    }

    fun openAppInfo(activity: Activity) {
        try {
            activity.startActivity(
                Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:${activity.packageName}")
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (e: Exception) {
            try {
                activity.startActivity(
                    Intent(Settings.ACTION_SETTINGS)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            } catch (ignored: Exception) {
                // Nothing sensible left to open.
            }
        }
    }
}
