package com.project.puk.player

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.PowerManager
import android.os.StatFs
import androidx.core.content.FileProvider
import com.project.puk.BuildConfig
import com.project.puk.core.Lang
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Opt-in report made from typed counters/codes, never logcat, exception text or credentials. */
internal object DownloadDiagnostics {
    enum class Event { WORK_STARTED, WORK_STOPPED, WORK_RETRY, WAIT_NETWORK, DOWNLOAD_DONE, DOWNLOAD_FAILED, SOURCE_FAILURE, UPDATE_VERIFIED, UPDATE_REJECTED }
    private val details = (Lang.Key.entries.map { it.name } + LocalDlFailurePolicy.Kind.entries.map { it.name }).toSet()
    @Synchronized fun record(c: Context, event: Event, detail: Enum<*>? = null) {
        runCatching {
            val prefs = c.getSharedPreferences("download_diagnostics", Context.MODE_PRIVATE)
            val old = runCatching { JSONArray(prefs.getString("events", "[]")) }.getOrDefault(JSONArray())
            val rows = JSONArray()
            for (i in maxOf(0, old.length() - 39) until old.length()) old.optJSONObject(i)?.let { rows.put(it) }
            rows.put(JSONObject().put("minute", System.currentTimeMillis() / 60000).put("event", event.name)
                .put("code", detail?.name?.takeIf { it in details }))
            prefs.edit().putString("events", rows.toString()).apply()
        }
    }
    data class Snapshot(val versionCode: Int, val sdk: Int, val language: String, val network: String,
        val powerSave: Boolean, val batteryUnrestricted: Boolean, val cachedTracks: Int, val cachedBytes: Long,
        val freeBytes: Long, val limitMb: Int, val pending: Int, val failures: Map<Lang.Key, Int>)

    fun render(s: Snapshot, history: String): String {
        val events = JSONArray()
        val raw = runCatching { JSONArray(history) }.getOrDefault(JSONArray())
        for (i in maxOf(0, raw.length() - 40) until raw.length()) raw.optJSONObject(i)?.let { row ->
            val event = Event.entries.firstOrNull { it.name == row.optString("event") } ?: return@let
            val code = row.optString("code").takeIf { it in details }
            events.put(JSONObject().put("minute", row.optLong("minute").coerceAtLeast(0)).put("event", event.name).put("code", code))
        }
        return JSONObject().put("schema", 1).put("versionCode", s.versionCode).put("androidSdk", s.sdk)
            .put("language", s.language.takeIf { it in Lang.Code.entries.map { c -> c.code } } ?: "unknown")
            .put("engine", BundledDlEngine.VERSION).put("network", s.network.takeIf { it in setOf("wifi", "cellular", "other", "offline") } ?: "unknown")
            .put("powerSave", s.powerSave).put("batteryUnrestricted", s.batteryUnrestricted)
            .put("cache", JSONObject().put("tracks", s.cachedTracks).put("bytes", s.cachedBytes).put("limitMb", s.limitMb).put("freeBytes", s.freeBytes))
            .put("queue", JSONObject().put("pending", s.pending).put("failures", JSONObject(s.failures.mapKeys { it.key.name })))
            .put("events", events).toString(2)
    }
    suspend fun share(c: Context) {
        val file = withContext(Dispatchers.IO) {
            val manager = c.getSystemService(ConnectivityManager::class.java)
            val caps = manager.getNetworkCapabilities(manager.activeNetwork)
            val network = when {
                caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) != true -> "offline"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
                else -> "other"
            }
            val power = c.getSystemService(PowerManager::class.java)
            val saved = SpotiDlCache.saved(c)
            val failures = SpotiDlCache.failures.value.mapNotNull { f -> Lang.Key.entries.firstOrNull { it.name == f.key } }.groupingBy { it }.eachCount()
            val snapshot = Snapshot(BuildConfig.VERSION_CODE, Build.VERSION.SDK_INT, Lang.current.code, network,
                power.isPowerSaveMode, power.isIgnoringBatteryOptimizations(c.packageName), saved.size, saved.sumOf { it.size },
                StatFs(c.filesDir.absolutePath).availableBytes, SpotiDlCache.limitMb(c), SpotiDlCache.queuedCount.value, failures)
            val history = c.getSharedPreferences("download_diagnostics", Context.MODE_PRIVATE).getString("events", "[]").orEmpty()
            val dir = File(c.cacheDir, "diagnostics").apply { check(isDirectory || mkdirs()) }
            File(dir, "spotipuk-diagnostics.json").apply { writeText(render(snapshot, history)) }
        }
        val uri = FileProvider.getUriForFile(c, "${c.packageName}.files", file)
        withContext(Dispatchers.Main) {
            c.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("application/json")
                .putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), Lang.t(Lang.Key.CACHE_DIAGNOSTICS)))
        }
    }
}
