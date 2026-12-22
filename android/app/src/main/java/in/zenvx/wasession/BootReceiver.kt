package `in`.zenvx.wasession

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Starts the bridge after reboot / app update, if the user enabled
 * "Start on boot" and a session exists.
 *
 * Reads only plain files ([BridgeFiles]) — never EncryptedSharedPreferences,
 * which is not multi-process safe and may not even be unlockable before the
 * user first unlocks the device.
 *
 * Manifest (other part): exported=true, intent-filter with
 * BOOT_COMPLETED and MY_PACKAGE_REPLACED.
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != Intent.ACTION_MY_PACKAGE_REPLACED &&
            action != "android.intent.action.QUICKBOOT_POWERON"
        ) {
            return
        }
        if (!BridgeFiles.isBootEnabled(context)) {
            Log.i(TAG, "Start-on-boot disabled, not starting bridge")
            return
        }
        if (!BridgeFiles.hasConfig(context)) {
            Log.i(TAG, "No saved session, not starting bridge on boot")
            return
        }
        // A reboot is a fresh start: clear any manual-stop flag from before
        // the reboot, since the user explicitly opted into start-on-boot.
        Log.i(TAG, "Starting WhatsApp bridge after $action")
        WABridgeService.start(context)
    }

    companion object {
        private const val TAG = "BootReceiver"
    }
}
