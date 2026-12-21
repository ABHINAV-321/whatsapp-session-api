package in.zenvx.wasession

import android.app.Application
import android.content.Context
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKeyGenerator
import java.io.IOException
import java.security.GeneralSecurityException

class MainApplication : Application() {

    companion object {
        const val PREFS_NAME = "wasession_prefs"
        // Key names for stored values
        const val KEY_SUPABASE_URL = "supabase_url"
        const val KEY_SUPABASE_ANON = "supabase_anon"
        const val KEY_ACCESS_TOKEN = "access_token"
        const val KEY_REFRESH_TOKEN = "refresh_token"
        const val KEY_USER_ID = "user_id"
        const val KEY_TOKEN_EXPIRES_AT = "token_expires_at"
        const val KEY_START_ON_BOOT = "start_on_boot"
    }

    override fun onCreate() {
        super.onCreate()
        // Ensure encrypted preferences are initialized
        try {
            val masterKey = MasterKey(
                this,
                MasterKey.AES256_GCM_SPEC
            )
            val prefs = EncryptedSharedPreferences.create(
                this,
                PREFS_NAME,
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
            // Store a flag indicating the app has been initialized
            prefs.edit().putBoolean("initialized", true).apply()
        } catch (e: GeneralSecurityException | IOException) {
            // Master key generation can fail on very old devices; log and continue
            e.printStackTrace()
        }
    }
}