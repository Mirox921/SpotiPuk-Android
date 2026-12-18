package com.project.puk.core

import com.project.puk.core.Lang

import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import com.project.puk.BuildConfig
import android.content.pm.PackageManager
import androidx.core.content.FileProvider
import com.project.puk.player.DownloadDiagnostics
import kotlinx.coroutines.*
import java.io.File
import java.security.MessageDigest

/**
 * App self-update against the static version-check JSON on spotipuk.stream
 * (site/app/latest.json → served at /v1/app/latest). Parse/compare are pure
 * and unit-tested; the UI dialog lives in ui/AppUpdateUi.kt.
 */
object AppUpdater {

    private const val TAG = "AppUpdate"

    const val UPDATE_MANIFEST_URL = "https://spotipuk.stream/v1/app/latest"
    const val HISTORY_MANIFEST_URL = "https://spotipuk.stream/v1/app/history"

    data class Info(
        val versionCode: Int,
        val versionName: String,
        val url: String,
        val sha256: String?,
        private val notesRu: List<String>,
        private val notesEn: List<String>?,
    ) {
        val notes: List<String> get() = if (Lang.current == Lang.Code.RU) notesRu else notesEn ?: notesRu
    }

    data class HistoryEntry(
        val versionName: String,
        val versionCode: Int,
        private val dateRu: String,
        private val dateEn: String,
        private val notesRu: List<String>,
        private val notesEn: List<String>?,
    ) {
        val date: String get() = if (Lang.current == Lang.Code.RU) dateRu else dateEn.ifBlank { dateRu }
        val notes: List<String> get() = if (Lang.current == Lang.Code.RU) notesRu else notesEn ?: notesRu
    }

    sealed interface CheckResult {
        data class Newer(val info: Info) : CheckResult
        data object UpToDate : CheckResult
        data class Failed(val messageKey: Lang.Key) : CheckResult {
            val message: String get() = Lang.t(messageKey)
        }
    }

    /** Select a compatible artifact before handing the URL and checksum to DownloadManager. */
    fun parse(text: String, supportedAbis: List<String> = emptyList()): Info? = runCatching {
        val o = org.json.JSONObject(text)
        val code = o.optInt("versionCode", 0)
        if (code <= 0 || o.optString("packageName") != ApkUpdatePolicy.PACKAGE) return null
        val apk = if (o.has("apks")) {
            val abi = listOf("arm64-v8a", "armeabi-v7a").firstOrNull { it in supportedAbis } ?: return null
            o.getJSONObject("apks").getJSONObject(abi)
        } else {
            o
        }
        val url = apk.optString("url").trim()
        val sha256 = apk.optString("sha256").trim()
        if (!ApkUpdatePolicy.trustedUrl(url) || !ApkUpdatePolicy.validHash(sha256)) return null
        Info(
            versionCode = code,
            versionName = o.optString("versionName", "").ifBlank { "…" },
            url = url,
            sha256 = sha256,
            notesRu = o.notes("changelog").orEmpty(),
            notesEn = o.notes("changelogEn"),
        )
    }.getOrNull()

    private fun org.json.JSONObject.notes(key: String): List<String>? = optJSONArray(key)?.let { entries ->
        List(entries.length()) { entries.optString(it, "") }.filter(String::isNotBlank)
    }

    fun isNewer(info: Info?, currentVersionCode: Int): Boolean =
        info != null && info.versionCode > currentVersionCode

