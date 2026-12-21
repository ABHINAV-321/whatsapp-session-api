package in.zenvx.wasession

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat

class WABridgeService : Service() {

    private var nodeProcess: Process? = null
    private var notificationId = 1001
    private var wakeLock: PowerManager.WakeLock? = null
    private var isRunning = false

    override fun onCreate() {
        super.onCreate()
        Log.d("WABridgeService", "Service created")
    }

    override fun onStartCommand(intent: Intent, flags: Int, startId: Int): Int {
        if (!isRunning) {
            startNodeProcess()
            isRunning = true
            startForegroundNotification()
            // Acquire partial wake lock to keep CPU alive while service runs
            val pm = getSystemService(PowerService) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "WA_WakeLock")
            wakeLock?.apply { acquire() }
        }
        return START_STICKY // Re-create service if killed by system
    }

    private fun startNodeProcess() {
        try {
            val builder = ProcessBuilder()
            builder.directory(filesDir)
            // In full implementation, the Node.js bundle is already assets-pulled
            // Here we just start node with a placeholder script for Phase 0
            builder.command("node", "main.js") 
            nodeProcess = builder.start()

            // Thread to read Node output and forward to Kotlin via intent (simplified)
            val readerThread = Thread {
                val input = java.io.BufferedReader(java.io.InputStreamReader(nodeProcess!!.inputStream))
                var line: String?
                while ((line = input.readLine()) != null) {
                    Log.d("WABridgeNodeOutput", line)
                    // In full impl: forward relevant lines to Kotlin via resultReceiver or sticky intent
                }
            }
            readerThread.start()
        } catch (e: IOException) {
            e.printStackTrace()
            stopSelf()
        }
    }

    private fun startForegroundNotification() {
        val notificationIntent = Intent(this, MainActivity::class.java)
        notificationIntent.setFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val pendingIntent = PendingIntent.getActivity(
            this, 0, notificationIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(this, "wa_session_channel")
            .setContentTitle("WhatsApp Session Bridge")
            .setContentText("Status: initializing... persistent notification active")
            .setSmallIcon(android.R.drawable.ic_popup_reminder)
            .setContentIntent(pendingIntent)
            .setTicker("WhatsApp Bridge running")
            .setOngoing(true) // Ongoing notification cannot be swiped away
            .build()

        startForeground(notificationId, notification)
    }

    override fun onDestroy() {
        super.onDestroy()
        isRunning = false
        wakeLock?.apply { if (isAttached) release() }
        nodeProcess?.destroyForExit()
        nodeProcess = null
        stopForeground(notificationId, true)
        Log.d("WABridgeService", "Service destroyed")
    }

    override fun onIBinder: IBBinder? = null
}