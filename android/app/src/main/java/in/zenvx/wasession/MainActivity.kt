package in.zenvx.wasession

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.util.Log
import android.view.View
import android.widget.*
import androidx.activity.OnPermissionsRequired
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.zxing.MultiFormatWriter
import com.google.zxing.common.BitMatrix
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import javax.crypto.SecretKey

// Request codes
private const val REQUEST_CODE_WRITE_STORAGE = 1
private const val REQUEST_CODE_IGNORE_BATTERY = 2

class MainActivity : AppCompatActivity() {

    // UI References
    private var etSupabaseUrl: EditText? = null
    private var etSupabaseAnon: EditText? = null
    private var etEmail: EditText? = null
    private var etPassword: EditText? = null
    private var ivQrCode: ImageView? = null
    private var tvStatus: TextView? = null
    private var tvPhoneNumber: TextView? = null
    private var pbProgress: ProgressBar? = null
    private var btnStart: Button? = null
    private var btnStop: Button? = null
    private var btnLogout: Button? = null
    private var tvLog: TextView? = null
    private var cbStartOnBoot: CheckBox? = null

    // Internal state
    private var nodeProcess: Process? = null
    private var nodeOutputThread: Thread? = null
    private val nodeWorkerThread: Thread = Thread() { /* started/stopped via intents */ }
    private val logLines = mutableListOf<String>()
    private val maxLogLines = 200
    private val nodeCommandChannel = "http://127.0.0.1:9876" // default port

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        // Initialize UI views
        etSupabaseUrl = findViewById(R.id.et_supabase_url)
        etSupabaseAnon = findViewById(R.id.et_supabase_anon)
        etEmail = findViewById(R.id.et_email)
        etPassword = findViewById(R.id.et_password)
        ivQrCode = findViewById(R.id.iv_qr_code)
        tvStatus = findViewById(R.id.tv_status)
        tvPhoneNumber = findViewById(R.id.tv_phone_number)
        pbProgress = findViewById(R.id.pb_progress)
        btnStart = findViewById(R.id.btn_start)
        btnStop = findViewById(R.id.btn_stop)
        btnLogout = findViewById(R.id.btn_logout)
        tvLog = findViewById(R.id.tv_log)
        cbStartOnBoot = findViewById(R.id.cb_start_on_boot)

        // Setup click listeners
        btnStart?.setOnClickListener { startNodeWorker() }
        btnStop?.setOnClickListener { stopNodeWorker() }
        btnLogout?.setOnClickListener { logoutAndRestart() }

        // Request critical permissions at runtime
        requestPermissions(
            arrayOf(Manifest.permission.WAKE_LOCK, Manifest.permission.POST_NOTIFICATIONS),
            1001
        )

        // Initial UI state: show login form, hide worker controls
        toggleLoginFormVisibility(true)
    }

    private fun toggleLoginFormVisibility(visible: Boolean) {
        val gone = visible ? View.GONE : View.VISIBLE
        // Show login fields and Login button, hide worker controls
        findViewById<View>(R.id.login_form).visibility = if (visible) View.VISIBLE else View.GONE
        findViewById<View>(R.id.worker_controls).visibility = if (visible) View.GONE else View.VISIBLE
        pbProgress?.isVisible = !visible
        tvStatus?.text = if (visible) "Ready" else "Connecting..."
    }

    private fun startNodeWorker() {
        val supabaseUrl = etSupabaseUrl?.text?.trim()
        val supabaseAnon = etSupabaseAnon?.text?.trim()
        val email = etEmail?.text?.trim()
        val password = etPassword?.text?.trim()

        if (supabaseUrl.isNullOrEmpty() || supabaseAnon.isNullOrEmpty() || email.isNullOrEmpty() || password.isNullOrEmpty()) {
            showToast("All fields are required")
            return
        }

        // Store Supabase config in encrypted prefs
        storeSupabaseConfig(supabaseUrl, supabaseAnon)

        // Disable UI during startup
        toggleLoginFormVisibility(false)
        pbProgress?.isVisible = true

        // Launch Node.js process via nodejs-mobile
        val builder = ProcessBuilder()
        builder.directory(filesDir)
        builder.command(
            "node",
            "--check", // simple syntax check first
            "main.js" // will be assets-pulled on first real run
        )
        nodeProcess = builder.start()

        // Read output streams
        val inputStream = nodeProcess?.errorStream.bufferedReader()
        // ... (handle output, but for Phase 0 we just verify the process starts)

        // For now, simulate successful startup after a delay
        // In full impl, we'd wait for the Node process to signal readiness via the HTTP channel
        Handler(Looper.getMainLooper()).postDelayed({
            // Simulate Node readiness
            tvStatus?.text = "Node ready (simulated)"
            tvPhoneNumber?.text = "--"
            toggleLoginFormVisibility(false)
            pbProgress?.isVisible = false
            showToast("Node process started (simulated - Phase 0)")
        }, 2000)
    }

    private fun storeSupabaseConfig(url: String, anon: String) {
        try {
            val masterKey = MasterKey(this, MasterKey.AES256_GCM_SPEC)
            val prefs = EncryptedSharedPreferences.create(
                this,
                "wasession_prefs",
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
            prefs.edit()
                .putString("supabase_url", url)
                .putString("supabase_anon", anon)
                .apply()
        } catch (e: GeneralSecurityException | IOException) {
            e.printStackTrace()
        }
    }

    private fun logoutAndRestart() {
        // Clear stored tokens
        try {
            val masterKey = MasterKey(this, MasterKey.AES256_GCM_SPEC)
            val prefs = EncryptedSharedPreferences.create(
                this,
                "wasession_prefs",
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
            prefs.edit().clear().apply()
        } catch (e: GeneralSecurityException | IOException) {
            e.printStackTrace()
        }
        // Reset UI to login state
        toggleLoginFormVisibility(true)
        tvStatus?.text = "Ready"
        tvPhoneNumber?.text = "--"
        showToast("Logged out. Please re-pair QR.")
    }

    private fun showToast(msg: String) {
        runOnUiThread { Toast.makeText(this, msg, Toast.LENGTH_SHORT).show() }
    }

    // --- QR Code Generation ---
    private fun generateQRCode(text: String): Bitmap {
        try {
            val writer = MultiFormatWriter()
            val hints: Map<Enum<*>?, *> = mapOf(
                /* hints if needed */
            )
            val bitMatrix: BitMatrix = writer.encode(text, com.google.zxing.BarcodeFormat.QR_CODE, 512, 512, hints)
            val width = bitMatrix.getWidth()
            val height = bitMatrix.getHeight()
            val bitmap = android.graphics.Bitmap.createBitmap(width, height, android.graphics.Bitmap.Config.ARGB_8888)
            for (x in 0 until width) {
                for (y in 0 until height) {
                    bitmap.setPixel(x, y, if (bitMatrix.get(x, y)) android.graphics.Color.BLACK else android.graphics.Color.WHITE)
                }
            }
            return bitmap
        } catch (e: Exception) {
            e.printStackTrace()
            return android.graphics.Bitmap.createBitmap(1, 1, android.graphics.Bitmap.Config.ARGB_8888)
        }
    }

    // Permissions result handling
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 1001) {
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                // Wake lock / POST_NOTIFICATIONS granted
            } else {
                showToast("Critical permissions denied. Some features may not work.")
            }
        }
    }
}