    /** Network check; never throws — network/parse failures are a Failed result. */
    suspend fun check(context: Context): CheckResult {
        // Compare against the INSTALLED version, not the running binary: right
        // after an in-app update the old process still reports the old
        // BuildConfig, which would re-offer the same update forever.
        val installed = runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).versionCode
        }.getOrDefault(BuildConfig.VERSION_CODE)
        val response = runCatching { Net.get(UPDATE_MANIFEST_URL, tag = TAG) }.getOrNull()
            ?: return CheckResult.Failed(Lang.Key.UPDATES_SERVER_UNAVAILABLE)
        if (!response.ok) return CheckResult.Failed(Lang.Key.UPDATES_SERVER_UNAVAILABLE)
        val info = parse(response.body, Build.SUPPORTED_ABIS.toList())
            ?: return CheckResult.Failed(Lang.Key.UPDATES_BAD_RESPONSE)
        return if (isNewer(info, installed)) {
            CheckResult.Newer(info)
        } else {
            CheckResult.UpToDate
        }
    }

    /**
     * Update history for the in-app «Обновления» screen. The manifest carries
     * RU notes plus EN notes (notesEn) — non-RU locales read the EN variant
     * when present. Never throws; failures render as an empty history.
     */
    suspend fun history(): List<HistoryEntry> {
        val response = runCatching { Net.get(HISTORY_MANIFEST_URL, tag = TAG) }.getOrNull() ?: return emptyList()
        if (!response.ok) return emptyList()
        return runCatching {
            val arr = org.json.JSONObject(response.body).optJSONArray("releases") ?: return emptyList()
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    add(
                        HistoryEntry(
                            versionName = o.optString("versionName", ""),
                            versionCode = o.optInt("versionCode", 0),
                            dateRu = o.optString("date"),
                            dateEn = o.optString("dateEn"),
                            notesRu = o.notes("notes").orEmpty(),
                            notesEn = o.notes("notesEn"),
                        ),
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    /**
     * Enqueues the APK into DownloadManager (visible in the notification
     * shade) and returns its id. Installation is offered on completion —
     * see ui/AppUpdateUi.kt.
     */
    fun enqueueDownload(context: Context, info: Info): Long {
        require(ApkUpdatePolicy.trustedUrl(info.url) && ApkUpdatePolicy.validHash(info.sha256))
        val manager = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        val fileName = "SpotiPuk-vc${info.versionCode}.apk"
        val request = DownloadManager.Request(Uri.parse(info.url))
            .setTitle("SpotiPuk ${info.versionName}")
            .setDescription(Lang.t(Lang.Key.UPDATE_DOWNLOAD_DESC))
            .setMimeType("application/vnd.android.package-archive")
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName)
        val id = manager.enqueue(request)
        check(context.getSharedPreferences("app_update", Context.MODE_PRIVATE).edit().putLong("id",id)
            .putString("expected", org.json.JSONObject().put("packageName",ApkUpdatePolicy.PACKAGE)
                .put("versionCode",info.versionCode).put("url",info.url).put("sha256",info.sha256).toString()).commit())
        return id
    }

    data class DownloadState(val status: Int, val bytes: Long, val total: Long)

    /** Live DownloadManager state for the progress UI; null when the row is gone. */
    fun downloadState(context: Context, id: Long): DownloadState? = runCatching {
        val manager = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        manager.query(DownloadManager.Query().setFilterById(id)).use { cursor ->
            if (!cursor.moveToFirst()) return null
            DownloadState(
                status = cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS)),
                bytes = cursor.getLong(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR)),
                total = cursor.getLong(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES)),
            )
        }
    }.getOrNull()

    /**
     * Fires the system package installer for a finished download.
     * Requires REQUEST_INSTALL_PACKAGES (declared in the manifest); Android
     * asks the user to allow installs from this app on first use.
     */
    fun pendingDownload(context: Context): Long? {
        val prefs = context.getSharedPreferences("app_update",Context.MODE_PRIVATE)
        val expected = parse(prefs.getString("expected", "").orEmpty()) ?: return null
        if (expected.versionCode <= BuildConfig.VERSION_CODE) { clearDownload(context); return null }
        return prefs.getLong("id", -1).takeIf { it > 0 }
    }
    fun clearDownload(context: Context) {
        context.getSharedPreferences("app_update",Context.MODE_PRIVATE).edit().clear().apply()
    }
    /** A private copy prevents a downloaded file being changed between verification and installation. */
    suspend fun openInstaller(context: Context, downloadId: Long): Lang.Key? {
        var rejection: Lang.Key? = null
        val file = try { withContext(Dispatchers.IO) {
            val prefs = context.getSharedPreferences("app_update",Context.MODE_PRIVATE)
            val expected = parse(prefs.getString("expected", "").orEmpty())
            if (expected == null || prefs.getLong("id",-1) != downloadId) return@withContext null
            val manager = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
            if (downloadState(context,downloadId)?.status != DownloadManager.STATUS_SUCCESSFUL) return@withContext null
            val uri = manager.getUriForDownloadedFile(downloadId) ?: return@withContext null
            val dir = File(context.cacheDir,"updates").apply { check(isDirectory || mkdirs()) }
            val temp = File(dir,"candidate.part")
            try {
                val job = currentCoroutineContext()
                val hash = context.contentResolver.openInputStream(uri)!!.use { input ->
                    temp.outputStream().use { out ->
                        ApkUpdatePolicy.copyHash(input,out) {job.ensureActive()}.also {out.fd.sync()}
                    }
                }
                if (!hash.equals(expected.sha256,ignoreCase=true)) {
                    rejection = Lang.Key.UPDATE_CHECKSUM_FAILED
                    return@withContext null
                }
                val pm = context.packageManager
                val flags = PackageManager.GET_SIGNING_CERTIFICATES
                val installed = pm.getPackageInfo(context.packageName,flags)
                val archive = pm.getPackageArchiveInfo(temp.absolutePath,flags)
                    ?: run { rejection = Lang.Key.UPDATE_INVALID_APK; return@withContext null }
                fun descriptor(p: android.content.pm.PackageInfo) = ApkUpdatePolicy.Package(p.packageName,p.longVersionCode,
                    p.signingInfo?.apkContentsSigners.orEmpty().map { signature ->
                        MessageDigest.getInstance("SHA-256").digest(signature.toByteArray()).joinToString("") {"%02x".format(it)}
                    }.toSet())
                rejection = ApkUpdatePolicy.packageError(expected.versionCode,descriptor(installed),descriptor(archive))
                if (rejection != null) return@withContext null
                val verified = File(dir,"verified.apk")
                check(temp.renameTo(verified))
                verified
            } finally { temp.delete() }
        } } catch(e: CancellationException) {throw e}
        catch(_: Exception) { null }
        if (file == null) {
            val error = rejection ?: Lang.Key.UPDATE_INVALID_APK
            DownloadDiagnostics.record(context,DownloadDiagnostics.Event.UPDATE_REJECTED,error)
            return error
        }
        val uri = FileProvider.getUriForFile(context,"${context.packageName}.files",file)
        return try {
            withContext(Dispatchers.Main) {
                context.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri,"application/vnd.android.package-archive")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK))
            }
            DownloadDiagnostics.record(context,DownloadDiagnostics.Event.UPDATE_VERIFIED)
            null
        } catch(e: CancellationException) {throw e}
        catch(_: Exception) {Lang.Key.UPDATES_OPEN_ERROR}
    }
}
