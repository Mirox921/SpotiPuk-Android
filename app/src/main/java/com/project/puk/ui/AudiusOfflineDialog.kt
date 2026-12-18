package com.project.puk.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.project.puk.connect.Connect
import com.project.puk.player.AudiusOffline
import com.project.puk.player.PukPlayer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

@Composable
fun AudiusOfflineDialog(engine: PukPlayer, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val playback by engine.state.collectAsState()
    val activeDevice by Connect.clusterActiveDevice.collectAsState()
    var reference by remember { mutableStateOf(engine.current()?.takeIf { it.uri.startsWith("spotify:track:") }) }
    var query by remember { mutableStateOf(reference?.let { "${it.artist} ${it.title}" }.orEmpty()) }
    var results by remember { mutableStateOf<List<AudiusOffline.Track>>(emptyList()) }
    var lookup by remember { mutableStateOf<AudiusOffline.Lookup?>(null) }
    var saved by remember { mutableStateOf<List<AudiusOffline.Track>>(emptyList()) }
    var busy by remember { mutableStateOf(false) }
    var task by remember { mutableStateOf<Job?>(null) }
    var audit by remember { mutableStateOf<List<AudiusOffline.Lookup>>(emptyList()) }
    var status by remember { mutableStateOf("Выберите запись вручную. Каверы и ремиксы могут отличаться от Spotify. Лимит кэша 256 МБ.") }
    LaunchedEffect(Unit) {
        try { saved = AudiusOffline.saved(context) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (error: Exception) { status = error.message ?: "Не удалось прочитать кэш" }
    }
    val canPlay = !engine.jamSuppressesCheckpoints && (activeDevice.isBlank() || Connect.isLocalDevice(activeDevice))
    fun runTask(block: suspend () -> Unit) {
        busy = true
        task = scope.launch {
            try { block() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) {
                currentCoroutineContext().ensureActive()
                status = error.message ?: "Ошибка Audius"
            }
            finally { busy = false }
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Офлайн-тест Audius") },
        text = {
            Column(Modifier.heightIn(max = 520.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(status, style = MaterialTheme.typography.bodySmall)
                reference?.let { Text("Из Spotify · ${it.artist} — ${it.title} · ${it.durationMs / 1000} с", style = MaterialTheme.typography.bodySmall) }
                OutlinedTextField(query, { query = it }, label = { Text("Исполнитель и название") }, enabled = !busy, modifier = Modifier.fillMaxWidth())
                Button(enabled = !busy && query.isNotBlank(), onClick = {
                    val searchQuery = query
                    val searchReference = reference
                    results = emptyList()
                    lookup = null
                    runTask {
                        if (searchReference != null && searchQuery.trim() == "${searchReference.artist} ${searchReference.title}") {
                            val found = AudiusOffline.findMatches(context, searchReference)
                            lookup = found
                            results = found.tracks.take(30)
                            status = "Найдено ${found.tracks.size}: совпадений ${found.tracks.count { found.match(it).matched }}, похожих ${found.tracks.count { found.match(it) == AudiusOffline.Match.POSSIBLE_MATCH }}. ISRC Spotify ${if (found.isrc.isBlank()) "недоступен" else found.isrc}."
                        } else {
                            results = AudiusOffline.search(searchQuery)
                            status = "Найдено ${results.size}, скачивание доступно у ${results.count { it.downloadable }}. Совпадения не подтверждены."
                        }
                    }
                }) { Text(if (busy) "Подождите…" else "Найти в Audius") }
                if (busy) TextButton(onClick = {
                    task?.cancel()
                    status = "Операция отменена"
                }) { Text("Отменить операцию") }
                val spotifyQueue = playback.queue.filter { it.uri.startsWith("spotify:track:") }.take(10)
                if (spotifyQueue.isNotEmpty()) TextButton(enabled = !busy, onClick = {
                    audit = emptyList()
                    runTask {
                        for ((index, item) in spotifyQueue.withIndex()) {
                            status = "Проверка очереди ${index + 1}/${spotifyQueue.size} · ${item.title}"
                            audit = audit + AudiusOffline.findMatches(context, item)
                        }
                        val matched = audit.count { found -> found.tracks.any { found.match(it).matched } }
                        val possible = audit.count { found -> found.tracks.any { found.match(it) == AudiusOffline.Match.POSSIBLE_MATCH } }
                        val available = audit.count { found -> found.tracks.any { it.downloadable && found.match(it).matched } }
                        val possibleAvailable = audit.count { found -> found.tracks.any { it.downloadable && found.match(it) == AudiusOffline.Match.POSSIBLE_MATCH } }
                        val identified = audit.count { it.isrc.isNotBlank() }
                        status = "Проверено ${audit.size}: совпадений $matched, похожих $possible. Для скачивания: совпадений $available, похожих $possibleAvailable. ISRC получен у $identified треков. Похожие записи требуют проверки на слух."
                    }
                }) { Text("Проверить ${spotifyQueue.size} треков очереди") }
                audit.forEach { found ->
                    val item = found.reference
                    val matching = found.tracks.filter { found.match(it).matched }
                    val possible = found.tracks.count { found.match(it) == AudiusOffline.Match.POSSIBLE_MATCH }
                    TextButton(enabled = !busy, onClick = {
                        reference = item
                        query = "${item.artist} ${item.title}"
                        lookup = found
                        results = found.tracks.take(30)
                    }) { Text("${item.artist} — ${item.title}: ${matching.size} совп., $possible похожих, ${matching.count { it.downloadable }} для скачивания") }
                }
                if (saved.isNotEmpty()) {
                    Text("Сохранено на устройстве", style = MaterialTheme.typography.titleSmall)
                    if (!canPlay) Text("Для теста завершите Jam и выберите это устройство.")
                    saved.forEach { track ->
                        Text("${track.artist} — ${track.title}")
                        TextButton(enabled = !busy && canPlay, onClick = {
                            engine.playAudiusOffline(track.queueItem())
                            status = "Локальный файл Audius. Можно отключить интернет и повторить запуск."
                        }) { Text("Играть локальный файл") }
                        val isCurrent = playback.queue.getOrNull(playback.index)?.uri == track.queueItem().uri
                        val isUpcoming = playback.queue.any { it.uri == track.queueItem().uri } && !isCurrent
                        TextButton(enabled = !busy && !isUpcoming && (!isCurrent || canPlay), onClick = {
                            runTask {
                                if (engine.current()?.uri == track.queueItem().uri) engine.stop(keepLastLocal = true)
                                AudiusOffline.remove(context, track)
                                saved = AudiusOffline.saved(context)
                                status = "Файл удалён из тестового кэша"
                            }
                        }) { Text(if (isCurrent) "Остановить и удалить файл" else "Удалить файл") }
                    }
                }
                playback.queue.getOrNull(playback.index)?.takeIf { it.uri.startsWith("audius-offline:") }?.let {
                    Text("${if (playback.buffering) "Загрузка" else if (playback.playing) "Играет" else "Пауза"} · ${playback.positionMs / 1000} с / ${playback.durationMs / 1000} с")
                    playback.error?.let { error -> Text(error) }
                    TextButton(enabled = canPlay, onClick = engine::togglePlayPause) { Text("Пауза / продолжить") }
                }
                results.forEach { track ->
                    HorizontalDivider()
                    Text("${track.artist} — ${track.title}")
                    Text("${track.durationMs / 1000} с · Audius ${track.id}", style = MaterialTheme.typography.bodySmall)
                    reference?.let { Text((lookup?.match(track) ?: AudiusOffline.compare(it, track)).label, style = MaterialTheme.typography.bodySmall) }
                    val alreadySaved = saved.any { it.id == track.id }
                    TextButton(enabled = !busy && track.downloadable && !alreadySaved, onClick = {
                        runTask {
                            status = "Скачивание · ${track.title}"
                            val downloaded = AudiusOffline.download(context, track) { bytes, total ->
                                status = "Скачано ${bytes / 1024} КБ" + if (total > 0) " / ${total / 1024} КБ" else ""
                            }
                            saved = AudiusOffline.saved(context)
                            status = "Сохранено «${downloaded.title}». Длительность файла ${downloaded.durationMs / 1000} с."
                        }
                    }) { Text(if (alreadySaved) "Уже сохранено" else if (track.downloadable) "Скачать выбранную запись" else "Скачивание закрыто автором") }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Закрыть") } },
    )
}
