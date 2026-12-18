package com.project.puk.player

import android.content.Context
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.os.StatFs
import android.util.Log
import com.project.puk.BuildConfig
import com.project.puk.R
import com.project.puk.core.Lang
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import com.yausername.ffmpeg.FFmpeg
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit

/** Audio traffic and conversion stay on the device. No Google account or VPS audio proxy. */
internal object SpotiPukLocalDl {
    data class Track(val name: String, val artists: List<String>, val album: String, val cover: String, val durationMs: Long)
    data class Result(val audio: File, val cover: ByteArray?, val durationMs: Long, val source: JSONObject)
    class Problem(val key: Lang.Key, val retryable: Boolean = false) : IOException() { override val message get() = Lang.t(key) }
    private val initLock = Mutex()
    private var initialized = false
    fun blockedUntil(c: Context) = c.getSharedPreferences("spotipukdl_engine",Context.MODE_PRIVATE).getLong("blocked_until",0)
    private val http = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .callTimeout(20, TimeUnit.SECONDS).build()
    private suspend fun initialize(c: Context) = initLock.withLock {
        if (!initialized) withContext(Dispatchers.IO) {
            YoutubeDL.init(c.applicationContext)
            FFmpeg.init(c.applicationContext)
            BundledDlEngine.install(File(c.noBackupFilesDir, "youtubedl-android/yt-dlp/yt-dlp.bundle"),
                { c.resources.openRawResource(R.raw.spotipukdl_ytdlp) })
            BundledDlEngine.installLauncher(File(c.noBackupFilesDir,"youtubedl-android/yt-dlp/yt-dlp"))
            initialized = true
        }
    }
    private fun request(url: String) = YoutubeDLRequest(url).apply {
        addOption("--ignore-config"); addOption("--no-cache-dir"); addOption("--no-playlist"); addOption("--no-warnings")
        addOption("--socket-timeout", 15); addOption("--retries", 0); addOption("--fragment-retries", 0); addOption("--extractor-retries", 0)
        addOption("--no-progress")
    }
    private suspend fun execute(c: Context, command: YoutubeDLRequest, work: File, limit: Long, recoverDns: Boolean = true, timeoutMs: Long = 4 * 60_000L, progress: (Long) -> Unit): String {
        val id = "pukdl" + UUID.randomUUID().toString().replace("-", "")
        try {
            return withTimeout(timeoutMs) {
                coroutineScope {
                    val operation = async(Dispatchers.IO) { runInterruptible { YoutubeDL.execute(command, id, null).out } }
                    val cancel = launch(Dispatchers.Unconfined) { try { awaitCancellation() } finally { YoutubeDL.destroyProcessById(id) } }
                    val monitor = launch(Dispatchers.IO) {
                        while (isActive) {
                            delay(300)
                            val files = work.listFiles().orEmpty()
                            val bytes = files.sumOf { it.length() }
                            if (files.size > 20 || bytes > limit * 3 + 2 * 1024 * 1024 || files.any { it.length() > limit * 2 }) throw Problem(Lang.Key.CACHE_FILE_LIMIT)
                            if (StatFs(work.absolutePath).availableBytes < 8 * 1024 * 1024) throw Problem(Lang.Key.CACHE_NO_SPACE)
                            progress(bytes)
                        }
                    }
                    try { operation.await() }
                    finally { cancel.cancel(); monitor.cancelAndJoin() }
                }
            }
        } catch (e: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            throw Problem(Lang.Key.CACHE_TIMEOUT, retryable = true)
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            if (e is Problem) throw e
            val message = e.message.orEmpty()
            if (BuildConfig.DEBUG) Log.w("SpotiPukDL", "Local engine: " + message
                .replace(Regex("https?://\\S+"), "[url]").takeLast(2048))
            if (DownloadRecoveryPolicy.noSpace(message)) throw Problem(Lang.Key.CACHE_NO_SPACE)
            val sourceFailure = LocalDlFailurePolicy.classify(message)
            DownloadDiagnostics.record(c, DownloadDiagnostics.Event.SOURCE_FAILURE, sourceFailure)
            if (sourceFailure == LocalDlFailurePolicy.Kind.SOURCE_BLOCKED) {
                c.getSharedPreferences("spotipukdl_engine", Context.MODE_PRIVATE).edit().putLong("blocked_until", System.currentTimeMillis() + 300_000).apply()
                throw Problem(Lang.Key.CACHE_API_SOURCE_BLOCKED)
            }
            when (sourceFailure) {
                LocalDlFailurePolicy.Kind.VIDEO_RESTRICTED -> throw Problem(Lang.Key.CACHE_VIDEO_RESTRICTED)
                LocalDlFailurePolicy.Kind.VIDEO_UNAVAILABLE -> throw Problem(Lang.Key.CACHE_VIDEO_UNAVAILABLE)
                else -> Unit
            }
            val dns = Regex("no address associated|name or service not known|name resolution|nodename nor servname",RegexOption.IGNORE_CASE).containsMatchIn(message)
            if(dns && recoverDns) {
                // Some Android resolver/network combinations fail the dual-stack lookup.
                // Try IPv4 once, without changing credentials or retrying a source refusal.
                command.addOption("--force-ipv4")
                return execute(c,command,work,limit,recoverDns=false,timeoutMs=timeoutMs,progress=progress)
            }
            val transient = dns || Regex("timed out|temporary failure|network is unreachable|connection reset|remote end closed|HTTP Error 5\\d\\d", RegexOption.IGNORE_CASE).containsMatchIn(message)
            throw Problem(Lang.Key.CACHE_LOCAL_ENGINE_ERROR, retryable = transient)
        }
    }
    suspend fun download(c: Context, track: Track, work: File, maxAudioBytes: Long, qualityKbps: Int,
        onSearch: () -> Unit, progress: (Long) -> Unit): Result = withContext(Dispatchers.IO) {
        require(maxAudioBytes in 1..64L * 1024 * 1024)
        require(qualityKbps in listOf(128,192,256))
        val until = c.getSharedPreferences("spotipukdl_engine", Context.MODE_PRIVATE).getLong("blocked_until", 0)
        if (until > System.currentTimeMillis()) throw Problem(Lang.Key.CACHE_API_SOURCE_BLOCKED)
        if (StatFs(work.absolutePath).availableBytes < maxAudioBytes * 4 + 128 * 1024 * 1024) throw Problem(Lang.Key.CACHE_NO_SPACE)
        initialize(c)
        onSearch()
        val candidates = linkedMapOf<String,LocalTrackMatch.Candidate>()
        var selected: LocalTrackMatch.Candidate? = null
        var searched = 0
        var searchFailure: Problem? = null
        for(query in LocalTrackMatch.queries(track.name,track.artists)) {
            currentCoroutineContext().ensureActive()
            val search = request("ytsearch10:$query").apply { addOption("--flat-playlist"); addOption("--dump-single-json"); addOption("--skip-download") }
            val raw = try { execute(c,search,work,maxAudioBytes,timeoutMs=45_000L) {} }
            catch (e: Problem) {
                // A failed query is not proof that the recording does not exist.
                if (!e.retryable) throw e
                if (searchFailure == null) searchFailure = e
                continue
            }
            if(raw.length>2*1024*1024) throw Problem(Lang.Key.CACHE_RESPONSE_TOO_LARGE)
            val entries=JSONObject(raw).optJSONArray("entries")
            for(i in 0 until minOf(entries?.length() ?: 0,10)) entries?.optJSONObject(i)?.let { j ->
                candidate(j).takeIf { it.id.matches(Regex("[A-Za-z0-9_-]{11}")) }?.let { item ->
                    candidates[item.id] = LocalTrackMatch.merge(candidates[item.id], item)
                }
            }
            searched++
            selected=LocalTrackMatch.choose(track.name,track.artists,track.durationMs,candidates.values.toList())
            // Finish the bounded query set: a same-artist result can be a nearby-duration version.
        }
        // Flat search occasionally omits artist/channel metadata. Inspect only plausible
        // title/version/duration matches, without downloading audio or blindly trusting rank.
        if(selected==null) for(item in candidates.values.filter {
            LocalTrackMatch.needsEnrichment(track.name,track.artists,track.durationMs,it)
        }.take(2)) {
            try {
                val info=request("https://www.youtube.com/watch?v=${item.id}").apply {addOption("--skip-download");addOption("--dump-single-json")}
                val raw=execute(c,info,work,maxAudioBytes,timeoutMs=45_000L) {}
                if(raw.length<=2*1024*1024) candidate(JSONObject(raw)).takeIf { it.id == item.id }?.let {
                    candidates[item.id] = LocalTrackMatch.merge(item, it)
                }
            } catch(e: CancellationException) {throw e}
            catch(e: Problem) {if(e.retryable || e.key==Lang.Key.CACHE_API_SOURCE_BLOCKED) throw e}
            catch(_: org.json.JSONException) { /* Another candidate may still have usable metadata. */ }
        }
        selected=LocalTrackMatch.choose(track.name,track.artists,track.durationMs,candidates.values.toList())
        if(BuildConfig.DEBUG) Log.d("SpotiPukDL","Search queries=$searched candidates=${candidates.size} reasons="+
            candidates.values.groupingBy { LocalTrackMatch.rejection(track.name,track.artists,track.durationMs,it) }.eachCount())
        if (selected == null) throw (searchFailure ?: Problem(Lang.Key.CACHE_API_NO_MATCH))
        var matchedAlbum = ""
        val (match, measuredDuration) = LocalDlFailurePolicy.tryCandidates(
            track.name, track.artists, track.durationMs, candidates.values.toList()
        ) { item ->
            // Every alternative passes the same artist/version/duration and ambiguity gates.
            onSearch()
            val command = request("https://www.youtube.com/watch?v=${item.id}").apply {
                addOption("--max-filesize", maxAudioBytes.toString()); addOption("-f", "bestaudio")
                addOption("--write-info-json")
                addOption("-x"); addOption("--audio-format", "mp3"); addOption("--audio-quality", "${qualityKbps}K")
                addOption("-o", File(work, "media.%(ext)s").absolutePath)
            }
            try {
                execute(c, command, work, maxAudioBytes, progress=progress)
                currentCoroutineContext().ensureActive()
                val infoFile = File(work, "media.info.json")
                if (!infoFile.isFile || infoFile.length() !in 1..2L * 1024 * 1024) throw Problem(Lang.Key.CACHE_API_NO_MATCH)
                val info = JSONObject(infoFile.readText())
                val sourceAlbum = info.optString("album")
                if (info.optString("id") != item.id || !LocalTrackMatch.recordingMatches(
                        track.name, track.album, info.optString("title"), sourceAlbum)) throw Problem(Lang.Key.CACHE_API_NO_MATCH)
                matchedAlbum = sourceAlbum.take(300)
                val audio = File(work, "media.mp3")
                if (!audio.isFile || audio.length() !in 1..maxAudioBytes) throw Problem(Lang.Key.CACHE_FILE_LIMIT)
                val retriever = MediaMetadataRetriever()
                try {
                    retriever.setDataSource(audio.absolutePath)
                    val duration = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0
                    if (duration <= 0 || kotlin.math.abs(duration - track.durationMs) > maxOf(5000, track.durationMs / 50)) throw Problem(Lang.Key.CACHE_DURATION_MISMATCH)
                    duration
                } finally { retriever.release() }
            } catch (e: Problem) {
                if (LocalDlFailurePolicy.canTryAnother(e.key)) {
                    // Only this attempt's audio artifacts; never touch committed cached files.
                    work.listFiles().orEmpty().filter { it.isFile && it.name.startsWith("media.") }.forEach {
                        if (!it.delete()) throw IOException("Cannot remove failed audio attempt")
                    }
                }
                throw e
            }
        }
        val selectedId = match.id
        val audio = File(work, "media.mp3")
        val cover = cover(track.cover)
        Mp3Tags.write(audio, track.name, track.artists.joinToString(", "), track.album, cover, maxAudioBytes)
        Result(audio, cover, measuredDuration, JSONObject().put("provider", "youtube-device").put("videoId", selectedId).put("sourceAlbum", matchedAlbum).put("match", "version_artist_duration_album_v3").put("searchQueries",searched).put("confidence", "metadata_only"))
    }
    private fun candidate(j: JSONObject): LocalTrackMatch.Candidate {
        val artists=j.optJSONArray("artists")
        val credits=(0 until (artists?.length() ?: 0)).mapNotNull { i ->
            (artists?.optJSONObject(i)?.optString("name") ?: artists?.optString(i))?.takeIf(String::isNotBlank)
        } + listOf(j.optString("artist")).filter(String::isNotBlank)
        return LocalTrackMatch.Candidate(j.optString("id"),j.optString("title").ifBlank {j.optString("track")},
            j.optString("channel").ifBlank {j.optString("uploader")},j.optDouble("duration",Double.NaN),
            j.optBoolean("channel_is_verified"),j.optLong("view_count"),credits)
    }
    internal fun artworkUrl(value: String) = value.toHttpUrlOrNull()?.takeIf { url ->
        url.isHttps && url.username.isEmpty() && url.password.isEmpty() && url.port==443 &&
            url.host in setOf("i.scdn.co","mosaic.scdn.co","image-cdn-ak.spotifycdn.com","image-cdn-fa.spotifycdn.com")
    }
    internal fun artworkMimeAllowed(mime: String?, embedded: Boolean) =
        mime in setOf("image/jpeg","image/png") || !embedded && mime=="image/webp"
    internal suspend fun cover(value: String, embedded: Boolean = true): ByteArray? {
        val url = artworkUrl(value) ?: return null
        val call = http.newCall(Request.Builder().url(url).build())
        return coroutineScope {
            val cancel = launch(Dispatchers.Unconfined) { try { awaitCancellation() } finally { call.cancel() } }
            try {
                call.execute().use { r ->
                    if (!r.isSuccessful) return@use null
                    val source = r.body?.source() ?: return@use null
                    source.request(2L * 1024 * 1024 + 1)
                    if (source.buffer.size > 2L * 1024 * 1024) return@use null
                    val bytes = source.readByteArray()
                    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
                    bytes.takeIf { options.outWidth in 1..4096 && options.outHeight in 1..4096 && artworkMimeAllowed(options.outMimeType,embedded) }
                }
            } catch (e: IOException) { currentCoroutineContext().ensureActive(); null }
            finally { cancel.cancel() }
        }
    }
}
