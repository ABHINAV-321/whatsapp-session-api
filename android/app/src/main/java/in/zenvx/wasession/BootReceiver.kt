package in.zenvx.wasession

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == "android.intent.action.BOOT_COMPLETED") {
            Log.d("BootReceiver", "Boot completed - checking if service should start")

            // Check if user has enabled "start on boot" in preferences
            // For Phase 0: default is OFF (user must opt-in via UI)
            // In full impl: read from EncryptedSharedPreferences

            // If enabled, start the service
            val startServiceIntent = Intent(context, WABridgeService::class.java)
            context.startForegroundService(startServiceIntent)
        }
    }
}