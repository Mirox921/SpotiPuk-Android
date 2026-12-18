package com.project.puk.player

import android.content.Context
import com.project.puk.BuildConfig
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.TimeUnit

/** Optional installation statistics. Never authorizes or blocks caching. */
object SpotiPukDlAccess {
    // Kept for persisted queue/approval identities; downloads no longer call this service.
    const val ENDPOINT = "https://spotipuk.stream/v1/dl/"
    private val lock = Mutex()
    private val http = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .callTimeout(10, TimeUnit.SECONDS).build()

    suspend fun recordUsage(c: Context) = withContext(Dispatchers.IO) {
        lock.withLock {
            val prefs = c.getSharedPreferences("spotipuk_usage", Context.MODE_PRIVATE)
            val now = System.currentTimeMillis()
            if (now - prefs.getLong("last_success", 0) in 0 until 6 * 60 * 60_000L) return@withLock
            try {
                val id = prefs.getString("installation", null) ?: UUID.randomUUID().toString().also {
                    if (!prefs.edit().putString("installation", it).commit()) return@withLock
                }
                val data = JSONObject().put("installation", id).put("version", BuildConfig.VERSION_NAME)
                val call = http.newCall(Request.Builder().url(ENDPOINT + "v1/usage")
                    .post(data.toString().toRequestBody("application/json".toMediaType())).build())
                coroutineScope {
                    val cancel = launch(Dispatchers.Unconfined) { try { awaitCancellation() } finally { call.cancel() } }
                    try { call.execute().use { if (it.isSuccessful) prefs.edit().putLong("last_success", now).apply() } }
                    finally { cancel.cancel() }
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { currentCoroutineContext().ensureActive() /* Statistics are best effort. */ }
        }
    }
}
