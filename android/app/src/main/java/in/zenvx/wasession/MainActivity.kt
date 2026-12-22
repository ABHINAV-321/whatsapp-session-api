package `in`.zenvx.wasession

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.util.Log
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Executors
import java.security.MessageDigest
import java.security.SecureRandom
import android.util.Base64

/**
 * Single-activity UI, pure Kotlin Views (no Compose / no React Native —
 * deliberate deviation for CI reliability, see NOTES.md).
 *
 * Screens: Login, Home, Connect (QR + pairing code), Queue, Logs, Settings,
 * switched by a bottom segmented nav. Status is polled from the local Node
 * bridge (127.0.0.1:47831) every 3s while the activity is visible.
 *
 * This activity is the ONLY writer of the encrypted prefs and of
 * filesDir/bridge/config.json; the ":node" process reads files only.
 */
class MainActivity : AppCompatActivity() {

    private enum class Screen { LOGIN, HOME, CONNECT, QUEUE, LOGS, SETTINGS }

    private lateinit var prefs: Prefs
    private val executor = Executors.newCachedThreadPool()
    private val handler = Handler(Looper.getMainLooper())
    private var currentScreen: Screen = Screen.HOME
    private var polling = false

    private lateinit var contentFrame: FrameLayout
    private lateinit var navBar: LinearLayout
    private val screenViews = mutableMapOf<Screen, ScrollView>()
    private val navButtons = mutableMapOf<Screen, TextView>()

    // Login views (Google only; keys prefilled in BuildConfig)
    private lateinit var loginButton: Button
    private lateinit var loginStatusText: TextView

    // Home views
    private lateinit var heroStateText: TextView
    private lateinit var heroSubText: TextView
    private lateinit var pendingCountText: TextView
    private lateinit var sentCountText: TextView
    private lateinit var failedCountText: TextView
    private lateinit var nodeVersionText: TextView

    // Connect views
    private lateinit var qrImage: ImageView
    private lateinit var qrHintText: TextView
    private lateinit var pairPhoneInput: EditText
    private lateinit var pairCodeText: TextView
    private var lastQrString: String = ""

    // Queue / logs views
    private lateinit var queueContainer: LinearLayout
    private lateinit var queueStatusText: TextView
    private lateinit var logsText: TextView

    // Settings views
    private lateinit var delayMinInput: EditText
    private lateinit var delayMaxInput: EditText
    private lateinit var dailyCapInput: EditText
    private lateinit var maxAgeInput: EditText
    private lateinit var cooldownInput: EditText
    private lateinit var startOnBootSwitch: SwitchCompat

