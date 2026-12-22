package `in`.zenvx.wasession

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Tiny synchronous OkHttp wrapper. Every call here BLOCKS, so callers must
 * run them on a background thread (MainActivity uses an executor,
 * WABridgeService a scheduled executor).
 */
object Http {

    private val JSON = "application/json; charset=utf-8".toMediaType()

    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .build()

    data class Result(val code: Int, val body: String) {
        val ok: Boolean get() = code in 200..299
        fun json(): JSONObject? = try {
            if (body.isBlank()) null else JSONObject(body)
        } catch (e: Exception) {
            null
        }
    }

    private fun execute(request: Request): Result = try {
        client.newCall(request).execute().use { resp ->
            Result(resp.code, resp.body?.string() ?: "")
        }
    } catch (e: Exception) {
        // Network failure / connection refused (Node not up yet) -> code -1.
        Result(-1, e.message ?: e.javaClass.simpleName)
    }

    fun get(url: String, headers: Map<String, String> = emptyMap()): Result {
        val b = Request.Builder().url(url).get()
        headers.forEach { (k, v) -> b.header(k, v) }
        return execute(b.build())
    }

    fun postJson(url: String, json: JSONObject, headers: Map<String, String> = emptyMap()): Result {
        val b = Request.Builder().url(url).post(json.toString().toRequestBody(JSON))
        headers.forEach { (k, v) -> b.header(k, v) }
        return execute(b.build())
    }

    fun patchJson(url: String, json: JSONObject, headers: Map<String, String> = emptyMap()): Result {
        val b = Request.Builder().url(url).patch(json.toString().toRequestBody(JSON))
        headers.forEach { (k, v) -> b.header(k, v) }
        return execute(b.build())
    }

    // ---- Local Node bridge (127.0.0.1:47831) --------------------------------

    private fun bridgeHeaders(token: String): Map<String, String> =
        if (token.isEmpty()) emptyMap() else mapOf("x-bridge-token" to token)

    fun bridgeGet(token: String, path: String): Result =
        get(BridgeFiles.LOCAL_BASE_URL + path, bridgeHeaders(token))

    fun bridgePost(token: String, path: String, json: JSONObject = JSONObject()): Result =
        postJson(BridgeFiles.LOCAL_BASE_URL + path, json, bridgeHeaders(token))

    // ---- Supabase -------------------------------------------------------------

    fun supabaseHeaders(prefs: Prefs): Map<String, String> = mapOf(
        "apikey" to prefs.anonKey,
        "Authorization" to "Bearer ${prefs.accessToken}"
    )
}
