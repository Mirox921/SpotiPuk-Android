package com.project.puk.player

import com.project.puk.core.Lang
import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import com.project.puk.BuildConfig
import com.project.puk.core.Auth
import com.project.puk.api.Spotify
import com.project.puk.api.TrackRow
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.collectLatest
import org.json.JSONArray
import com.project.puk.core.internetAvailability
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.MessageDigest

/** Private, account-scoped, explicitly downloaded audio; Spotify tokens are never sent to this API. */
object SpotiDlCache {
    private const val MIB = 1024L * 1024
    private val lock = Mutex()
    private val integrityLock = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val revision = MutableStateFlow(0L)
    data class Notice(val key: Lang.Key? = null, val args: List<Any> = emptyList(), val prefix: String = "", val retryAfter: String? = null) {
        fun text(): String = key?.let { key ->
            val text = Lang.t(key, *args.toTypedArray()) + retryAfter?.let { Lang.t(Lang.Key.CACHE_RETRY_AFTER, it) }.orEmpty()
            if (prefix.isBlank()) text else "$prefix · $text"
        }.orEmpty()
    }
    private class CacheProblem(val key: Lang.Key, val args: List<Any> = emptyList(), val retryAfter: String? = null) : IOException() {
        override val message: String get() = Notice(key, args, retryAfter = retryAfter).text()
    }
    val status = MutableStateFlow(Notice())
    val busy = MutableStateFlow(false)
    @Volatile private var task: Job? = null
    @Volatile private var automaticTask = false
    val autoEnabled = MutableStateFlow(false)
    val queuedCount = MutableStateFlow(0)
    internal val failures = MutableStateFlow<List<CacheDownloadFailure>>(emptyList())
    val corrupted = MutableStateFlow<Set<String>>(emptySet())
    @Volatile internal var currentDownloadId: String? = null
        private set
    private val workerLock = Mutex()
    private var appContext: Context? = null
    private var initializedOwner: String? = null
    private var networkObserver: Job? = null
    @Volatile private var journal: CacheDownloadStore? = null
    private fun store(c: Context): CacheDownloadStore = journal ?: synchronized(this) {
        journal ?: CacheDownloadStore(File(c.noBackupFilesDir, "spotipukdl-queue.json")).also { journal = it }
    }
    private fun refreshQueue(c: Context) {
        val owner = Auth.account(c)?.id
        val rows = store(c).entries().filter { it.account == owner }
        queuedCount.value = rows.count { !it.finished }
        busy.value = rows.any { !it.finished }
        failures.value = rows.flatMap { it.failures }
        val pending = rows.filterNot { it.finished }
        if (pending.isNotEmpty() && currentDownloadId == null) {
            status.value = if (SpotiPukLocalDl.blockedUntil(c) > System.currentTimeMillis()) Notice(Lang.Key.CACHE_API_SOURCE_BLOCKED)
            else if (!pending.any { networkAllowed(c,it.automatic) }) Notice(
                if (hasInternet(c)) Lang.Key.CACHE_WAIT_WIFI else Lang.Key.CACHE_WAIT_NETWORK)
            else if (status.value.key == Lang.Key.CACHE_WAIT_SPACE) status.value
            else Notice(Lang.Key.CACHE_QUEUED_STATUS,listOf(pending.first().title))
        }
        revision.value++
    }
    fun initialize(c: Context) {
        appContext = c.applicationContext
        prefs(c).edit().remove("endpoint").remove("key").apply()
        autoEnabled.value = prefs(c).getBoolean("auto_download", false)
        val owner = Auth.account(c)?.id ?: ""
        synchronized(this) {
            if (networkObserver == null) networkObserver = scope.launch {
                internetAvailability(c.applicationContext).collectLatest { connected ->
                    try {
                        if (currentDownloadId == null && hasPending(c)) {
                            refreshQueue(c)
                            if (connected) CacheDownloadWorker.schedule(c)
                        }
                    }
                    catch (_: Exception) { status.value = Notice(Lang.Key.CACHE_QUEUE_ERROR) }
                }
            }
            if (initializedOwner == owner) return
            initializedOwner = owner
            corrupted.value = emptySet()
        }
        scope.launch {
            try {
                refreshQueue(c)
                if (hasPending(c)) CacheDownloadWorker.schedule(c)
            } catch (_: Exception) { status.value = Notice(Lang.Key.CACHE_QUEUE_ERROR) }
        }
    }
    fun setAutoEnabled(c: Context, enabled: Boolean) {
        initialize(c)
        prefs(c).edit().putBoolean("auto_download", enabled).apply()
        autoEnabled.value = enabled
        if (!enabled) scope.launch {
            val owner = Auth.account(c)?.id
            store(c).change { rows -> rows.filterNot { it.account == owner && it.automatic } }
            if (automaticTask) task?.cancel()
            refreshQueue(c)
        }
        revision.value++
    }
    fun wifiOnly(c: Context, automatic: Boolean) = prefs(c).getBoolean(if (automatic) "auto_wifi" else "wifi", automatic)
    fun quality(c: Context, automatic: Boolean) = prefs(c).getInt(if (automatic) "auto_quality" else "quality", if (automatic) 128 else 192).takeIf { it in listOf(128,192,256) } ?: 192
    suspend fun setDownloadSettings(c: Context, wifi: Boolean, autoWifi: Boolean, quality: Int, autoQuality: Int, limit: Int) = withContext(Dispatchers.IO) {
        require(quality in listOf(128,192,256) && autoQuality in listOf(128,192,256))
        require(limit in 64..65536) { throw CacheProblem(Lang.Key.CACHE_LIMIT_RANGE) }
        check(prefs(c).edit().putBoolean("wifi", wifi).putBoolean("auto_wifi", autoWifi)
            .putInt("quality", quality).putInt("auto_quality", autoQuality).putInt("limit",limit).commit()) { throw CacheProblem(Lang.Key.CACHE_SAVE_FAILED) }
        revision.value++
        if (hasPending(c)) { status.value = Notice(); CacheDownloadWorker.schedule(c) }
    }
    private fun networkAllowed(c: Context, automatic: Boolean): Boolean {
        val manager = c.getSystemService(android.net.ConnectivityManager::class.java)
        val caps = manager.getNetworkCapabilities(manager.activeNetwork) ?: return false
        return caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED) &&
            (!wifiOnly(c, automatic) || caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI))
    }
    internal fun hasPending(c: Context) = store(c).entries().any { !it.finished && it.account == Auth.account(c)?.id }
    internal fun pendingNeedsWifi(c: Context): Boolean {
        val pending = store(c).entries().filter { !it.finished && it.account == Auth.account(c)?.id }
        return pending.isNotEmpty() && pending.all { wifiOnly(c,it.automatic) }
    }
    private class WaitForNetwork : IOException()
    internal suspend fun cancelPending(c: Context, id: String? = null) {
        val owner = Auth.account(c)?.id
        val selected = store(c).entries().firstOrNull { it.account == owner && !it.finished && (id == null || it.id == id) } ?: return
        store(c).remove(selected.id)
        if (currentDownloadId == selected.id) task?.cancel()
        status.value = Notice(Lang.Key.CACHE_CANCELLED)
        refreshQueue(c)
    }
    suspend fun clearFailures(c: Context) = withContext(Dispatchers.IO) {
        val owner = Auth.account(c)?.id
        store(c).change { rows -> rows.filterNot { it.account == owner && it.finished } }
        refreshQueue(c)
        if (!busy.value) status.value = Notice()
    }
    suspend fun retryFailures(c: Context) = withContext(Dispatchers.IO) {
        val owner = Auth.account(c)?.id
        store(c).change { rows ->
            var slots = 16 - rows.count { !it.finished }
            rows.map { if (it.account == owner && it.finished && slots-- > 0) it.copy(failures = emptyList(), finished = false) else it }
        }
        refreshQueue(c)
        if (hasPending(c)) CacheDownloadWorker.schedule(c)
    }
    internal suspend fun runPending(c: Context): Boolean = workerLock.withLock {
        appContext = c.applicationContext
        autoEnabled.value = prefs(c).getBoolean("auto_download", false)
        while (currentCoroutineContext().isActive) {
            refreshQueue(c)
            val owner = Auth.account(c)?.id
            val pending = store(c).entries().filter { !it.finished && it.account == owner }
            if (pending.isEmpty()) return@withLock false
            if (SpotiPukLocalDl.blockedUntil(c) > System.currentTimeMillis()) {
                status.value = Notice(Lang.Key.CACHE_API_SOURCE_BLOCKED)
                return@withLock true
            }
            val request = pending.firstOrNull { networkAllowed(c, it.automatic) }
            if (request == null) {
                status.value = Notice(if (pending.any { wifiOnly(c,it.automatic) } && hasInternet(c)) Lang.Key.CACHE_WAIT_WIFI else Lang.Key.CACHE_WAIT_NETWORK)
                return@withLock true
            }
            if (request.automatic && !autoEnabled.value) { store(c).remove(request.id); continue }
            automaticTask = request.automatic
            currentDownloadId = request.id
            DownloadDiagnostics.record(c, DownloadDiagnostics.Event.WORK_STARTED)
            try {
                supervisorScope {
                    val operation = async {
                        lock.withLock {
                            check(account(c) == request.account) { throw CacheProblem(Lang.Key.CACHE_ACCOUNT_CHANGED) }
                            downloadLocked(c, request)
                        }
                    }
                    task = operation
                    operation.await()
                }
                val latest = store(c).entries().firstOrNull { it.id == request.id }
                if (latest != null) {
                    if (latest.failures.isEmpty()) { store(c).remove(request.id); status.value = Notice(Lang.Key.CACHE_DONE) }
                    else { store(c).update(request.id) { it.copy(finished = true) }; status.value = Notice(Lang.Key.CACHE_PARTIAL, listOf(latest.failures.size)) }
                }
            } catch (e: TimeoutCancellationException) {
                recordFailure(c, request, request.uri, request.title, Lang.Key.CACHE_TIMEOUT)
                store(c).update(request.id) { it.copy(finished = true) }
                status.value = Notice(Lang.Key.CACHE_TIMEOUT)
            } catch (e: CancellationException) {
                currentCoroutineContext().ensureActive() // System stop: preserve the durable entry for rescheduling.
                if (store(c).entries().any { it.id == request.id }) throw e
                status.value = Notice(Lang.Key.CACHE_CANCELLED) // Explicit user cancellation: continue other entries.
            } catch (_: WaitForNetwork) {
                DownloadDiagnostics.record(c, DownloadDiagnostics.Event.WAIT_NETWORK)
                status.value = Notice(if (wifiOnly(c, request.automatic) && hasInternet(c)) Lang.Key.CACHE_WAIT_WIFI else Lang.Key.CACHE_WAIT_NETWORK)
                return@withLock true
            } catch (e: Exception) {
                if (Auth.account(c)?.id != request.account) return@withLock true
                val key = errorKey(e)
                DownloadDiagnostics.record(c, DownloadDiagnostics.Event.DOWNLOAD_FAILED, key)
                if (DownloadRecoveryPolicy.pauseQueue(key)) {
                    status.value = Notice(Lang.Key.CACHE_WAIT_SPACE)
                    return@withLock true
                }
                recordFailure(c, request, request.uri, request.title, key, if(e is CacheProblem) e.args.map(Any::toString) else emptyList())
                store(c).update(request.id) { it.copy(finished = true) }
                status.value = Notice(key)
            } finally { task = null; currentDownloadId = null; automaticTask = false; refreshQueue(c) }
        }
        true
    }
    private fun errorKey(e: Exception): Lang.Key = when (e) {
        is CacheProblem -> e.key
        is SpotiPukLocalDl.Problem -> e.key
        else -> if (DownloadRecoveryPolicy.noSpace(e.message.orEmpty())) Lang.Key.CACHE_NO_SPACE else Lang.Key.CACHE_ERROR
    }
    fun errorText(e: Exception): String = when(e) {
        is CacheProblem -> Notice(e.key,e.args,retryAfter=e.retryAfter).text()
        else -> Lang.t(errorKey(e))
    }
    private fun recordFailure(c: Context, request: CacheDownload, uri: String, title: String, key: Lang.Key, args: List<String> = emptyList()) {
        store(c).update(request.id) { it.copy(failures = it.failures.filterNot { f -> f.uri == uri } + CacheDownloadFailure(uri,title,key.name,args)) }
    }
    /** PlaybackService owns this observer, so screen dismissal never starts a second watcher. */
    suspend fun observePlayback(c: Context, player: PukPlayer) {
        initialize(c)
        val attempts = linkedMapOf<Pair<String, String>, Long>()
        combine(player.state.map { state ->
            state.queue.getOrNull(state.index)?.takeIf { state.playing && !player.jamSuppressesCheckpoints }
        }.distinctUntilChanged(), autoEnabled, internetAvailability(c), busy) { item, enabled, online, working ->
            item?.takeIf { enabled && online && !working }
        }.collectLatest { item ->
            if (!autoEnabled.value) { attempts.clear(); return@collectLatest }
            if (item == null || trackId(item.uri) == null) return@collectLatest
            delay(5000)
            if (!autoEnabled.value || !hasInternet(c) || localFile(c, item.uri) != null) return@collectLatest
            val owner = Auth.account(c)?.id ?: return@collectLatest
            val key = owner to item.uri
            val now = android.os.SystemClock.elapsedRealtime()
            if ((attempts[key] ?: 0L) > now) return@collectLatest
            // Avoid re-submitting failed matches/rate limits after every play/pause or queue update.
            attempts[key] = now + 10 * 60_000L
            while (attempts.size > 128) attempts.remove(attempts.keys.first())
            if (used(c) >= limitMb(c) * MIB) return@collectLatest
            if (Auth.account(c)?.id != owner) return@collectLatest
            download(c, item.uri, item.title, item.imageUrl, automatic = true, expectedAccount = owner)
        }
    }
    private fun hasInternet(c: Context): Boolean {
        val manager = c.getSystemService(android.net.ConnectivityManager::class.java)
        return manager.getNetworkCapabilities(manager.activeNetwork)?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
    }
    internal fun spotifyLink(uri: String): String {
        val match = Regex("^spotify:(track|playlist|album):([A-Za-z0-9]{22})$").matchEntire(uri)
        requireNotNull(match) { throw CacheProblem(Lang.Key.CACHE_UNSUPPORTED) }
        return "https://open.spotify.com/${match.groupValues[1]}/${match.groupValues[2]}"
    }
    data class Estimate(val bytes: Long, val tracks: Int, val title: String, val account: String, val uri: String, val ids: List<String>, val endpoint: String, val imageUrl: String = "", val creator: String = "", val names: Map<String,String> = emptyMap(), val sizes: Map<String,Long> = emptyMap())
    internal data class DownloadPage(val title: String, val image: String, val tracks: List<TrackRow>, val next: Int?, val total: Int?, val creator: String = "")
    internal suspend fun completeCollection(fetch: suspend (Int) -> DownloadPage?): DownloadPage {
        var first: DownloadPage? = null
        val tracks = mutableListOf<TrackRow>()
        var offset = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            val page = fetch(offset) ?: throw CacheProblem(Lang.Key.CACHE_READ_FAILED)
            if (first == null) first = page
            check(page.total == first.total) { throw CacheProblem(Lang.Key.CACHE_CHANGED) }
            check(page.tracks.all { trackId(it.uri) != null && it.durationMs > 0 }) { throw CacheProblem(Lang.Key.CACHE_UNSUPPORTED_TRACKS) }
            tracks += page.tracks
            check(tracks.size <= 10_000) { throw CacheProblem(Lang.Key.CACHE_TRACK_LIMIT) }
            val next = page.next ?: break
            check(next > offset && next <= 10_000) { throw CacheProblem(Lang.Key.CACHE_INCOMPLETE_LIST) }
            offset = next
        }
        check(tracks.isNotEmpty() && (first.total == null || tracks.size == first.total)) { throw CacheProblem(Lang.Key.CACHE_LOCAL_TRACKS) }
        return first.copy(tracks = tracks, next = null)
    }
    internal fun estimatedTrackStorage(durationMs: Long): Long {
        require(durationMs in 1..86_400_000L) { throw CacheProblem(Lang.Key.CACHE_INVALID_DURATION) }
        return minOf(64 * MIB, (durationMs + maxOf(5000, durationMs / 50)) * 40 + 2 * MIB) + 2 * MIB + 65536
    }
    suspend fun estimate(c: Context, uri: String): Estimate = withContext(Dispatchers.IO) {
        initialize(c)
        val owner = account(c)
        val server = endpoint(c)
        spotifyLink(uri)
        val page = completeCollection { offset ->
            val result = if (uri.startsWith("spotify:album:")) {
                Spotify.album(c, uri, limit = 50, offset = offset)?.let { DownloadPage(it.name, it.imageUrl, it.tracks, it.next, it.total, it.artists) }
            } else {
                Spotify.playlist(c, uri, limit = 200, offset = offset)?.let { DownloadPage(it.name, it.imageUrl, it.tracks, it.next, it.total, it.owner) }
            }
            check(account(c) == owner) { throw CacheProblem(Lang.Key.CACHE_ACCOUNT_CHANGED) }
            result
        }
        val existing = saved(c).map { it.item.uri.substringAfterLast(':') }.toMutableSet()
        var bytes = 2 * MIB + 65536
        var missing = 0
        for (track in page.tracks) {
            if (existing.add(requireNotNull(trackId(track.uri)))) {
                bytes += estimatedTrackStorage(track.durationMs)
                missing++
            }
        }
        Estimate(bytes, missing, page.title, owner, uri, page.tracks.map { requireNotNull(trackId(it.uri)) }, server, page.image, page.creator, page.tracks.associate { it.id to it.name }, page.tracks.associate { it.id to estimatedTrackStorage(it.durationMs) })
    }
    data class Collection(val uri: String, val title: String, val imageUrl: String, val tracks: List<String>, val creator: String = "")
    internal fun collectionMetadata(j: JSONObject, imageUrl: String = ""): Collection {
        val uri = j.getString("uri")
        spotifyLink(uri)
        require(uri.startsWith("spotify:playlist:") || uri.startsWith("spotify:album:"))
        val ids = j.getJSONArray("tracks")
        require(ids.length() in 1..10_000)
        val tracks = (0 until ids.length()).map { ids.getString(it).also { uri -> require(trackId(uri) != null) } }
        return Collection(uri, j.getString("title"), imageUrl, tracks, j.optString("creator"))
    }
    suspend fun collections(c: Context): List<Collection> = withContext(Dispatchers.IO) {
        val owner = Auth.account(c)?.id ?: return@withContext emptyList()
        val dir = File(root(c, owner), "collections")
        dir.listFiles().orEmpty().filter { it.extension == "json" }.mapNotNull { file -> runCatching {
            val j = JSONObject(file.readText())
            val parsed = collectionMetadata(j)
            val tracks = parsed.tracks
            parsed.copy(imageUrl = File(dir, "${file.nameWithoutExtension}.cover").takeIf { it.isFile }?.let { Uri.fromFile(it).toString() }
                ?: tracks.firstNotNullOfOrNull { id -> read(File(root(c, owner), id.substringAfterLast(':')))?.item?.imageUrl?.takeIf(String::isNotBlank) }.orEmpty())
        }.getOrNull() }.sortedBy { it.title.lowercase() }
    }
    suspend fun updateCollectionCreator(c: Context, uri: String, creator: String) {
        if (creator.isBlank()) return
        val owner = Auth.account(c)?.id ?: return
        spotifyLink(uri)
        lock.withLock {
            withContext(Dispatchers.IO) {
                if (Auth.account(c)?.id != owner) return@withContext
                val file = File(root(c, owner), "collections/${uri.substringAfterLast(':')}.json")
                if (!file.isFile) return@withContext
                val metadata = runCatching { JSONObject(file.readText()) }.getOrNull() ?: return@withContext
                if (metadata.optString("creator") == creator) return@withContext
                val updated = metadata.put("creator", creator).toString()
                if (storageUsed(c) + (updated.toByteArray().size - file.length()).coerceAtLeast(0) > limitMb(c) * MIB) return@withContext
                val temp = File(file.parentFile, "${file.name}.part")
                try {
                    temp.writeText(updated)
                    if (temp.renameTo(file)) revision.value++
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: IOException) { /* Optional metadata refresh must not break browsing. */ }
                finally { temp.delete() }
            }
        }
    }
    private suspend fun saveCollection(c: Context, owner: String, request: CacheDownload, tracks: JSONArray) {
        val dir = File(root(c, owner), "collections").apply { mkdirs() }
        val id = request.uri.substringAfterLast(':')
        val tempCover = File(dir,"$id.cover.part")
        try {
            // Reuse the bounded public-CDN loader. Never send control/Spotify credentials to artwork hosts.
            val bytes = SpotiPukLocalDl.cover(request.image,embedded=false)
            if (bytes != null) {
                check(account(c) == owner) { throw CacheProblem(Lang.Key.CACHE_ACCOUNT_CHANGED) }
                check(storageUsed(c) + bytes.size <= limitMb(c) * MIB) { throw CacheProblem(Lang.Key.CACHE_NO_SPACE) }
                tempCover.outputStream().use {it.write(bytes);it.fd.sync()}
                check(tempCover.renameTo(File(dir,"$id.cover")))
            }
        } catch (cancelled: CancellationException) {throw cancelled}
        catch (_: Exception) { /* Preserve the previous cover; otherwise use track artwork as fallback. */ }
        finally {tempCover.delete()}
        val ids = JSONArray()
        for (i in 0 until tracks.length()) ids.put("spotify:track:${tracks.getJSONObject(i).getString("id")}")
        val metadata = JSONObject().put("uri", request.uri).put("title", request.title).put("creator", request.creator).put("tracks", ids)
        val temp = File(dir, "$id.json.part")
        try {
            check(account(c) == owner) { throw CacheProblem(Lang.Key.CACHE_ACCOUNT_CHANGED) }
            check(storageUsed(c) + metadata.toString().toByteArray().size <= limitMb(c) * MIB) { throw CacheProblem(Lang.Key.CACHE_METADATA_SPACE) }
            temp.writeText(metadata.toString())
            check(temp.renameTo(File(dir, "$id.json")))
        } finally { temp.delete() }
        revision.value++
    }
    private fun prefs(c: Context) = c.getSharedPreferences("spotidl", Context.MODE_PRIVATE)
    fun endpoint(@Suppress("UNUSED_PARAMETER") c: Context) = SpotiPukDlAccess.ENDPOINT
    fun limitMb(c: Context) = prefs(c).getInt("limit", 1024)
    internal fun validEndpoint(value: String): HttpUrl {
        require(value == SpotiPukDlAccess.ENDPOINT) { throw CacheProblem(Lang.Key.CACHE_SERVER_ONLY) }
        return value.toHttpUrl()
    }
    internal fun apiUrl(base: HttpUrl, path: String): HttpUrl {
        require(path.matches(Regex("^/(health|v1/settings|v1/permits(?:/[a-f0-9-]{36}(?:/finish)?)?)$"))) { throw CacheProblem(Lang.Key.CACHE_EXTERNAL_URL) }
        return requireNotNull(base.resolve("./" + path.removePrefix("/")))
    }
    fun setLimit(c: Context, limit: Int) {
        require(limit in 64..65536) { throw CacheProblem(Lang.Key.CACHE_LIMIT_RANGE) }
        prefs(c).edit().putInt("limit", limit).remove("endpoint").remove("key").apply()
        revision.value++
    }
    private fun root(c: Context, account: String): File {
        val hash = MessageDigest.getInstance("SHA-256").digest(account.toByteArray()).joinToString("") { "%02x".format(it) }
        return File(c.filesDir, "spotidl/$hash").apply { mkdirs() }
    }
    private fun account(c: Context) = requireNotNull(Auth.account(c)?.id?.takeIf { it.isNotBlank() }) { throw CacheProblem(Lang.Key.CACHE_LOGIN) }
    internal fun trackId(uri: String): String? = Regex("^spotify:track:([A-Za-z0-9]{22})$").matchEntire(uri)?.groupValues?.get(1)
    data class Saved(val item: PukPlayer.QueueItem, val album: String, val size: Long, val source: String)
    internal fun read(dir: File): Saved? = readMetadata(dir, strictAudio = true)
    private fun readMetadata(dir: File, strictAudio: Boolean): Saved? = runCatching {
        val j = JSONObject(File(dir, "metadata.json").readText())
        val id = j.getString("id")
        require(trackId("spotify:track:$id") == dir.name)
        val audio = File(dir, "audio.mp3")
        if (strictAudio) require(audio.isFile && audio.length() == j.getLong("audioBytes") && audio.length() > 0)
        Saved(PukPlayer.QueueItem("spotify:track:$id", j.getString("title"), j.getString("artist"), j.optString("albumUri"),
            File(dir, "cover").takeIf { it.isFile }?.let { Uri.fromFile(it).toString() }.orEmpty(), j.getLong("durationMs")),
            j.optString("album"), dir.listFiles().orEmpty().sumOf { it.length() }, j.optString("source"))
    }.getOrNull()
    suspend fun saved(c: Context): List<Saved> = withContext(Dispatchers.IO) {
        val a = Auth.account(c)?.id ?: return@withContext emptyList()
        root(c, a).listFiles().orEmpty().filter { it.isDirectory && !it.name.startsWith(".") }.mapNotNull { dir ->
            read(dir) ?: readMetadata(dir,false)?.also { corrupted.value = corrupted.value + it.item.uri }
        }.sortedBy { it.item.title.lowercase() }
    }
    suspend fun used(c: Context): Long = withContext(Dispatchers.IO) {
        storageUsed(c)
    }
    internal fun cleanPartials(root: File) {
        root.listFiles().orEmpty().filter { it.name.matches(Regex("\\.[A-Za-z0-9]{22}\\.part")) }.forEach { it.deleteRecursively() }
        File(root, "collections").listFiles().orEmpty().filter { it.name.matches(Regex("[A-Za-z0-9]{22}\\.(cover|json)\\.part")) }.forEach { it.delete() }
    }
    private fun storageUsed(c: Context): Long = File(c.filesDir, "spotidl").listFiles().orEmpty()
        .filter { it.isDirectory }.sumOf { used(it) }
    private fun used(root: File): Long = root.listFiles().orEmpty().sumOf { dir ->
        if (dir.isDirectory) dir.listFiles().orEmpty().sumOf { it.length() } else dir.length()
    }
    data class Local(val track: Saved, val file: File)
    suspend fun local(c: Context, uri: String): Local? = withContext(Dispatchers.IO) {
        val id = trackId(uri) ?: return@withContext null
        val owner = Auth.account(c)?.id ?: return@withContext null
        integrityLock.withLock {
            val dir = File(root(c,owner),id)
            val saved = read(dir) ?: run {
                if (readMetadata(dir,false) != null && Auth.account(c)?.id == owner) corrupted.value = corrupted.value + uri
                return@withContext null
            }
            val file = File(dir,"audio.mp3")
            try {
                val metadata = File(dir,"metadata.json")
                val json = runCatching { JSONObject(metadata.readText()) }.getOrNull() ?: return@withContext null
                val checksum = json.optString("sha256")
                val valid = if (checksum.isNotBlank()) AudioIntegrity.valid(file,checksum) else {
                    // Migrate old caches on first use; never scan all audio bytes at library startup.
                    val retriever = MediaMetadataRetriever()
                    val playable = try {
                        retriever.setDataSource(file.absolutePath)
                        val duration = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0
                        duration > 0 && kotlin.math.abs(duration-saved.item.durationMs) <= maxOf(5000,saved.item.durationMs/50)
                    } catch (_: Exception) { false } finally { retriever.release() }
                    if (playable) {
                        val temp = File(dir,"metadata.integrity.part")
                        try {
                            temp.writeText(json.put("sha256", AudioIntegrity.sha256(file)).toString())
                            check(temp.renameTo(metadata))
                        } catch (_: Exception) { /* A full disk must not prevent playback of a valid legacy file. */ }
                        finally { temp.delete() }
                    }
                    playable
                }
                if (Auth.account(c)?.id != owner) return@withContext null
                if (valid) { corrupted.value = corrupted.value - uri; Local(saved,file) }
                else { corrupted.value = corrupted.value + uri; null }
            } catch (_: IOException) {
                if (Auth.account(c)?.id == owner) corrupted.value = corrupted.value + uri
                null
            }
        }
    }
    suspend fun verifyFiles(c: Context): Int = lock.withLock {
        val tracks = saved(c)
        tracks.count { localFile(c,it.item.uri) == null }
    }
    suspend fun localFile(c: Context, uri: String): File? = local(c, uri)?.file
    suspend fun remove(c: Context, uri: String) = lock.withLock {
        withContext(Dispatchers.IO) {
            val id = requireNotNull(trackId(uri))
            check(File(root(c, account(c)), id).deleteRecursively()) { throw CacheProblem(Lang.Key.CACHE_DELETE_FAILED) }
            revision.value++
            if (hasPending(c)) { status.value = Notice(); CacheDownloadWorker.schedule(c) }
        }
    }
    fun cancel() { appContext?.let { c -> scope.launch { cancelPending(c, currentDownloadId) } } }
    suspend fun download(c: Context, uri: String, title: String = "", image: String = "", automatic: Boolean = false, approval: Estimate? = null, expectedAccount: String? = null): Boolean {
        initialize(c)
        spotifyLink(uri)
        val owner = Auth.account(c)?.id?.takeIf { it.isNotBlank() } ?: return false
        if (expectedAccount != null && owner != expectedAccount) return false
        if (!uri.startsWith("spotify:track:")) {
            require(approval?.account == owner && approval.uri == uri && approval.endpoint == endpoint(c)) { throw CacheProblem(Lang.Key.CACHE_CONFIRM_SIZE) }
        }
        if (automatic && (!autoEnabled.value || busy.value || !hasInternet(c))) return false
        val request = CacheDownload(owner, uri, approval?.title?.takeIf { it.isNotBlank() } ?: title, approval?.imageUrl?.takeIf { it.isNotBlank() } ?: image, automatic, approval?.ids ?: listOf(requireNotNull(trackId(uri))), approval?.bytes, endpoint(c), creator = approval?.creator.orEmpty(), names = approval?.names.orEmpty(), sizes = approval?.sizes.orEmpty())
        var added = false
        // Publishing busy cancels observePlayback's collectLatest. Finish the journal
        // commit and scheduler handoff before allowing that cancellation to propagate.
        withContext(NonCancellable + Dispatchers.IO) {
            store(c).change { rows ->
                if (rows.any { !it.finished && it.account == owner && it.uri == uri } || rows.count { !it.finished } >= 16) rows
                else { added = true; rows.filterNot { it.finished && it.account == owner && it.uri == uri } + request }
            }
            if (added) CacheDownloadWorker.schedule(c)
            refreshQueue(c)
        }
        if (!added) return false
        status.value = if (!networkAllowed(c,automatic)) Notice(if (hasInternet(c)) Lang.Key.CACHE_WAIT_WIFI else Lang.Key.CACHE_WAIT_NETWORK)
            else Notice(if (automatic) Lang.Key.CACHE_AUTO_STATUS else Lang.Key.CACHE_QUEUED_STATUS, listOf(title))
        return true
    }
    private fun apiErrorKey(code: String): Lang.Key = when (code) {
        "source_rate", "source_blocked", "blocked" -> Lang.Key.CACHE_API_SOURCE_BLOCKED
        "no_match", "ambiguous_match" -> Lang.Key.CACHE_API_NO_MATCH
        "audio_mismatch" -> Lang.Key.CACHE_DURATION_MISMATCH
        "spotify_metadata", "spotify_link", "playlist_limit" -> Lang.Key.CACHE_API_METADATA
        "file_limit", "size_limit" -> Lang.Key.CACHE_FILE_LIMIT
        "quota" -> Lang.Key.CACHE_ACCESS_QUOTA
        "busy", "rate" -> Lang.Key.CACHE_ACCESS_RATE
        "unauthorized" -> Lang.Key.CACHE_ACCESS_REQUIRED
        "permit_expired" -> Lang.Key.CACHE_LOCAL_PERMISSION_EXPIRED
        "unavailable", "storage" -> Lang.Key.CACHE_ACCESS_UNAVAILABLE
        else -> Lang.Key.CACHE_ERROR
    }
    private fun progress(request: CacheDownload, key: Lang.Key, vararg args: Any) { status.value = Notice(key, args.toList(), request.label) }
    private suspend fun downloadLocked(c: Context, request: CacheDownload) {
        val a = account(c)
        check(a == request.account) { throw CacheProblem(Lang.Key.CACHE_ACCOUNT_CHANGED) }
        // No other transfer can write here while the download mutex is held.
        cleanPartials(root(c, a))
        if (request.automatic) check(autoEnabled.value && hasInternet(c)) { throw CacheProblem(Lang.Key.CACHE_AUTO_UNAVAILABLE) }
        val link = spotifyLink(request.uri)
        if (trackId(request.uri) != null && localFile(c, request.uri) != null) return
        if (trackId(request.uri) == null) {
            check(request.approvedBytes != null) { throw CacheProblem(Lang.Key.CACHE_CONFIRM_COLLECTION) }
            val missing = request.expectedIds.distinct().filter { localFile(c, "spotify:track:$it") == null }
            val remainingEstimate = if (missing.all { request.sizes.containsKey(it) }) missing.sumOf { request.sizes.getValue(it) } + 2 * MIB + 65536 else request.approvedBytes
            check(storageUsed(c) + minOf(request.approvedBytes, remainingEstimate) <= limitMb(c) * MIB) { throw CacheProblem(Lang.Key.CACHE_NO_SPACE) }
            val tracks = JSONArray()
            request.expectedIds.forEach { id -> tracks.put(JSONObject().put("id", id)) }
            // Store the complete approved snapshot once; the UI reports available/total while files arrive.
            saveCollection(c, a, request, tracks)
            val previousFailures = request.failures.map { it.uri }.toSet()
            for ((index, id) in request.expectedIds.withIndex()) {
                currentCoroutineContext().ensureActive()
                val uri = "spotify:track:$id"
                if (uri in previousFailures || localFile(c, uri) != null) continue
                val child = request.copy(uri = uri, title = request.names[id] ?: request.title, expectedIds = listOf(id), approvedBytes = null,
                    label = "${request.title} · ${index + 1}/${request.expectedIds.size}")
                try { transferWithRetries(c, child) }
                catch (e: CancellationException) { throw e }
                catch (e: WaitForNetwork) { throw e }
                catch (e: Exception) {
                    val key = errorKey(e)
                    if (DownloadRecoveryPolicy.pauseQueue(key) || key in setOf(Lang.Key.CACHE_ACCOUNT_CHANGED,Lang.Key.CACHE_NO_SPACE,Lang.Key.CACHE_ACCESS_REQUIRED,Lang.Key.CACHE_ACCESS_QUOTA,Lang.Key.CACHE_API_SOURCE_BLOCKED,Lang.Key.CACHE_ACCESS_RATE)) throw e
                    recordFailure(c, request, uri, child.title, key, if(e is CacheProblem) e.args.map(Any::toString) else emptyList())
                }
            }
            return
        }
        transferWithRetries(c, request)
    }
    private suspend fun transferWithRetries(c: Context, request: CacheDownload) {
        repeat(3) { attempt ->
            if (!networkAllowed(c, request.automatic)) throw WaitForNetwork()
            try {
                coroutineScope {
                    val watch = launch {
                        while (isActive) {
                            delay(1000)
                            if (!networkAllowed(c,request.automatic)) throw WaitForNetwork()
                            check(Auth.account(c)?.id == request.account) { throw CacheProblem(Lang.Key.CACHE_ACCOUNT_CHANGED) }
                        }
                    }
                    try { transferTrack(c,request) } finally { watch.cancelAndJoin() }
                }
                return
            } catch (e: TimeoutCancellationException) {
                currentCoroutineContext().ensureActive()
                if (attempt == 2) throw CacheProblem(Lang.Key.CACHE_TIMEOUT)
                progress(request,Lang.Key.CACHE_RETRYING,attempt+1,2)
                delay(if (attempt == 0) 2000 else 5000)
            } catch (e: CancellationException) { throw e }
            catch (e: WaitForNetwork) { throw e }
            catch (e: Exception) {
                if (DownloadRecoveryPolicy.noSpace(e.message.orEmpty())) throw CacheProblem(Lang.Key.CACHE_NO_SPACE)
                val retryable = when(e) {
                    is SpotiPukLocalDl.Problem -> e.retryable
                    is CacheProblem -> e.key == Lang.Key.CACHE_API_HTTP && (e.args.firstOrNull() as? Int ?: 0) >= 500
                    else -> e is IOException
                }
                if (!retryable || attempt == 2) throw e
                progress(request,Lang.Key.CACHE_RETRYING,attempt+1,2)
                delay(if (attempt == 0) 2000 else 5000)
            }
        }
    }
    private suspend fun transferTrack(c: Context, request: CacheDownload) {
        val a = account(c)
        spotifyLink(request.uri)
        check(storageUsed(c) < limitMb(c) * MIB) { throw CacheProblem(Lang.Key.CACHE_NO_SPACE) }
        val dir = root(c, a)
        progress(request, Lang.Key.CACHE_CREATING)
        withTimeout(20 * 60_000L) {
            val row = Spotify.track(c, request.uri) ?: throw CacheProblem(Lang.Key.CACHE_LOCAL_TRACKS)
            check(account(c) == a) { throw CacheProblem(Lang.Key.CACHE_ACCOUNT_CHANGED) }
            check(row.uri == request.uri && row.name.isNotBlank() && row.artists.isNotBlank()) { throw CacheProblem(Lang.Key.CACHE_LOCAL_TRACKS) }
            val available = limitMb(c) * MIB - storageUsed(c)
            val estimated = estimatedTrackStorage(row.durationMs)
            check(estimated <= available) { throw CacheProblem(Lang.Key.CACHE_NO_SPACE) }
            val maxAudio = minOf(estimated - 2 * MIB - 65536, available - 2 * MIB - 65536)
            check(maxAudio > 0) { throw CacheProblem(Lang.Key.CACHE_NO_SPACE) }
            val localTrack = SpotiPukLocalDl.Track(row.name, row.artists.split(", ").filter(String::isNotBlank),
                row.albumName, row.imageUrl, row.durationMs)
            val spotifyId = requireNotNull(trackId(request.uri))
            val destination = File(dir, spotifyId)
            if (destination.exists()) destination.deleteRecursively()
            val temp = File(dir, ".$spotifyId.part").apply {
                check(!exists() || deleteRecursively()) { throw CacheProblem(Lang.Key.CACHE_SAVE_FAILED) }
                check(mkdirs()) { throw CacheProblem(Lang.Key.CACHE_SAVE_FAILED) }
            }
            val workRoot = File(c.cacheDir, "spotipukdl-work").apply { mkdirs() }
            workRoot.listFiles().orEmpty().filter { it.isDirectory }.forEach { it.deleteRecursively() }
            val work = File(workRoot, java.util.UUID.randomUUID().toString()).apply { mkdirs() }
            try {
                coroutineScope {
                    val accountWatch = launch {
                        while (isActive) {
                            delay(1000)
                            check(account(c) == a) { throw CacheProblem(Lang.Key.CACHE_ACCOUNT_CHANGED) }
                        }
                    }
                    try {
                        progress(request, Lang.Key.CACHE_LOCAL_PREPARING)
                        val result = SpotiPukLocalDl.download(c, localTrack, work, maxAudio, quality(c, request.automatic),
                            onSearch = {progress(request,Lang.Key.CACHE_LOCAL_SEARCHING)}) { bytes ->
                            progress(request, Lang.Key.CACHE_LOCAL_PROGRESS, bytes / 1024)
                        }
                        currentCoroutineContext().ensureActive()
                        check(account(c) == a) { throw CacheProblem(Lang.Key.CACHE_ACCOUNT_CHANGED) }
                        check(storageUsed(c) + result.audio.length() + (result.cover?.size ?: 0) + 65536 <= limitMb(c) * MIB) { throw CacheProblem(Lang.Key.CACHE_NO_SPACE) }
                        check(result.audio.renameTo(File(temp, "audio.mp3"))) { throw CacheProblem(Lang.Key.CACHE_SAVE_FAILED) }
                        result.cover?.let { File(temp, "cover").writeBytes(it) }
                        File(temp, "metadata.json").writeText(JSONObject().put("id", spotifyId).put("title", localTrack.name)
                            .put("artist", localTrack.artists.joinToString(", ")).put("album", localTrack.album)
                            .put("albumUri", row.albumUri).put("durationMs", result.durationMs)
                            .put("audioBytes", File(temp, "audio.mp3").length()).put("sha256", AudioIntegrity.sha256(File(temp,"audio.mp3"))).put("source", result.source.toString()).toString())
                        check(storageUsed(c) <= limitMb(c) * MIB) { throw CacheProblem(Lang.Key.CACHE_NO_SPACE) }
                        currentCoroutineContext().ensureActive()
                        check(temp.renameTo(destination)) { throw CacheProblem(Lang.Key.CACHE_SAVE_FAILED) }
                        DownloadDiagnostics.record(c, DownloadDiagnostics.Event.DOWNLOAD_DONE)
                        corrupted.value = corrupted.value - request.uri
                        revision.value++
                    } finally { accountWatch.cancelAndJoin() }
                }
            } finally { work.deleteRecursively(); temp.deleteRecursively() }
        }
    }
}