    private data class BridgeStatus(
        val label: String,
        val connected: Boolean,
        val phone: String,
        val qr: String,
        val pending: Int,
        val sent: Int,
        val failed: Int,
        val nodeVersion: String
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        if (prefs.supabaseUrl.isEmpty()) prefs.supabaseUrl = BuildConfig.SUPABASE_URL
        if (prefs.anonKey.isEmpty()) prefs.anonKey = BuildConfig.SUPABASE_ANON_KEY
        if (prefs.turnstileSiteKey.isEmpty()) prefs.turnstileSiteKey = BuildConfig.TURNSTILE_SITE_KEY
        if (prefs.turnstileHostname.isEmpty()) prefs.turnstileHostname = BuildConfig.TURNSTILE_HOSTNAME
        setContentView(buildShell())
        handleAuthIntent(intent)

        // A session saved before the allowlist existed (or for another
        // account) must not reach Home/the worker: drop it locally.
        if (prefs.accessToken.isNotEmpty() && !prefs.hasAllowedSession) {
            prefs.clearSession()
            BridgeFiles.deleteConfig(this)
            BridgeFiles.setBootEnabled(this, false)
            BridgeFiles.appendLog(this, "saved session cleared: account not allowlisted")
        }

        if (prefs.hasSession) {
            // Keep the file snapshot fresh for the ":node" process.
            BridgeFiles.writeConfig(this, prefs)
            BridgeFiles.setBootEnabled(this, prefs.startOnBoot)
            showScreen(Screen.HOME)
        } else {
            showScreen(Screen.LOGIN)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleAuthIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        if (prefs.hasSession) startPolling()
    }

    override fun onPause() {
        stopPolling()
        super.onPause()
    }

    override fun onDestroy() {
        executor.shutdownNow()
        super.onDestroy()
    }

    // ---- Shell / navigation ---------------------------------------------------

    private fun buildShell(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Ui.CREAM)
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(20), dp(20), dp(8))
            addView(Ui.title(this@MainActivity, "WA Bridge", 26f))
            addView(
                Ui.body(
                    this@MainActivity,
                    "WhatsApp sending bridge on this phone",
                    13f, Ui.MUTED
                )
            )
        }
        root.addView(header)

        contentFrame = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }
        root.addView(contentFrame)

        // Build every screen up front; switching is just visibility.
        addScreen(Screen.LOGIN, buildLoginScreen())
        addScreen(Screen.HOME, buildHomeScreen())
        addScreen(Screen.CONNECT, buildConnectScreen())
        addScreen(Screen.QUEUE, buildQueueScreen())
        addScreen(Screen.LOGS, buildLogsScreen())
        addScreen(Screen.SETTINGS, buildSettingsScreen())

        navBar = buildNavBar()
        root.addView(navBar)
        // Edge-to-edge (targetSdk 35): keep header below status bar and
        // bottom nav above navigation/gesture bar on every screen.
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            header.setPadding(dp(20), bars.top + dp(20), dp(20), dp(8))
            navBar.setPadding(dp(16), dp(8), dp(16), bars.bottom + dp(16))
            insets
        }
        return root
    }

    private fun addScreen(screen: Screen, content: LinearLayout) {
        val scroll = ScrollView(this).apply {
            setPadding(dp(16), dp(8), dp(16), dp(16))
            isFillViewport = true
            addView(
                content,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT
                )
            )
            visibility = View.GONE
        }
        screenViews[screen] = scroll
        contentFrame.addView(
            scroll,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
    }

    /** Bottom segmented nav: beige track, white active pill. */
    private fun buildNavBar(): LinearLayout {
        val outer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(16), dp(8), dp(16), dp(16))
            setBackgroundColor(Ui.CREAM)
        }
        val track = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = Ui.rounded(Ui.TRACK_BEIGE, 999, this@MainActivity)
            setPadding(dp(4), dp(4), dp(4), dp(4))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val tabs = listOf(
            Screen.HOME to "Home",
            Screen.CONNECT to "Connect",
            Screen.QUEUE to "Queue",
            Screen.LOGS to "Logs",
            Screen.SETTINGS to "Settings"
        )
        for ((screen, label) in tabs) {
            val tab = TextView(this).apply {
                text = label
                textSize = 13f
                gravity = Gravity.CENTER
                typeface = Ui.headingTypeface
                setPadding(dp(6), dp(10), dp(6), dp(10))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                setOnClickListener { showScreen(screen) }
            }
            navButtons[screen] = tab
            track.addView(tab)
        }
        outer.addView(track)
        return outer
    }

    private fun showScreen(screen: Screen) {
        currentScreen = screen
        for ((s, view) in screenViews) {
            view.visibility = if (s == screen) View.VISIBLE else View.GONE
        }
        navBar.visibility = if (screen == Screen.LOGIN) View.GONE else View.VISIBLE
        for ((s, tab) in navButtons) {
            if (s == screen) {
                tab.background = Ui.rounded(Ui.WHITE, 999, this)
                tab.setTextColor(Ui.INDIGO)
            } else {
                tab.background = null
                tab.setTextColor(Ui.MUTED)
            }
        }
        when (screen) {
            Screen.QUEUE -> refreshQueue()
            Screen.LOGS -> refreshLogs()
            Screen.SETTINGS -> fillSettings()
            Screen.HOME, Screen.CONNECT -> fetchStatus()
            Screen.LOGIN -> Unit
        }
    }

    // ---- Small helpers ----------------------------------------------------------

    private fun bg(block: () -> Unit) {
        executor.execute {
            try {
                block()
            } catch (t: Throwable) {
                Log.e(TAG, "Background work failed", t)
            }
        }
    }

    private fun ui(block: () -> Unit) = runOnUiThread(block)

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    private fun bridgeToken(): String =
        prefs.bridgeToken.ifEmpty { BridgeFiles.readBridgeToken(this) }

    private fun normalizeSupabaseUrl(raw: String): String {
        var url = raw.trim().trimEnd('/')
        if (url.isNotEmpty() && !url.startsWith("http://") && !url.startsWith("https://")) {
            url = "https://$url"
        }
        return url
    }

    /**
     * Runs a Supabase REST call on a background thread; on 401 it refreshes
     * the session once (updating prefs + config.json) and retries. Node owns
     * its own refresh from config.json, so we only refresh when we must, to
     * avoid fighting over refresh-token rotation.
     */
    private fun supabaseCall(
        block: (headers: Map<String, String>) -> Http.Result,
        onDone: (Http.Result) -> Unit
    ) {
        bg {
            var result = block(Http.supabaseHeaders(prefs))
            if (result.code == 401 && refreshSessionBlocking()) {
                result = block(Http.supabaseHeaders(prefs))
            }
            ui { onDone(result) }
        }
    }

    /** Blocking; call from a background thread only. */
    private fun refreshSessionBlocking(): Boolean {
        if (prefs.refreshToken.isEmpty() || !prefs.hasAllowedSession) return false
        val result = Http.postJson(
            "${prefs.supabaseUrl}/auth/v1/token?grant_type=refresh_token",
            JSONObject().put("refresh_token", prefs.refreshToken),
            mapOf("apikey" to prefs.anonKey)
        )
        val json = result.json() ?: return false
        val access = json.optString("access_token")
        val refresh = json.optString("refresh_token")
        if (!result.ok || access.isEmpty()) return false
        val refreshedEmail = json.optJSONObject("user")?.optString("email") ?: ""
        if (refreshedEmail.isNotEmpty() && !Prefs.isAllowedEmail(refreshedEmail)) {
            prefs.clearSession()
            BridgeFiles.deleteConfig(this)
            return false
        }
        prefs.saveTokens(access, refresh.ifEmpty { prefs.refreshToken })
        BridgeFiles.writeConfig(this, prefs)
        return true
    }

    // ---- Status polling -----------------------------------------------------------

    private val pollRunnable = object : Runnable {
        override fun run() {
            if (!polling) return
            fetchStatus()
            handler.postDelayed(this, 3_000)
        }
    }

    private fun startPolling() {
        if (polling) return
        polling = true
        handler.post(pollRunnable)
    }

    private fun stopPolling() {
        polling = false
        handler.removeCallbacks(pollRunnable)
    }

    private fun fetchStatus() {
        if (!prefs.hasSession) return
        bg {
            val result = Http.bridgeGet(bridgeToken(), "/status")
            val status = parseStatus(if (result.ok) result.json() else null)
            ui { applyStatus(status) }
        }
    }

    private fun parseStatus(json: JSONObject?): BridgeStatus {
        if (json == null) {
            return BridgeStatus("Offline", false, "", "", -1, -1, -1, "")
        }
        val state = firstNonBlank(
            json.optString("state"), json.optString("status"),
            json.optString("connection")
        ).lowercase()
        val qr = firstNonBlank(
            json.optString("qr"), json.optString("qrCode"), json.optString("qr_string")
        )
        val connected = json.optBoolean("connected", false) ||
            state == "connected" || state == "open" || state == "ready"
        val phone = firstNonBlank(
            json.optString("phone"), json.optString("number"),
            json.optString("linkedNumber"), json.optString("me")
        ).trimStart('+')
        val counts = json.optJSONObject("counts")
            ?: json.optJSONObject("queue")
            ?: json.optJSONObject("stats")
            ?: json
        val nodeVersion = firstNonBlank(
            json.optString("nodeVersion"), json.optString("node_version"),
            json.optJSONObject("runtime")?.optString("node") ?: ""
        )
        val label = when {
            connected -> "Connected"
            qr.isNotEmpty() || state.contains("qr") || state.contains("scan") -> "Scan QR"
            state.contains("connect") || state.contains("auth") ||
                state.contains("starting") || state.contains("pair") -> "Connecting"
            else -> "Offline"
        }
        return BridgeStatus(
            label = label,
            connected = connected,
            phone = phone,
            qr = qr,
            pending = counts.optInt("pending", -1),
            sent = counts.optInt("sent", -1),
            failed = counts.optInt("failed", -1),
            nodeVersion = nodeVersion
        )
    }

    private fun firstNonBlank(vararg values: String): String =
        values.firstOrNull { it.isNotBlank() }?.trim() ?: ""

    private fun applyStatus(status: BridgeStatus) {
        heroStateText.text = status.label
        heroSubText.text = when {
            status.connected && status.phone.isNotEmpty() ->
                "Linked number +${status.phone}"
            status.connected -> "WhatsApp is linked and sending"
            status.label == "Scan QR" -> "Open Connect and scan the QR with WhatsApp"
            status.label == "Connecting" -> "Bridge is starting, give it a few seconds"
            else -> "Bridge is not running. Tap Start bridge below." + BridgeFiles.readLog(this).lines().lastOrNull { it.isNotBlank() }?.let { "\nLast: $it" }.orEmpty()
        }
        pendingCountText.text = if (status.pending >= 0) status.pending.toString() else "–"
        sentCountText.text = if (status.sent >= 0) status.sent.toString() else "–"
        failedCountText.text = if (status.failed >= 0) status.failed.toString() else "–"
        nodeVersionText.text = if (status.nodeVersion.isNotEmpty()) {
            "Embedded Node runtime ${status.nodeVersion} · bridge on 127.0.0.1:${BridgeFiles.BRIDGE_PORT}"
        } else {
            "Embedded Node runtime · bridge on 127.0.0.1:${BridgeFiles.BRIDGE_PORT}"
        }

        // Connect screen QR (only re-render when it actually changed).
        if (status.qr != lastQrString) {
            lastQrString = status.qr
            if (status.qr.isNotEmpty()) {
                qrImage.setImageBitmap(renderQr(status.qr))
                qrImage.visibility = View.VISIBLE
                qrHintText.text =
                    "WhatsApp → Settings → Linked devices → Link a device, then scan."
            } else {
                qrImage.visibility = View.GONE
                qrHintText.text = if (status.connected) {
                    "Already linked${if (status.phone.isNotEmpty()) " as +${status.phone}" else ""}. " +
                        "Use Settings → Log out WhatsApp to link a different number."
                } else {
                    "No QR yet. Start the bridge on Home, then come back here."
                }
            }
        }
    }

    private fun renderQr(content: String): Bitmap? = try {
        val size = 720
        val hints = mapOf(EncodeHintType.MARGIN to 1)
        val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, size, size, hints)
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        for (x in 0 until size) {
            for (y in 0 until size) {
                bitmap.setPixel(x, y, if (matrix[x, y]) Ui.INDIGO else Color.WHITE)
            }
        }
        bitmap
    } catch (e: Exception) {
        Log.e(TAG, "QR render failed", e)
        null
    }

    // ---- Login screen -------------------------------------------------------------

    private fun buildLoginScreen(): LinearLayout {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val card = Ui.card(this)
        card.addView(Ui.title(this, "Sign in"))
        card.addView(Ui.body(this, "Sign in with Google. Only ${Prefs.ALLOWED_EMAIL} is allowed. Your WA Bridge project is already configured — no keys to enter. Session is stored encrypted on this phone only.", 13f, Ui.MUTED))
        loginStatusText = Ui.body(this, "", 12f, Ui.MUTED)
        card.addView(loginStatusText)
        loginButton = Ui.primaryButton(this, "Continue with Google") { startGoogleLogin() }
        card.addView(loginButton)
        root.addView(card)
        val warning = Ui.card(this)
        warning.addView(Ui.title(this, "Use a spare number", 17f, Ui.CORAL))
        warning.addView(Ui.body(this, "This bridge links WhatsApp as a companion device and sends automatically. WhatsApp can restrict or ban numbers that send bulk or automated messages. Link a spare number you can afford to lose — never your main number.", 13f))
        root.addView(warning)
        return root
    }

    private fun startGoogleLogin() {
        val verifierBytes = ByteArray(48).also { SecureRandom().nextBytes(it) }
        val verifier = Base64.encodeToString(verifierBytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        prefs.pkceVerifier = verifier
        val digest = MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII))
        val challenge = Base64.encodeToString(digest, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        val url = "${prefs.supabaseUrl}/auth/v1/authorize?provider=google" +
            "&redirect_to=" + Uri.encode("wabridge://auth-callback") +
            "&code_challenge=" + Uri.encode(challenge) +
            "&code_challenge_method=s256"
        loginStatusText.text = "Opening Google sign-in…"
        BridgeFiles.appendLog(this, "google login started")
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (e: Exception) {
            loginStatusText.text = "No browser found to open Google sign-in."
        }
    }

    private fun handleAuthIntent(intent: Intent?) {
        val data = intent?.data ?: return
        if (data.scheme != "wabridge" || data.host != "auth-callback") return
        val error = data.getQueryParameter("error_description") ?: data.getQueryParameter("error")
        if (!error.isNullOrEmpty()) {
            BridgeFiles.appendLog(this, "google login error: $error")
            toast("Google sign-in failed: $error")
            return
        }
        val code = data.getQueryParameter("code") ?: return
        val verifier = prefs.pkceVerifier
        if (verifier.isEmpty()) { toast("Sign-in expired, tap Continue with Google again."); return }
        toast("Finishing Google sign-in…")
        bg {
            val body = JSONObject().put("auth_code", code).put("code_verifier", verifier)
            val result = Http.postJson("${prefs.supabaseUrl}/auth/v1/token?grant_type=pkce", body, mapOf("apikey" to prefs.anonKey))
            val json = result.json()
            val access = json?.optString("access_token") ?: ""
            val refresh = json?.optString("refresh_token") ?: ""
            var email = json?.optJSONObject("user")?.optString("email") ?: ""
            if (result.ok && access.isNotEmpty() && email.isEmpty()) {
                val me = Http.get("${prefs.supabaseUrl}/auth/v1/user", mapOf("apikey" to prefs.anonKey, "Authorization" to "Bearer $access"))
                email = me.json()?.optString("email") ?: ""
            }
            // Allowlist: any other Google account is signed out on the
            // server too and never saved locally, so it cannot reach
            // Home, config.json, or the worker. Missing email = reject.
            if (result.ok && access.isNotEmpty() && !Prefs.isAllowedEmail(email)) {
                Http.postJson(
                    "${prefs.supabaseUrl}/auth/v1/logout",
                    JSONObject(),
                    mapOf("apikey" to prefs.anonKey, "Authorization" to "Bearer $access")
                )
                ui {
                    prefs.clearSession()
                    BridgeFiles.deleteConfig(this)
                    BridgeFiles.setBootEnabled(this, false)
                    BridgeFiles.appendLog(this, "google login rejected: account not allowlisted")
                    showScreen(Screen.LOGIN)
                    loginStatusText.text =
                        "This Google account is not allowed. Sign in with ${Prefs.ALLOWED_EMAIL}."
                    toast("Account not allowed")
                }
                return@bg
            }
            ui {
                if (result.ok && access.isNotEmpty()) {
                    prefs.pkceVerifier = ""
                    prefs.saveSession(prefs.supabaseUrl, prefs.anonKey, email, access, refresh)
                    BridgeFiles.writeConfig(this, prefs)
                    BridgeFiles.setBootEnabled(this, prefs.startOnBoot)
                    BridgeFiles.appendLog(this, "google login success")
                    showScreen(Screen.HOME)
                    startPolling()
                    if (!prefs.onboarded) showOnboarding()
                } else {
                    val msg = json?.optString("error_description")?.ifEmpty { json.optString("msg") } ?: "HTTP ${result.code}"
                    BridgeFiles.appendLog(this, "google token exchange failed: $msg")
                    toast("Google sign-in failed: $msg")
                    showScreen(Screen.LOGIN)
                }
            }
        }
    }

    // ---- Onboarding -----------------------------------------------------------------

    private fun showOnboarding() {
        val message = "Three things keep the bridge alive on this phone:\n\n" +
            "1. Allow notifications, so you can see the \"WhatsApp bridge " +
            "running\" status (Android requires it for the foreground service).\n\n" +
            "2. Allow WA Bridge to ignore battery optimizations.\n\n" +
            "3. Follow the battery & autostart guide for your phone brand — " +
            "OEM battery managers are the usual reason bridges die overnight."
        AlertDialog.Builder(this)
            .setTitle("Keep the bridge alive")
            .setMessage(message)
            .setPositiveButton("Allow notifications") { _, _ ->
                requestNotificationPermission()
                showOnboardingBatteryStep()
            }
            .setNeutralButton("Battery guide") { _, _ ->
                prefs.onboarded = true
                OemGuide.show(this)
            }
            .setNegativeButton("Later") { _, _ -> prefs.onboarded = true }
            .setOnCancelListener { prefs.onboarded = true }
            .show()
    }

    private fun showOnboardingBatteryStep() {
        AlertDialog.Builder(this)
            .setTitle("Battery optimization")
            .setMessage(
                "Next, allow WA Bridge to run without battery restrictions, " +
                    "then check the autostart guide for your phone."
            )
            .setPositiveButton("Allow unrestricted battery") { _, _ ->
                prefs.onboarded = true
                requestIgnoreBatteryOptimizations()
            }
            .setNeutralButton("Battery guide") { _, _ ->
                prefs.onboarded = true
                OemGuide.show(this)
            }
            .setNegativeButton("Done") { _, _ -> prefs.onboarded = true }
            .setOnCancelListener { prefs.onboarded = true }
            .show()
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIFICATIONS)
        } else {
            toast("Notifications are already allowed.")
        }
    }

    private fun requestIgnoreBatteryOptimizations() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        if (pm.isIgnoringBatteryOptimizations(packageName)) {
            toast("WA Bridge already ignores battery optimizations.")
            return
        }
        try {
            startActivity(
                Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:$packageName")
                )
            )
        } catch (e: Exception) {
            try {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (ignored: Exception) {
                OemGuide.openAppInfo(this)
            }
        }
    }

    // ---- Home screen ------------------------------------------------------------------

    private fun buildHomeScreen(): LinearLayout {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        val hero = Ui.heroCard(this)
        hero.addView(Ui.body(this, "WHATSAPP BRIDGE", 11f, Color.WHITE).apply {
            typeface = Ui.headingTypeface
            letterSpacing = 0.1f
        })
        heroStateText = Ui.title(this, "Offline", 32f, Color.WHITE)
        hero.addView(heroStateText)
        heroSubText = Ui.body(this, "Checking bridge status…", 14f, Color.WHITE)
        hero.addView(heroSubText)
        root.addView(hero)

        val countsCard = Ui.card(this)
        countsCard.addView(Ui.title(this, "Message queue", 17f))
        val countsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(12), 0, 0)
        }
        pendingCountText = addCountCell(countsRow, "Pending", Ui.INDIGO)
        sentCountText = addCountCell(countsRow, "Sent", Ui.SUCCESS)
        failedCountText = addCountCell(countsRow, "Failed", Ui.DANGER)
        countsCard.addView(countsRow)
        root.addView(countsCard)

        val controlCard = Ui.card(this)
        controlCard.addView(Ui.title(this, "Bridge service", 17f))
        controlCard.addView(
            Ui.body(
                this,
                "The bridge runs as a foreground service with a persistent " +
                    "notification. Keep this phone plugged in and on Wi-Fi.",
                13f, Ui.MUTED
            )
        )
        controlCard.addView(Ui.primaryButton(this, "Start bridge") { startBridge() })
        controlCard.addView(Ui.secondaryButton(this, "Stop bridge") { confirmStopBridge() })
        nodeVersionText = Ui.body(this, "", 12f, Ui.MUTED).apply {
            setPadding(0, dp(14), 0, 0)
        }
        controlCard.addView(nodeVersionText)
        root.addView(controlCard)
        return root
    }

    private fun addCountCell(row: LinearLayout, label: String, color: Int): TextView {
        val cell = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val value = Ui.title(this, "–", 26f, color).apply { gravity = Gravity.CENTER }
        val caption = Ui.body(this, label, 12f, Ui.MUTED).apply { gravity = Gravity.CENTER }
        cell.addView(value)
        cell.addView(caption)
        row.addView(cell)
        return value
    }

    private fun startBridge() {
        if (!prefs.hasSession) {
            showScreen(Screen.LOGIN)
            return
        }
        requestNotificationPermission()
        BridgeFiles.writeConfig(this, prefs)
        WABridgeService.start(this)
        BridgeFiles.appendLog(this, "start tapped")
        toast("Starting bridge…")
        handler.postDelayed({ fetchStatus() }, 1_500)
    }

    private fun confirmStopBridge() {
        AlertDialog.Builder(this)
            .setTitle("Stop the bridge?")
            .setMessage(
                "Queued messages will not be sent until you start the bridge " +
                    "again. Your WhatsApp link stays saved on this phone."
            )
            .setPositiveButton("Stop bridge") { _, _ ->
                WABridgeService.stop(this)
                toast("Bridge stopped.")
                handler.postDelayed({ fetchStatus() }, 1_500)
            }
            .setNegativeButton("Keep running", null)
            .show()
    }

    // ---- Connect screen -----------------------------------------------------------------

    private fun buildConnectScreen(): LinearLayout {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        val qrCard = Ui.card(this)
        qrCard.addView(Ui.title(this, "Link WhatsApp", 19f))
        qrHintText = Ui.body(
            this,
            "Start the bridge on Home, then scan the QR code here.",
            13f, Ui.MUTED
        )
        qrCard.addView(qrHintText)
        qrImage = ImageView(this).apply {
            visibility = View.GONE
            adjustViewBounds = true
            contentDescription = "WhatsApp linking QR code"
            layoutParams = LinearLayout.LayoutParams(dp(260), dp(260)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                setMargins(0, dp(16), 0, dp(4))
            }
        }
        qrCard.addView(qrImage)
        qrCard.addView(Ui.secondaryButton(this, "Refresh QR") { fetchStatus() })
        root.addView(qrCard)

        val pairCard = Ui.card(this)
        pairCard.addView(Ui.title(this, "Link with phone number", 17f))
        pairCard.addView(
            Ui.body(
                this,
                "No second screen for the QR? Enter the spare number (with " +
                    "country code, digits only) and enter the pairing code in " +
                    "WhatsApp → Linked devices → Link with phone number instead.",
                13f, Ui.MUTED
            )
        )
        pairCard.addView(Ui.label(this, "Phone number"))
        pairPhoneInput = Ui.input(this, "919876543210", InputType.TYPE_CLASS_PHONE)
        pairCard.addView(pairPhoneInput)
        pairCard.addView(Ui.primaryButton(this, "Get pairing code") { requestPairingCode() })
        pairCodeText = Ui.title(this, "", 34f, Ui.CORAL).apply {
            gravity = Gravity.CENTER
            letterSpacing = 0.15f
            setPadding(0, dp(16), 0, 0)
        }
        pairCard.addView(pairCodeText)
        root.addView(pairCard)
        return root
    }

    private fun requestPairingCode() {
        val phone = pairPhoneInput.text.toString().filter { it.isDigit() }
        if (phone.length < 10) {
            toast("Enter the full number with country code, digits only.")
            return
        }
        pairCodeText.text = "…"
        bg {
            val result = Http.bridgePost(
                bridgeToken(), "/pair",
                JSONObject().put("phoneNumber", phone).put("phone", phone)
            )
            ui {
                val json = result.json()
                val code = firstNonBlank(
                    json?.optString("pairingCode") ?: "",
                    json?.optString("code") ?: "",
                    json?.optString("pairing_code") ?: ""
                )
                when {
                    result.ok && code.isNotEmpty() -> pairCodeText.text = code
                    result.code == -1 -> {
                        pairCodeText.text = ""
                        toast("Bridge is not running. Start it on Home first.")
                    }
                    else -> {
                        pairCodeText.text = ""
                        toast(
                            "Pairing failed: " +
                                (json?.optString("error")?.ifEmpty { null }
                                    ?: "HTTP ${result.code}")
                        )
                    }
                }
            }
        }
    }

    // ---- Queue screen ---------------------------------------------------------------------

    private fun buildQueueScreen(): LinearLayout {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        val headerCard = Ui.card(this)
        headerCard.addView(Ui.title(this, "Scheduled messages", 19f))
        queueStatusText = Ui.body(this, "Latest 50 from Supabase.", 13f, Ui.MUTED)
        headerCard.addView(queueStatusText)
        headerCard.addView(Ui.primaryButton(this, "Add message") { showAddMessageDialog() })
        headerCard.addView(Ui.secondaryButton(this, "Refresh") { refreshQueue() })
        root.addView(headerCard)

        queueContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(queueContainer)
        return root
    }

    private fun refreshQueue() {
        if (!prefs.hasSession) return
        queueStatusText.text = "Loading…"
        supabaseCall(
            { headers ->
                Http.get(
                    "${prefs.supabaseUrl}/rest/v1/scheduled_messages" +
                        "?select=*&order=created_at.desc&limit=50",
                    headers
                )
            }
        ) { result ->
            if (!result.ok) {
                queueStatusText.text =
                    "Could not load queue (HTTP ${result.code}). Pull Refresh to retry."
                return@supabaseCall
            }
            val rows = try {
                JSONArray(result.body)
            } catch (e: Exception) {
                JSONArray()
            }
            queueStatusText.text =
                if (rows.length() == 0) "No messages yet. Add one above."
                else "Latest ${rows.length()} message(s) from Supabase."
            queueContainer.removeAllViews()
            for (i in 0 until rows.length()) {
                val row = rows.optJSONObject(i) ?: continue
                queueContainer.addView(buildQueueRow(row))
            }
        }
    }

    private fun buildQueueRow(row: JSONObject): View {
        val id = row.optString("id")
        val phone = firstNonBlank(
            row.optString("phone_number"), row.optString("to_number"),
            row.optString("recipient"), row.optString("phone"),
            row.optString("to")
        )
        val message = firstNonBlank(
            row.optString("message"), row.optString("text"), row.optString("body")
        )
        val sendAt = firstNonBlank(
            row.optString("send_at"), row.optString("scheduled_at"),
            row.optString("created_at")
        )
        val status = row.optString("status", "pending").lowercase()
        val error = row.optString("error")

        val card = Ui.card(this)
        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        topRow.addView(Ui.title(this, if (phone.isNotEmpty()) "+${phone.trimStart('+')}" else "Unknown", 16f).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        topRow.addView(Ui.chip(this, status.replaceFirstChar { it.uppercase() }, statusColor(status)))
        card.addView(topRow)

        if (message.isNotEmpty()) {
            card.addView(Ui.body(this, message, 14f).apply { setPadding(0, dp(8), 0, 0) })
        }
        if (sendAt.isNotEmpty()) {
            card.addView(
                Ui.body(this, "Send at: ${formatTimestamp(sendAt)}", 12f, Ui.MUTED)
                    .apply { setPadding(0, dp(6), 0, 0) }
            )
        }
        if (error.isNotEmpty() && status == "failed") {
            card.addView(
                Ui.body(this, "Error: $error", 12f, Ui.DANGER)
                    .apply { setPadding(0, dp(6), 0, 0) }
            )
        }

        if (id.isNotEmpty() && (status == "pending" || status == "failed")) {
            val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            if (status == "pending") {
                actions.addView(Ui.smallButton(this, "Cancel", Ui.DANGER) {
                    patchMessage(id, JSONObject().put("status", "cancelled"), "Message cancelled.")
                })
            }
            if (status == "failed") {
                actions.addView(Ui.smallButton(this, "Retry", Ui.INDIGO) {
                    patchMessage(
                        id,
                        JSONObject().put("status", "pending").put("attempts", 0),
                        "Message queued again."
                    )
                })
            }
            card.addView(actions)
        }
        return card
    }

    private fun statusColor(status: String): Int = when (status) {
        "sent" -> Ui.SUCCESS
        "failed" -> Ui.DANGER
        "cancelled", "canceled" -> Ui.MUTED
        "sending", "processing" -> Ui.WARNING
        else -> Ui.INDIGO // pending and anything unknown
    }

    private fun patchMessage(id: String, patch: JSONObject, successMessage: String) {
        supabaseCall(
            { headers ->
                Http.patchJson(
                    "${prefs.supabaseUrl}/rest/v1/scheduled_messages?id=eq.$id",
                    patch,
                    headers + ("Prefer" to "return=minimal")
                )
            }
        ) { result ->
            if (result.ok) {
                toast(successMessage)
                refreshQueue()
            } else {
                toast("Update failed (HTTP ${result.code}).")
            }
        }
    }

    private fun showAddMessageDialog() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
        }
        container.addView(Ui.label(this, "Phone number (country code, digits only)"))
        val phoneInput = Ui.input(this, "919876543210", InputType.TYPE_CLASS_PHONE)
        container.addView(phoneInput)
        container.addView(Ui.label(this, "Message"))
        val messageInput = Ui.input(
            this, "Message text",
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE,
            singleLine = false
        ).apply { minLines = 3 }
        container.addView(messageInput)
        container.addView(Ui.label(this, "Send in how many minutes? (0 = now)"))
        val delayInput = Ui.input(this, "0", InputType.TYPE_CLASS_NUMBER)
        delayInput.setText("0")
        container.addView(delayInput)

        AlertDialog.Builder(this)
            .setTitle("Add message")
            .setView(container)
            .setPositiveButton("Queue message") { _, _ ->
                val phone = phoneInput.text.toString().filter { it.isDigit() }
                val message = messageInput.text.toString().trim()
                val delayMinutes = delayInput.text.toString().toIntOrNull() ?: 0
                if (phone.length < 10 || message.isEmpty()) {
                    toast("Enter a full number with country code and a message.")
                    return@setPositiveButton
                }
                insertMessage(phone, message, delayMinutes.coerceAtLeast(0))
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun insertMessage(phone: String, message: String, delayMinutes: Int) {
        val sendAt = isoUtc(Date(System.currentTimeMillis() + delayMinutes * 60_000L))
        val body = JSONObject()
            .put("to_number", phone)
            .put("body", message)
            .put("send_at", sendAt)
            .put("status", "pending")
            .put("attempts", 0)
        supabaseCall(
            { headers ->
                Http.postJson(
                    "${prefs.supabaseUrl}/rest/v1/scheduled_messages",
                    body,
                    headers + ("Prefer" to "return=minimal")
                )
            }
        ) { result ->
            if (result.ok) {
                toast(if (delayMinutes == 0) "Message queued." else "Message queued for +$delayMinutes min.")
                refreshQueue()
                // Nudge the bridge so a due-now message goes out promptly.
                bg { Http.bridgePost(bridgeToken(), "/process-now") }
            } else {
                toast("Could not queue message (HTTP ${result.code}).")
            }
        }
    }

    private fun isoUtc(date: Date): String {
        val format = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
        format.timeZone = TimeZone.getTimeZone("UTC")
        return format.format(date)
    }

    /** Best-effort pretty print of an ISO timestamp; falls back to raw text. */
    private fun formatTimestamp(raw: String): String {
        val patterns = listOf(
            "yyyy-MM-dd'T'HH:mm:ss.SSSXXX",
            "yyyy-MM-dd'T'HH:mm:ssXXX",
            "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'",
            "yyyy-MM-dd'T'HH:mm:ss'Z'"
        )
        for (pattern in patterns) {
            try {
                val parser = SimpleDateFormat(pattern, Locale.US)
                if (pattern.endsWith("'Z'")) parser.timeZone = TimeZone.getTimeZone("UTC")
                val date = parser.parse(raw) ?: continue
                return SimpleDateFormat("d MMM, h:mm a", Locale.getDefault()).format(date)
            } catch (e: Exception) {
                // Try the next pattern.
            }
        }
        return raw
    }

    // ---- Logs screen -----------------------------------------------------------------------

    private fun buildLogsScreen(): LinearLayout {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val card = Ui.card(this)
        card.addView(Ui.title(this, "Bridge logs", 19f))
        card.addView(
            Ui.body(
                this,
                "Recent log lines from the Node bridge on this phone.",
                13f, Ui.MUTED
            )
        )
        logsText = TextView(this).apply {
            text = "No logs loaded yet."
            textSize = 12f
            setTextColor(Ui.INDIGO)
            typeface = Ui.monoTypeface
            setTextIsSelectable(true)
            setPadding(0, dp(14), 0, 0)
        }
        card.addView(logsText)
        card.addView(Ui.secondaryButton(this, "Refresh logs") { refreshLogs() })
        card.addView(Ui.secondaryButton(this, "Copy logs") { copyLogs() })
        root.addView(card)
        return root
    }

    private fun refreshLogs() {
        if (!prefs.hasSession) return
        bg {
            val result = Http.bridgeGet(bridgeToken(), "/logs")
            val persisted = BridgeFiles.readLog(this)
            val text = when {
                result.code == -1 ->
                    "Bridge is not running — last saved logs:\n\n" +
                        persisted.ifEmpty { "(no saved logs yet — tap Start bridge on Home)" }
                !result.ok -> "Could not load live logs (HTTP ${result.code}). Saved logs:\n\n$persisted"
                else -> parseLogs(result) + "\n\n--- saved ---\n" + persisted
            }
            ui { logsText.text = text }
        }
    }

    private fun parseLogs(result: Http.Result): String {
        val json = result.json()
        if (json != null) {
            val array = json.optJSONArray("logs") ?: json.optJSONArray("lines")
            if (array != null) {
                if (array.length() == 0) return "No log lines yet."
                val sb = StringBuilder()
                for (i in 0 until array.length()) {
                    val entry = array.opt(i)
                    when (entry) {
                        is JSONObject -> sb.append(
                            firstNonBlank(
                                entry.optString("message"), entry.optString("msg"),
                                entry.optString("line"), entry.toString()
                            )
                        )
                        else -> sb.append(entry?.toString() ?: "")
                    }
                    if (i < array.length() - 1) sb.append('\n')
                }
                return sb.toString()
            }
            val text = firstNonBlank(json.optString("logs"), json.optString("text"))
            if (text.isNotEmpty()) return text
        }
        return result.body.ifBlank { "No log lines yet." }
    }

    private fun copyLogs() {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("WA Bridge logs", logsText.text))
        toast("Logs copied.")
    }

    // ---- Settings screen ----------------------------------------------------------------------

    private fun buildSettingsScreen(): LinearLayout {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        val sending = Ui.card(this)
        sending.addView(Ui.title(this, "Sending pace", 17f))
        sending.addView(
            Ui.body(
                this,
                "Slower is safer for the linked number. Changes apply after " +
                    "you restart the bridge (Stop, then Start on Home).",
                13f, Ui.MUTED
            )
        )
        sending.addView(Ui.label(this, "Minimum delay between messages (seconds)"))
        delayMinInput = Ui.input(this, "2", InputType.TYPE_CLASS_NUMBER)
        sending.addView(delayMinInput)
        sending.addView(Ui.label(this, "Maximum delay between messages (seconds)"))
        delayMaxInput = Ui.input(this, "6", InputType.TYPE_CLASS_NUMBER)
        sending.addView(delayMaxInput)
        sending.addView(Ui.label(this, "Daily message cap"))
        dailyCapInput = Ui.input(this, "100", InputType.TYPE_CLASS_NUMBER)
        sending.addView(dailyCapInput)
        sending.addView(Ui.label(this, "Drop messages older than (hours)"))
        maxAgeInput = Ui.input(this, "24", InputType.TYPE_CLASS_NUMBER)
        sending.addView(maxAgeInput)
        sending.addView(Ui.label(this, "Per-recipient cooldown (seconds)"))
        cooldownInput = Ui.input(this, "3600", InputType.TYPE_CLASS_NUMBER)
        sending.addView(cooldownInput)
        sending.addView(Ui.primaryButton(this, "Save sending settings") { saveSettings() })
        root.addView(sending)

        val device = Ui.card(this)
        device.addView(Ui.title(this, "This phone", 17f))
        val bootRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, 0)
        }
        bootRow.addView(
            Ui.body(this, "Start bridge on boot", 15f).apply {
                layoutParams = LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
                )
            }
        )
        startOnBootSwitch = SwitchCompat(this).apply {
            setOnCheckedChangeListener { _, isChecked ->
                prefs.startOnBoot = isChecked
                BridgeFiles.setBootEnabled(this@MainActivity, isChecked)
                BridgeFiles.writeConfig(this@MainActivity, prefs)
            }
        }
        bootRow.addView(startOnBootSwitch)
        device.addView(bootRow)
        device.addView(Ui.secondaryButton(this, "Battery & autostart guide") { OemGuide.show(this) })
        device.addView(
            Ui.secondaryButton(this, "Ignore battery optimizations") {
                requestIgnoreBatteryOptimizations()
            }
        )
        device.addView(
            Ui.secondaryButton(this, "Allow notifications") { requestNotificationPermission() }
        )
        root.addView(device)

        val account = Ui.card(this)
        account.addView(Ui.title(this, "Account", 17f))
        account.addView(
            Ui.body(
                this,
                "Logging out WhatsApp unlinks the number from this phone. " +
                    "Signing out also stops the bridge and removes the saved " +
                    "session from this phone.",
                13f, Ui.MUTED
            )
        )
        account.addView(Ui.secondaryButton(this, "Log out WhatsApp") { confirmLogoutWhatsApp() })
        account.addView(Ui.secondaryButton(this, "Sign out") { confirmSignOut() })
        root.addView(account)
        return root
    }

    private fun fillSettings() {
        delayMinInput.setText(prefs.delayMinSec.toString())
        delayMaxInput.setText(prefs.delayMaxSec.toString())
        dailyCapInput.setText(prefs.dailyCap.toString())
        maxAgeInput.setText(prefs.maxAgeHours.toString())
        cooldownInput.setText(prefs.perRecipientCooldownSec.toString())
        // Set without firing the listener's config rewrite more than needed;
        // the listener is idempotent, so this is safe.
        startOnBootSwitch.isChecked = prefs.startOnBoot
    }

    private fun saveSettings() {
        val delayMin = delayMinInput.text.toString().toIntOrNull()
        val delayMax = delayMaxInput.text.toString().toIntOrNull()
        val dailyCap = dailyCapInput.text.toString().toIntOrNull()
        val maxAge = maxAgeInput.text.toString().toIntOrNull()
        val cooldown = cooldownInput.text.toString().toIntOrNull()
        if (delayMin == null || delayMax == null || dailyCap == null ||
            maxAge == null || cooldown == null
        ) {
            toast("All sending settings must be whole numbers.")
            return
        }
        if (delayMin < 0 || delayMax < delayMin) {
            toast("Maximum delay must be at least the minimum delay.")
            return
        }
        if (dailyCap <= 0 || maxAge <= 0 || cooldown < 0) {
            toast("Daily cap and max age must be above zero; cooldown cannot be negative.")
            return
        }
        prefs.delayMinSec = delayMin
        prefs.delayMaxSec = delayMax
        prefs.dailyCap = dailyCap
        prefs.maxAgeHours = maxAge
        prefs.perRecipientCooldownSec = cooldown
        BridgeFiles.writeConfig(this, prefs)
        toast("Saved. Restart the bridge (Stop, then Start) to apply.")
    }

    private fun confirmLogoutWhatsApp() {
        AlertDialog.Builder(this)
            .setTitle("Log out WhatsApp?")
            .setMessage(
                "This unlinks the WhatsApp number from this phone. You will " +
                    "need to scan a QR code or enter a pairing code again to " +
                    "resume sending."
            )
            .setPositiveButton("Log out WhatsApp") { _, _ ->
                bg {
                    val result = Http.bridgePost(bridgeToken(), "/logout")
                    ui {
                        toast(
                            when {
                                result.ok -> "WhatsApp logged out. Link again on Connect."
                                result.code == -1 -> "Bridge is not running; nothing to log out."
                                else -> "Logout failed (HTTP ${result.code})."
                            }
                        )
                        lastQrString = ""
                        fetchStatus()
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun confirmSignOut() {
        AlertDialog.Builder(this)
            .setTitle("Sign out?")
            .setMessage(
                "The bridge will stop and the saved session will be removed " +
                    "from this phone. Queued messages stay in Supabase."
            )
            .setPositiveButton("Sign out") { _, _ -> signOut() }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun signOut() {
        stopPolling()
        WABridgeService.stop(this)
        prefs.clearSession()
        // Remove the token snapshot the ":node" process reads, and don't
        // auto-start on boot while signed out.
        BridgeFiles.deleteConfig(this)
        BridgeFiles.setBootEnabled(this, false)
        lastQrString = ""
        showScreen(Screen.LOGIN)
        toast("Signed out.")
    }

    companion object {
        private const val TAG = "MainActivity"
        private const val REQ_NOTIFICATIONS = 1001
    }
}
