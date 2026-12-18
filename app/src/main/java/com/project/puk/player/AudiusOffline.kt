package com.project.puk.player

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import com.project.puk.core.Auth
import com.project.puk.api.Spotify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.Locale
import java.text.Normalizer

/** Experimental, explicitly selected Audius downloads. Spotify credentials never leave Spotify. */
object AudiusOffline {
    private const val API = "https://api.audius.co/v1"
    private const val MAX_FILE = 80L * 1024 * 1024
    private const val MAX_CACHE = 256L * 1024 * 1024
    private val downloads = Mutex()
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS)
        .callTimeout(3, TimeUnit.MINUTES).build()

    data class Track(val id: String, val title: String, val artist: String, val durationMs: Long, val downloadable: Boolean, val isrc: String = "") {
        fun queueItem() = PukPlayer.QueueItem(
            uri = "audius-offline:$id", title = title, artist = artist,
            albumUri = "", imageUrl = "", durationMs = durationMs,
        )
    }

    enum class Match(val label: String) {
        ISRC_MATCH("Совпал ISRC записи и длительность"),
        METADATA_MATCH("Совпали название, исполнитель и длительность"),
        POSSIBLE_MATCH("Похожая запись, исполнитель указан в названии — проверить на слух"),
        ISRC_MISMATCH("ISRC записей различается"),
        DIFFERENT_VERSION("Другая версия записи"),
        DIFFERENT("Название или исполнитель отличаются"),
        DURATION_MISMATCH("Длительность записи отличается"),
        UNKNOWN_DURATION("Длительность неизвестна"),
        ;

        val matched: Boolean get() = this == ISRC_MATCH || this == METADATA_MATCH
    }

    data class Lookup(val reference: PukPlayer.QueueItem, val tracks: List<Track>, val isrc: String = "", val artists: List<String> = emptyList()) {
        fun match(track: Track): Match = compare(reference, track, isrc, artists)
    }

    private fun normalized(value: String) = Normalizer.normalize(value.lowercase(Locale.ROOT), Normalizer.Form.NFKD)
        .replace(Regex("\\p{M}+"), "").replace("ё", "е").replace(Regex("['’]"), "")
        .replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim()

    private fun normalizedIsrc(value: String): String = value.replace(Regex("[-\\s]"), "").uppercase(Locale.ROOT)
        .takeIf { it.matches(Regex("[A-Z]{2}[A-Z0-9]{3}[0-9]{7}")) }.orEmpty()

    internal fun cleanTitle(value: String): String = value
        .replace(Regex("\\s*[\\[(](?:feat\\.?|ft\\.?|featuring)\\s+[^)\\]]*[)\\]]", RegexOption.IGNORE_CASE), "")
        .replace(Regex("\\s*[\\[(](?:official(?: audio| video| music video)?|lyrics?|audio|visuali[sz]er|hq|hd)[)\\]]", RegexOption.IGNORE_CASE), "")
        .replace(Regex("\\s+(?:feat\\.?|ft\\.?|featuring)\\s+[^\\[(]*", RegexOption.IGNORE_CASE), " ").trim()

    private fun versionWords(value: String): Set<String> = normalized(value).split(' ').filter {
        it in setOf("remix", "mix", "cover", "live", "acoustic", "instrumental", "karaoke", "edit", "slowed", "sped", "flip", "remaster", "remastered", "bootleg")
    }.toSet()

    /** Conservative metadata comparison. Matching metadata does not verify the recording itself. */
    internal fun compare(reference: PukPlayer.QueueItem, candidate: Track, isrc: String = "", artists: List<String> = emptyList()): Match {
        val sourceIsrc = normalizedIsrc(isrc)
        val candidateIsrc = normalizedIsrc(candidate.isrc)
        val sameIsrc = sourceIsrc.isNotBlank() && sourceIsrc == candidateIsrc
        if (sourceIsrc.isNotBlank() && candidateIsrc.isNotBlank() && !sameIsrc) return Match.ISRC_MISMATCH
        val artistNames = (artists + reference.artist).map(::normalized).filter(String::isNotBlank)
        val titleParts = candidate.title.split(Regex("\\s+[-–—:]\\s+"), limit = 2)
        val embeddedArtist = titleParts.size == 2 && normalized(titleParts[0]) in artistNames
        val title = if (embeddedArtist) titleParts[1] else candidate.title
        if (!sameIsrc && versionWords(reference.title) != versionWords(title)) return Match.DIFFERENT_VERSION
        if (!sameIsrc && normalized(cleanTitle(reference.title)) != normalized(cleanTitle(title))) return Match.DIFFERENT
        val sameArtist = normalized(candidate.artist) in artistNames
        if (!sameIsrc && !sameArtist && !embeddedArtist) return Match.DIFFERENT
        if (reference.durationMs <= 0 || candidate.durationMs <= 0) return Match.UNKNOWN_DURATION
        val tolerance = (reference.durationMs / 100).coerceIn(3_000, 5_000)
        if (kotlin.math.abs(reference.durationMs - candidate.durationMs) > tolerance) return Match.DURATION_MISMATCH
        return when {
            sameIsrc -> Match.ISRC_MATCH
            sameArtist -> Match.METADATA_MATCH
            else -> Match.POSSIBLE_MATCH
        }
    }

    internal fun parseTrack(json: JSONObject): Track {
        val id = json.getString("id")
        require(id.matches(Regex("[A-Za-z0-9_-]+"))) { "Некорректный ID Audius" }
        return Track(id, json.getString("title"), json.getJSONObject("user").getString("name"),
            json.optLong("offline_duration_ms", json.optLong("duration").coerceAtLeast(0) * 1000L),
            json.optBoolean("is_downloadable") && !json.optBoolean("is_download_gated"), normalizedIsrc(json.optString("isrc")))
    }

    private suspend fun <T> withResponse(url: String, block: suspend (Response) -> T): T = coroutineScope {
        val request = Request.Builder().url(url).header("User-Agent", "SpotiPuk-Audius-Test/1.0").build()
        val call = client.newCall(request)
        // Unconfined cancellation can interrupt a blocked socket read on the IO worker.
        val cancellation = launch(Dispatchers.Unconfined) {
            try { awaitCancellation() } finally { call.cancel() }
        }
        try { call.execute().use { block(it) } }
        catch (error: IOException) {
            currentCoroutineContext().ensureActive()
            throw error
        }
        finally { cancellation.cancel() }
    }

    private suspend fun json(url: String): JSONObject = withResponse(url) {
        if (!it.isSuccessful) throw IOException("Audius HTTP ${it.code}")
        JSONObject(it.body?.string() ?: throw IOException("Пустой ответ Audius"))
    }

    suspend fun search(query: String): List<Track> = withContext(Dispatchers.IO) {
        val data = json("$API/tracks/search?query=${Uri.encode(query.trim())}&limit=30").getJSONArray("data")
        (0 until data.length()).mapNotNull { runCatching { parseTrack(data.getJSONObject(it)) }.getOrNull() }
    }

    suspend fun findMatches(context: Context, reference: PukPlayer.QueueItem): Lookup = withContext(Dispatchers.IO) {
        val identity = Spotify.recordingIdentity(context, reference.uri)
        val tracks = linkedMapOf<String, Track>()
        val isrc = normalizedIsrc(identity?.isrc.orEmpty())
        if (isrc.matches(Regex("[A-Za-z]{2}[A-Za-z0-9]{3}[0-9]{7}"))) {
            val data = try {
                json("$API/tracks?isrc=${Uri.encode(isrc)}").optJSONArray("data")
            } catch (_: IOException) {
                currentCoroutineContext().ensureActive()
                null
            }
            for (index in 0 until (data?.length() ?: 0)) {
                val track = runCatching { parseTrack(requireNotNull(data).getJSONObject(index)) }.getOrNull() ?: continue
                tracks[track.id] = track
            }
        }
        val primaryArtist = identity?.artists?.firstOrNull() ?: reference.artist.substringBefore(", ")
        val title = cleanTitle(reference.title)
        val queries = listOf("${reference.artist} ${reference.title}", "$primaryArtist $title", title).distinct()
        for (query in queries) {
            currentCoroutineContext().ensureActive()
            search(query).forEach { tracks.putIfAbsent(it.id, it) }
        }
        val lookup = Lookup(reference, tracks.values.toList(), isrc, identity?.artists.orEmpty())
        lookup.copy(tracks = lookup.tracks.sortedWith(compareBy<Track> { lookup.match(it).ordinal }.thenByDescending { it.downloadable }))
    }

    private fun directory(context: Context, account: String = requireNotNull(Auth.account(context)?.id) { "Нужен вход в аккаунт" }): File {
        val hash = MessageDigest.getInstance("SHA-256").digest(account.toByteArray()).joinToString("") { "%02x".format(it) }
        return File(context.filesDir, "audius-test/$hash").apply { check(isDirectory || mkdirs()) { "Не удалось открыть кэш Audius" } }
    }

    suspend fun saved(context: Context): List<Track> = withContext(Dispatchers.IO) {
        directory(context).listFiles().orEmpty().filter { it.extension == "json" }.mapNotNull { metadata ->
            runCatching { parseTrack(JSONObject(metadata.readText())) }.getOrNull()
                ?.takeIf { File(metadata.parentFile, "${it.id}.audio").length() > 0 }
        }.sortedBy { it.title }
    }

    suspend fun localFile(context: Context, uri: String): File? = withContext(Dispatchers.IO) {
        if (!uri.startsWith("audius-offline:")) return@withContext null
        val id = uri.removePrefix("audius-offline:")
        if (!id.matches(Regex("[A-Za-z0-9_-]+"))) return@withContext null
        val dir = directory(context)
        val file = File(dir, "$id.audio")
        val metadata = File(dir, "$id.json")
        if (file.length() <= 0 || !metadata.isFile) return@withContext null
        val stored = runCatching { JSONObject(metadata.readText()) }.getOrNull() ?: return@withContext null
        if (stored.optLong("offline_size", file.length()) != file.length()) return@withContext null
        file
    }

    suspend fun remove(context: Context, track: Track) = downloads.withLock {
        withContext(Dispatchers.IO) {
            require(track.id.matches(Regex("[A-Za-z0-9_-]+")))
            val dir = directory(context)
            val audio = File(dir, "${track.id}.audio")
            check(!audio.exists() || audio.delete()) { "Не удалось удалить аудио" }
            val metadata = File(dir, "${track.id}.json")
            check(!metadata.exists() || metadata.delete()) { "Не удалось удалить описание" }
        }
    }

    suspend fun download(context: Context, selected: Track, onProgress: (Long, Long) -> Unit = { _, _ -> }): Track = downloads.withLock {
        withContext(Dispatchers.IO) {
            require(selected.id.matches(Regex("[A-Za-z0-9_-]+")))
            val account = requireNotNull(Auth.account(context)?.id) { "Нужен вход в аккаунт" }
            val dir = directory(context, account)
            val existing = saved(context).firstOrNull { it.id == selected.id }
            if (existing != null && localFile(context, existing.queueItem().uri) != null) return@withContext existing
            // Stale partial files can remain after a killed process. No other download holds this lock.
            dir.listFiles().orEmpty().filter { it.extension == "part" }.forEach { it.delete() }
            // Recheck author permissions immediately before downloading.
            val metadata = json("$API/tracks/${selected.id}").getJSONObject("data")
            val track = parseTrack(metadata)
            check(track.downloadable) { "Автор ограничил скачивание этой записи" }
            val used = dir.listFiles().orEmpty().filter { it.extension == "audio" && it.name != "${track.id}.audio" }.sumOf { it.length() }
            val remaining = (MAX_CACHE - used).coerceAtMost(MAX_FILE)
            check(remaining > 0) { "Лимит тестового кэша 256 МБ" }
            val temporary = File(dir, "${track.id}.part")
            val metadataTemp = File(dir, "${track.id}.json.part")
            try {
                withResponse("$API/tracks/${track.id}/download") { response ->
                    if (!response.isSuccessful) throw IOException("Скачивание Audius HTTP ${response.code}")
                    val body = response.body ?: throw IOException("Пустой аудиофайл")
                    val expected = body.contentLength()
                    check(expected <= remaining) { "Файл превышает лимит кэша" }
                    body.byteStream().use { input ->
                        temporary.outputStream().use { output ->
                            val buffer = ByteArray(32 * 1024)
                            var total = 0L
                            var lastProgress = 0L
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                val count = input.read(buffer)
                                if (count < 0) break
                                total += count
                                check(total <= remaining) { "Файл превышает лимит кэша" }
                                output.write(buffer, 0, count)
                                if (total - lastProgress >= 256 * 1024) {
                                    onProgress(total, expected)
                                    lastProgress = total
                                }
                            }
                            check(total > 0 && (expected < 0 || total == expected)) { "Аудиофайл загружен не полностью" }
                        }
                    }
                }
                val retriever = MediaMetadataRetriever()
                val duration = try {
                    retriever.setDataSource(temporary.absolutePath)
                    retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                } finally { retriever.release() }
                check(duration > 0) { "Audius вернул непригодный аудиофайл" }
                check(track.durationMs <= 0 || kotlin.math.abs(duration - track.durationMs) <= 5_000) { "Длительность загруженного файла отличается от описания Audius" }
                currentCoroutineContext().ensureActive()
                check(Auth.account(context)?.id == account) { "Аккаунт изменился" }
                metadata.put("offline_duration_ms", duration)
                metadata.put("offline_size", temporary.length())
                metadataTemp.writeText(metadata.toString())
                check(temporary.renameTo(File(dir, "${track.id}.audio"))) { "Не удалось сохранить аудио" }
                check(metadataTemp.renameTo(File(dir, "${track.id}.json"))) { "Не удалось сохранить описание" }
                track.copy(durationMs = duration)
            } finally {
                temporary.delete()
                metadataTemp.delete()
            }
        }
    }
}
