package com.project.puk.player

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.UUID

internal data class CacheDownloadFailure(val uri: String, val title: String, val key: String, val args: List<String> = emptyList())

internal data class CacheDownload(
    val account: String, val uri: String, val title: String, val image: String,
    val automatic: Boolean, val expectedIds: List<String>, val approvedBytes: Long?,
    val endpoint: String, val label: String = "", val creator: String = "",
    val names: Map<String, String> = emptyMap(), val sizes: Map<String, Long> = emptyMap(),
    val id: String = UUID.randomUUID().toString(),
    val failures: List<CacheDownloadFailure> = emptyList(), val finished: Boolean = false,
)

/** One private atomic journal. Interrupted entries stay pending; completed audio is the checkpoint. */
internal class CacheDownloadStore(private val file: File) {
    @Synchronized fun entries(): List<CacheDownload> {
        if (!file.exists()) return emptyList()
        if (file.length() > 8 * 1024 * 1024) throw IOException("Download journal too large")
        val root = JSONObject(file.readText())
        require(root.getInt("version") == 1)
        val rows = root.getJSONArray("entries")
        require(rows.length() <= 48)
        return (0 until rows.length()).map { i ->
            val j = rows.getJSONObject(i)
            val ids = j.getJSONArray("tracks").let { a -> (0 until a.length()).map { a.getString(it) } }
            require(ids.size in 1..10000 && ids.all { it.matches(Regex("[A-Za-z0-9]{22}")) })
            val uri = j.getString("uri")
            require(uri.matches(Regex("spotify:(track|playlist|album):[A-Za-z0-9]{22}")))
            val names = j.optJSONObject("names") ?: JSONObject()
            val sizes = j.optJSONObject("sizes") ?: JSONObject()
            val failures = j.optJSONArray("failures") ?: JSONArray()
            CacheDownload(j.getString("account"), uri, j.getString("title"), j.optString("image"),
                j.getBoolean("automatic"), ids, j.optLong("approvedBytes").takeIf { it > 0 },
                j.getString("endpoint"), j.optString("label"), j.optString("creator"),
                names.keys().asSequence().associateWith { names.getString(it) },
                sizes.keys().asSequence().associateWith { sizes.getLong(it) },
                j.getString("id").also { UUID.fromString(it) },
                (0 until failures.length()).map { f -> failures.getJSONObject(f).let { failure ->
                    val args=failure.optJSONArray("args") ?: JSONArray()
                    CacheDownloadFailure(failure.getString("uri"),failure.getString("title"),failure.getString("key"),(0 until args.length()).map {args.getString(it)})
                } },
                j.optBoolean("finished"))
        }
    }
    @Synchronized fun change(block: (List<CacheDownload>) -> List<CacheDownload>) {
        val next = block(entries())
        require(next.count { !it.finished } <= 16)
        val retained = next.filterNot { it.finished } + next.filter { it.finished }.takeLast(32)
        val rows = JSONArray()
        retained.forEach { d ->
            rows.put(JSONObject().put("id", d.id).put("account", d.account).put("uri", d.uri).put("title", d.title)
                .put("image", d.image).put("automatic", d.automatic).put("tracks", JSONArray(d.expectedIds))
                .put("approvedBytes", d.approvedBytes).put("endpoint", d.endpoint).put("label", d.label)
                .put("creator", d.creator).put("names", JSONObject(d.names)).put("sizes", JSONObject(d.sizes))
                .put("finished", d.finished).put("failures", JSONArray(d.failures.map { f -> JSONObject()
                    .put("uri", f.uri).put("title", f.title).put("key", f.key).put("args",JSONArray(f.args)) })))
        }
        val bytes = JSONObject().put("version", 1).put("entries", rows).toString().toByteArray()
        require(bytes.size <= 8 * 1024 * 1024)
        check(file.parentFile!!.isDirectory || file.parentFile!!.mkdirs())
        val temp = File.createTempFile("download-journal", ".part", file.parentFile)
        try {
            temp.outputStream().use { it.write(bytes); it.fd.sync() }
            check(temp.renameTo(file))
        } finally { temp.delete() }
    }
    fun update(id: String, block: (CacheDownload) -> CacheDownload) = change { list -> list.map { if (it.id == id) block(it) else it } }
    fun remove(id: String) = change { list -> list.filterNot { it.id == id } }
}
