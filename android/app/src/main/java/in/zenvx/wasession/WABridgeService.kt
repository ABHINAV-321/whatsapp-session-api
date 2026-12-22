package `in`.zenvx.wasession

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.system.exitProcess

/**
 * Foreground service that hosts the embedded Node.js WhatsApp bridge.
 *
 * Runs in the ":node" process (declared in the manifest by the manifest part:
 * android:process=":node", android:foregroundServiceType="dataSync").
 * Keeping Node in its own process means:
 *  - a Node crash/restart never kills the UI, and
 *  - the watchdog can restart Node by restarting this whole process
 *    (Node can only be started once per process).
 *
 * This process must NEVER open EncryptedSharedPreferences (not multi-process
 * safe). Everything it needs is in plain files written by the main process —
 * see [BridgeFiles].
 */
class WABridgeService : Service() {

    private val nodeStarted = AtomicBoolean(false)
    private val stopping = AtomicBoolean(false)
    private var wakeLock: PowerManager.WakeLock? = null
    private var poller: ScheduledExecutorService? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var lastProcessNowMs: Long = 0L

    @Volatile
    private var statusText: String = "Starting…"

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        // Must be called within ~5s of startForegroundService(), for every
        // action including STOP, or Android kills us with an FGS timeout.
        BridgeFiles.appendLog(this, "service onCreate")
        startForegroundCompat(buildNotification(statusText))
        acquireWakeLock()
        registerConnectivityCallback()
        startStatusPolling()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            handleStop()
            return START_NOT_STICKY
        }
        if (BridgeFiles.isStopFlagSet(this)) {
            // User stopped us; only an explicit Start (which clears the flag)
            // or a boot with start-on-boot enabled should bring us back.
            BridgeFiles.appendLog(this, "start blocked: stop flag set")
            Log.i(TAG, "Stop flag set, not starting Node")
            stopSelf()
            return START_NOT_STICKY
        }
        if (!BridgeFiles.hasConfig(this)) {
            updateNotification("Sign in in the app to start the bridge")
            BridgeFiles.appendLog(this, "start blocked: no config/session — sign in first")
            Log.w(TAG, "No config.json / session yet, not starting Node")
            stopSelf()
            return START_NOT_STICKY
        }
        startNodeOnce()
        return START_STICKY
    }

    // ---- Node lifecycle -----------------------------------------------------

    private fun startNodeOnce() {
        if (!nodeStarted.compareAndSet(false, true)) return
        val startedAt = SystemClock.elapsedRealtime()
        Thread({
            var exitCode = -1
            try {
                val projectDir = extractNodeProjectIfNeeded()
                val mainJs = File(projectDir, "main.js")
                val config = BridgeFiles.configFile(this)
                updateNotification("Starting WhatsApp bridge…")
                BridgeFiles.appendLog(this, "extracted worker, starting Node (loadError=${NodeBridge.loadError})")
                Log.i(TAG, "Starting Node: ${mainJs.absolutePath} ${config.absolutePath}")
                exitCode = NodeBridge.start(
                    arrayOf("node", mainJs.absolutePath, config.absolutePath)
                )
                BridgeFiles.appendLog(this, "Node exited code=$exitCode")
                Log.w(TAG, "Node exited with code $exitCode")
            } catch (t: Throwable) {
                BridgeFiles.appendLog(this, "Node thread failed: ${t.javaClass.simpleName}: ${t.message}")
                Log.e(TAG, "Node thread failed", t)
            }
            onNodeExited(exitCode, SystemClock.elapsedRealtime() - startedAt)
        }, "node-main").apply {
            isDaemon = false
            start()
        }
    }

    /**
     * Watchdog: Node returning means it crashed or was killed. Unless the
     * user pressed Stop, schedule a fresh start of this service and exit the
     * ":node" process (Node cannot be re-started in-process).
     */
    private fun onNodeExited(exitCode: Int, uptimeMs: Long) {
        if (stopping.get() || BridgeFiles.isStopFlagSet(this)) {
            Log.i(TAG, "Node exited after user stop, not restarting")
            stopSelf()
            return
        }
        // Back off harder if Node dies immediately (bad config, native crash)
        // so we don't spin in a tight restart loop draining the battery.
        val delayMs = if (uptimeMs > 60_000) 5_000L else 30_000L
        Log.w(TAG, "Scheduling bridge restart in ${delayMs}ms (exit=$exitCode, uptime=${uptimeMs}ms)")
        updateNotification("Bridge stopped, restarting…")
        scheduleRestart(delayMs)
        // Give the alarm a moment to register, then kill this process so the
        // next start gets a clean Node runtime.
        Thread.sleep(500)
        exitProcess(0)
    }

    private fun scheduleRestart(delayMs: Long) {
        val intent = Intent(this, WABridgeService::class.java).setAction(ACTION_START)
        val pending = PendingIntent.getForegroundService(
            this,
            REQUEST_RESTART,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val alarm = getSystemService(Context.ALARM_SERVICE) as AlarmManager
        // setAndAllowWhileIdle (inexact) avoids needing SCHEDULE_EXACT_ALARM;
        // a few seconds of slop on a crash restart is fine.
        alarm.setAndAllowWhileIdle(
            AlarmManager.ELAPSED_REALTIME_WAKEUP,
            SystemClock.elapsedRealtime() + delayMs,
            pending
        )
    }

    private fun handleStop() {
        if (!stopping.compareAndSet(false, true)) return
        BridgeFiles.setStopFlag(this)
        updateNotification("Stopping WhatsApp bridge…")
        // Best effort: let Node close the WhatsApp socket cleanly. The
        // process exit below is what actually guarantees Node stops.
        Thread({
            try {
                Http.bridgePost(BridgeFiles.readBridgeToken(this), "/stop")
            } catch (e: Exception) {
                Log.w(TAG, "Shutdown call failed (Node may already be down)", e)
            }
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            // Kill the ":node" process so the blocked Node thread dies too.
            // Safe only because the manifest puts this service in ":node".
            exitProcess(0)
        }, "bridge-stop").start()
    }

    // ---- Asset extraction -----------------------------------------------------

    /**
     * Extracts assets/nodejs-project to filesDir/nodejs-project when the
     * version marker changed. Marker = app versionCode + optional
     * assets/nodejs-project/version.txt content, so shipping a new APK (or
     * bumping version.txt) refreshes the JS. WhatsApp auth state lives under
     * filesDir/bridge/, never in the project dir, so wiping it is safe.
     */
    private fun extractNodeProjectIfNeeded(): File {
        val destDir = File(filesDir, "nodejs-project")
        val markerFile = File(destDir, ".extracted-version")
        val assetVersion = try {
            assets.open("$ASSET_PROJECT_DIR/version.txt")
                .bufferedReader().use { it.readText().trim() }
        } catch (e: Exception) {
            ""
        }
        val appVersion = try {
            @Suppress("DEPRECATION")
            packageManager.getPackageInfo(packageName, 0).versionCode.toString()
        } catch (e: Exception) {
            "0"
        }
        val wanted = "$appVersion:$assetVersion"
        val current = if (markerFile.exists()) markerFile.readText().trim() else ""
        if (current == wanted && File(destDir, "main.js").exists()) {
            return destDir
        }
        BridgeFiles.appendLog(this, "extracting worker assets $current -> $wanted")
        Log.i(TAG, "Extracting nodejs-project ($current -> $wanted)")
        destDir.deleteRecursively()
        destDir.mkdirs()
        copyAssetDir(ASSET_PROJECT_DIR, destDir)
        markerFile.writeText(wanted)
        return destDir
    }

    private fun copyAssetDir(assetPath: String, destDir: File) {
        val children = assets.list(assetPath) ?: emptyArray()
        if (children.isEmpty()) {
            // Leaf: a file (or an empty dir, which assets can't represent well).
            try {
                assets.open(assetPath).use { input ->
                    destDir.outputStream().use { output -> input.copyTo(output) }
                }
            } catch (e: Exception) {
                destDir.mkdirs()
            }
            return
        }
        destDir.mkdirs()
        for (child in children) {
            copyAssetDir("$assetPath/$child", File(destDir, child))
        }
    }

    // ---- Status polling / notification ---------------------------------------

    private fun startStatusPolling() {
        val exec = Executors.newSingleThreadScheduledExecutor()
        poller = exec
        exec.scheduleWithFixedDelay({
            try {
                pollStatusOnce()
            } catch (t: Throwable) {
                Log.w(TAG, "Status poll failed", t)
            }
        }, 2, 10, TimeUnit.SECONDS)
    }

    private fun pollStatusOnce() {
        val token = BridgeFiles.readBridgeToken(this)
        val result = Http.bridgeGet(token, "/status")
        val text = if (result.ok) {
            describeStatus(result.json())
        } else {
            "WhatsApp bridge starting…"
        }
        if (text != statusText) {
            statusText = text
            updateNotification(text)
        }
    }

    private fun describeStatus(json: JSONObject?): String {
        if (json == null) return "WhatsApp bridge running"
        val connected = json.optBoolean("connected", false) ||
            json.optString("state").equals("connected", true) ||
            json.optString("status").equals("connected", true)
        val phone = firstNonBlank(
            json.optString("phone"), json.optString("number"),
            json.optString("linkedNumber"), json.optString("me")
        )
        val counts = json.optJSONObject("counts") ?: json.optJSONObject("queue") ?: json
        val pending = counts.optInt("pending", -1)
        return when {
            connected && phone.isNotEmpty() ->
                "Connected as +$phone" + if (pending > 0) " · $pending pending" else ""
            connected -> "Connected to WhatsApp"
            json.optString("qr").isNotEmpty() -> "Scan the QR code in the app to link WhatsApp"
            else -> "Connecting to WhatsApp…"
        }
    }

    private fun firstNonBlank(vararg values: String): String =
        values.firstOrNull { it.isNotBlank() }?.trim()?.trimStart('+') ?: ""

    // ---- Connectivity ----------------------------------------------------------

    private fun registerConnectivityCallback() {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                // Network came back: nudge Node to reconnect / flush the queue
                // now instead of waiting for its next poll tick.
                val now = SystemClock.elapsedRealtime()
                if (now - lastProcessNowMs < 5_000) return
                lastProcessNowMs = now
                Thread({
                    try {
                        Http.bridgePost(BridgeFiles.readBridgeToken(this@WABridgeService), "/process-now")
                    } catch (e: Exception) {
                        Log.w(TAG, "process-now nudge failed", e)
                    }
                }, "process-now").start()
            }
        }
        networkCallback = callback
        try {
            cm.registerDefaultNetworkCallback(callback)
        } catch (e: Exception) {
            Log.w(TAG, "Could not register connectivity callback", e)
        }
    }

    // ---- Wake lock / notification plumbing --------------------------------------

    private fun acquireWakeLock() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "WABridge:node").apply {
            setReferenceCounted(false)
            // Long timeout as a safety net; re-acquired on every service start.
            // The FGS + OEM autostart/battery exemptions do the real work of
            // keeping us alive; this just stops CPU sleep between messages.
            acquire(12 * 60 * 60 * 1000L)
        }
    }

    private fun createNotificationChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            "WhatsApp bridge",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Shows while the WhatsApp bridge is running"
            setShowBadge(false)
        }
        nm.createNotificationChannel(channel)
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            REQUEST_OPEN,
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this,
            REQUEST_STOP,
            Intent(this, WABridgeService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_bridge)
            .setContentTitle("WhatsApp bridge running")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(0, "Stop", stopIntent)
            .build()
    }

    private fun updateNotification(text: String) {
        statusText = text
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, buildNotification(text))
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    override fun onDestroy() {
        poller?.shutdownNow()
        networkCallback?.let { cb ->
            try {
                val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
                cm.unregisterNetworkCallback(cb)
            } catch (e: Exception) {
                // Already unregistered.
            }
        }
        wakeLock?.let { if (it.isHeld) it.release() }
        super.onDestroy()
    }

    companion object {
        private const val TAG = "WABridgeService"
        private const val CHANNEL_ID = "wa_bridge"
        private const val NOTIFICATION_ID = 47831
        private const val REQUEST_OPEN = 1
        private const val REQUEST_STOP = 2
        private const val REQUEST_RESTART = 3
        private const val ASSET_PROJECT_DIR = "nodejs-project"

        const val ACTION_START = "in.zenvx.wasession.action.START_BRIDGE"
        const val ACTION_STOP = "in.zenvx.wasession.action.STOP_BRIDGE"

        /** Start (or nudge) the bridge. Call from the main process / receiver. */
        fun start(context: Context) {
            BridgeFiles.clearStopFlag(context)
            val intent = Intent(context, WABridgeService::class.java).setAction(ACTION_START)
            androidx.core.content.ContextCompat.startForegroundService(context, intent)
        }

        /** Stop the bridge and keep it stopped (sets the stop flag). */
        fun stop(context: Context) {
            BridgeFiles.setStopFlag(context)
            val intent = Intent(context, WABridgeService::class.java).setAction(ACTION_STOP)
            // startForegroundService (not startService): the service always
            // calls startForeground() in onCreate, even on the stop path.
            androidx.core.content.ContextCompat.startForegroundService(context, intent)
        }
    }
}
