package com.project.puk.ui

import com.project.puk.core.Lang
import android.widget.Toast
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.project.puk.R
import com.project.puk.core.Auth
import com.project.puk.player.PlaybackService
import com.project.puk.player.SpotiDlCache
import com.project.puk.ui.theme.EmberIcons
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private fun bytesLabel(bytes: Long) = Lang.t(Lang.Key.CACHE_MEGABYTES, "%.1f".format(bytes / 1048576.0))

/** Collections are estimated before enqueuing their approved snapshot. */
@Composable
internal fun DownloadEntityAction(uri: String, title: String, imageUrl: String, onStarted: () -> Unit = {}) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val revision by SpotiDlCache.revision.collectAsState()
    val online by rememberInternetAvailable()
    val collection = uri.startsWith("spotify:playlist:") || uri.startsWith("spotify:album:")
    var cached by remember(uri) { mutableStateOf(false) }
    var loading by remember(uri) { mutableStateOf(false) }
    var error by remember(uri) { mutableStateOf<Exception?>(null) }
    var estimate by remember(uri) { mutableStateOf<SpotiDlCache.Estimate?>(null) }
    var available by remember(uri) { mutableStateOf(0L) }
    LaunchedEffect(uri, revision) { cached = !collection && SpotiDlCache.localFile(context, uri) != null }
    fun enqueue(approval: SpotiDlCache.Estimate? = null) {
        scope.launch {
        try {
            check(approval == null || Auth.account(context)?.id == approval.account) { Lang.t(Lang.Key.CACHE_ACCOUNT_CHANGED) }
            val accepted = SpotiDlCache.download(context, uri, title, imageUrl, approval = approval)
            Toast.makeText(context, if (accepted) Lang.t(Lang.Key.CACHE_ENQUEUED) else Lang.t(Lang.Key.CACHE_ALREADY_QUEUED), Toast.LENGTH_SHORT).show()
            estimate = null
            onStarted()
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { error = e }
        }
    }
    SheetAction(R.drawable.ember_ctx_download, when {
        cached -> Lang.t(Lang.Key.CACHE_TRACK_SAVED)
        loading -> Lang.t(Lang.Key.CACHE_ESTIMATING)
        uri.startsWith("spotify:playlist:") -> Lang.t(Lang.Key.CACHE_DOWNLOAD_PLAYLIST)
        uri.startsWith("spotify:album:") -> Lang.t(Lang.Key.CACHE_DOWNLOAD_ALBUM)
        else -> Lang.t(Lang.Key.CACHE_DOWNLOAD_TRACK)
    }, enabled = !cached && !loading && (online || !collection)) {
        error = null
        if (!collection) enqueue() else {
            loading = true
            scope.launch {
                try {
                    val result = SpotiDlCache.estimate(context, uri)
                    available = (SpotiDlCache.limitMb(context) * 1048576L - SpotiDlCache.used(context)).coerceAtLeast(0)
                    estimate = result
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { error = e }
                finally { loading = false }
            }
        }
    }
    error?.let { Text(SpotiDlCache.errorText(it), Modifier.padding(horizontal = 20.dp), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
    estimate?.let { size ->
        AlertDialog(onDismissRequest = { estimate = null }, title = { Text(Lang.t(if (uri.startsWith("spotify:album:")) Lang.Key.CACHE_CONFIRM_ALBUM else Lang.Key.CACHE_CONFIRM_PLAYLIST)) },
            text = { Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Artwork(size.imageUrl.ifBlank { imageUrl }, Modifier.size(64.dp))
                    Text(size.title.ifBlank { title }, style = MaterialTheme.typography.titleMedium, maxLines = 3, overflow = TextOverflow.Ellipsis)
                }
                Text(Lang.t(Lang.Key.CACHE_NEW_TRACKS, size.tracks))
                Text(Lang.t(Lang.Key.CACHE_SIZE_PROMPT, bytesLabel(size.bytes), bytesLabel(available)))
                Text(Lang.t(Lang.Key.CACHE_ESTIMATE_HINT), style = MaterialTheme.typography.bodySmall)
                if (size.bytes > available) Text(Lang.t(Lang.Key.CACHE_INCREASE_LIMIT), color = MaterialTheme.colorScheme.error)
            } },
            confirmButton = { TextButton(enabled = size.bytes <= available, onClick = { enqueue(size) }) { Text(Lang.t(Lang.Key.CACHE_DOWNLOAD)) } },
            dismissButton = { TextButton(onClick = { estimate = null }) { Text(Lang.t(Lang.Key.JAM_CANCEL)) } })
    }
}

@Composable
internal fun SpotiDlCacheDialog(onDismiss: () -> Unit) {
    val c = LocalContext.current
    val scope = rememberCoroutineScope()
    val revision by SpotiDlCache.revision.collectAsState()
    val notice by SpotiDlCache.status.collectAsState()
    val status = notice.text()
    val busy by SpotiDlCache.busy.collectAsState()
    val auto by SpotiDlCache.autoEnabled.collectAsState()
    val queued by SpotiDlCache.queuedCount.collectAsState()
    val failures by SpotiDlCache.failures.collectAsState()
    val corrupted by SpotiDlCache.corrupted.collectAsState()
    var used by remember { mutableStateOf(0L) }
    var saved by remember { mutableStateOf<List<SpotiDlCache.Saved>>(emptyList()) }
    var query by remember { mutableStateOf("") }
    var settings by remember { mutableStateOf(false) }
    var removing by remember { mutableStateOf<SpotiDlCache.Saved?>(null) }
    var error by remember { mutableStateOf<Exception?>(null) }
    val engine = PlaybackService.engine
    val playback = engine?.state?.collectAsState()?.value
    LaunchedEffect(Unit) { SpotiDlCache.initialize(c) }
    LaunchedEffect(revision) { used = SpotiDlCache.used(c); saved = SpotiDlCache.saved(c) }
    val tracks = saved
    val visible = tracks.filter { query.isBlank() || "${it.item.title} ${it.item.artist} ${it.album}".contains(query.trim(), ignoreCase = true) }
    fun play(index: Int) {
        if (engine == null || engine.jamSuppressesCheckpoints) {
            Toast.makeText(c, Lang.t(Lang.Key.CACHE_END_JAM), Toast.LENGTH_SHORT).show()
        } else runLocalQueueAction(c) { engine.playQueue(visible.map { it.item }, index) }
    }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = true)) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.fillMaxSize().safeDrawingPadding().imePadding()) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = onDismiss) { Icon(EmberIcons.ArrowBack, Lang.t(Lang.Key.JAM_BACK)) }
                    Text(Lang.t(Lang.Key.CACHE_TITLE), Modifier.weight(1f), style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    IconButton(onClick = { settings = true }) { Icon(EmberIcons.Settings, Lang.t(Lang.Key.CACHE_STORAGE_SETTINGS)) }
                }
                LazyColumn(Modifier.weight(1f).fillMaxWidth().clipToBounds(), contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 96.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    item(key = "storage") {
                        Card(shape = RoundedCornerShape(24.dp), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh)) {
                            Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                    Column(Modifier.weight(1f)) {
                                        Text(bytesLabel(used), style = MaterialTheme.typography.headlineMedium)
                                        Text(Lang.t(Lang.Key.CACHE_STORAGE_SUMMARY, SpotiDlCache.limitMb(c), saved.size), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                }
                                LinearProgressIndicator(progress = { (used.toFloat() / (SpotiDlCache.limitMb(c) * 1048576f)).coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
                                HorizontalDivider()
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                    Column(Modifier.weight(1f)) {
                                        Text(Lang.t(Lang.Key.CACHE_AUTO), style = MaterialTheme.typography.titleSmall)
                                        Text(Lang.t(Lang.Key.CACHE_AUTO_HINT), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                    Switch(checked = auto, onCheckedChange = { SpotiDlCache.setAutoEnabled(c, it) })
                                }
                                Text(Lang.t(Lang.Key.CACHE_SOURCE_HINT), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                    if (failures.isNotEmpty()) item(key = "failures") {
                        Surface(shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.errorContainer) {
                            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(Lang.t(Lang.Key.CACHE_PARTIAL,failures.size), style = MaterialTheme.typography.titleSmall)
                                failures.take(3).forEach { failure ->
                                    val key = runCatching { Lang.Key.valueOf(failure.key) }.getOrDefault(Lang.Key.CACHE_ERROR)
                                    val detail = if(key==Lang.Key.CACHE_API_HTTP && failure.args.isEmpty()) Lang.t(Lang.Key.CACHE_ERROR) else Lang.t(key,*failure.args.toTypedArray())
                                    Text("${failure.title} · $detail", style = MaterialTheme.typography.bodySmall)
                                }
                                TextButton(enabled = queued < 16, onClick = { scope.launch {
                                    try { SpotiDlCache.retryFailures(c) }
                                    catch (e: CancellationException) { throw e }
                                    catch (e: Exception) { error = e }
                                } }) { Text(Lang.t(Lang.Key.CACHE_RETRY_FAILED)) }
                                TextButton(onClick = { scope.launch {
                                    try { SpotiDlCache.clearFailures(c) }
                                    catch (e: CancellationException) { throw e }
                                    catch (e: Exception) { error = e }
                                } }) { Text(Lang.t(Lang.Key.CACHE_CLEAR_FAILURES)) }
                            }
                        }
                    }
                    if (busy || status.isNotBlank()) item(key = "progress") {
                        Surface(shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surfaceContainer) {
                            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(status, style = MaterialTheme.typography.bodySmall)
                                if (busy) {
                                    LinearProgressIndicator(Modifier.fillMaxWidth())
                                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                        Text(Lang.t(Lang.Key.CACHE_QUEUE_COUNT, queued), Modifier.weight(1f), style = MaterialTheme.typography.labelSmall)
                                        TextButton(onClick = SpotiDlCache::cancel) { Text(Lang.t(Lang.Key.CACHE_CANCEL_CURRENT)) }
                                    }
                                }
                            }
                        }
                    }
                    item(key = "search") {
                        TextField(query, { query = it }, modifier = Modifier.fillMaxWidth(), singleLine = true,
                            placeholder = { Text(Lang.t(Lang.Key.CACHE_SEARCH)) }, leadingIcon = { Icon(EmberIcons.Search, null) },
                            trailingIcon = if (query.isNotBlank()) { { IconButton(onClick = { query = "" }) { Icon(EmberIcons.Close, Lang.t(Lang.Key.JAM_CLEAR_SEARCH)) } } } else null,
                            shape = RoundedCornerShape(20.dp), colors = TextFieldDefaults.colors(unfocusedIndicatorColor = androidx.compose.ui.graphics.Color.Transparent, focusedIndicatorColor = androidx.compose.ui.graphics.Color.Transparent))
                    }
                    error?.let { message -> item(key = "error") { Text(SpotiDlCache.errorText(message), color = MaterialTheme.colorScheme.error) } }
                    if (visible.isEmpty()) item(key = "empty") {
                        Text(if (query.isNotBlank()) Lang.t(Lang.Key.JAM_NOTHING_FOUND) else Lang.t(Lang.Key.CACHE_EMPTY), Modifier.padding(vertical = 24.dp), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    itemsIndexed(visible, key = { _, entry -> entry.item.uri }) { index, entry ->
                        val current = playback?.let { it.queue.getOrNull(it.index)?.uri == entry.item.uri } == true
                        Surface(shape = RoundedCornerShape(20.dp), color = if (current) MaterialTheme.colorScheme.primaryContainer.copy(alpha = .35f) else MaterialTheme.colorScheme.surfaceContainer) {
                            Row(Modifier.fillMaxWidth().contextGesture(entry.item.title, { play(index) }, { removing = entry }).padding(12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                                Artwork(entry.item.imageUrl, Modifier.size(64.dp))
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                    Text(entry.item.title, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                    Text(entry.item.artist, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    Text("${entry.item.durationMs / 60000}:${"%02d".format(entry.item.durationMs / 1000 % 60)} · ${bytesLabel(entry.size)}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                                    if (entry.item.uri in corrupted) Text(Lang.t(Lang.Key.CACHE_DAMAGED), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                                }
                                if (entry.item.uri in corrupted) TextButton(onClick = { scope.launch {
                                    try { SpotiDlCache.download(c,entry.item.uri,entry.item.title,entry.item.imageUrl) }
                                    catch (e: CancellationException) { throw e }
                                    catch (e: Exception) { error = e }
                                } }) { Text(Lang.t(Lang.Key.CACHE_REPAIR)) }
                                else IconButton(onClick = { if (current && playback?.playing == true) engine?.togglePlayPause() else play(index) }) { Icon(if (current && playback?.playing == true) EmberIcons.Pause else EmberIcons.PlayArrow, if (current && playback?.playing == true) Lang.t(Lang.Key.JAM_PAUSE) else Lang.t(Lang.Key.SHEET_PLAY)) }
                            }
                        }
                    }
                }
            }
        }
    }
    if (settings) CacheStorageSettings(onDismiss = { settings = false })
    removing?.let { entry -> AlertDialog(onDismissRequest = { removing = null }, title = { Text(Lang.t(Lang.Key.CACHE_DELETE_TITLE)) },
        text = { Text(Lang.t(Lang.Key.CACHE_DELETE_BODY, entry.item.title, bytesLabel(entry.size))) }, confirmButton = { TextButton(enabled = !busy, onClick = {
            scope.launch {
                try {
                    if (engine?.current()?.uri == entry.item.uri) engine.stop(keepLastLocal = true)
                    SpotiDlCache.remove(c, entry.item.uri)
                    removing = null
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { error = e }
            }
        }) { Text(Lang.t(Lang.Key.JAM_DELETE)) } }, dismissButton = { TextButton(onClick = { removing = null }) { Text(Lang.t(Lang.Key.JAM_CANCEL)) } }) }
}

@Composable
private fun CacheStorageSettings(onDismiss: () -> Unit) {
    val c = LocalContext.current
    val scope = rememberCoroutineScope()
    var limit by remember { mutableStateOf(SpotiDlCache.limitMb(c).toString()) }
    var wifi by remember { mutableStateOf(SpotiDlCache.wifiOnly(c,false)) }
    var autoWifi by remember { mutableStateOf(SpotiDlCache.wifiOnly(c,true)) }
    var quality by remember { mutableIntStateOf(SpotiDlCache.quality(c,false)) }
    var autoQuality by remember { mutableIntStateOf(SpotiDlCache.quality(c,true)) }
    var saving by remember { mutableStateOf(false) }
    var verifying by remember { mutableStateOf(false) }
    var verification by remember { mutableStateOf<Int?>(null) }
    var error by remember { mutableStateOf<Exception?>(null) }
    AlertDialog(onDismissRequest = onDismiss, title = { Text(Lang.t(Lang.Key.CACHE_STORAGE)) }, text = {
        Column(Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedTextField(limit, { limit = it.filter(Char::isDigit) }, label = { Text(Lang.t(Lang.Key.CACHE_LIMIT_MB)) }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
            Text(Lang.t(Lang.Key.CACHE_LIMIT_HINT), style = MaterialTheme.typography.bodySmall)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(Lang.t(Lang.Key.CACHE_WIFI_ONLY),Modifier.weight(1f),style = MaterialTheme.typography.bodyMedium)
                Switch(wifi,{wifi=it},Modifier.semantics { contentDescription=Lang.t(Lang.Key.CACHE_WIFI_ONLY) })
            }
            CacheQualitySetting(Lang.t(Lang.Key.CACHE_QUALITY),quality,{quality=it})
            HorizontalDivider()
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(Lang.t(Lang.Key.CACHE_AUTO_WIFI_ONLY),Modifier.weight(1f),style = MaterialTheme.typography.bodyMedium)
                Switch(autoWifi,{autoWifi=it},Modifier.semantics { contentDescription=Lang.t(Lang.Key.CACHE_AUTO_WIFI_ONLY) })
            }
            CacheQualitySetting(Lang.t(Lang.Key.CACHE_AUTO_QUALITY),autoQuality,{autoQuality=it})
            TextButton(enabled = !verifying && !SpotiDlCache.busy.value,onClick = { scope.launch {
                verifying=true; error=null
                try { verification=SpotiDlCache.verifyFiles(c) }
                catch(e: CancellationException) {throw e}
                catch(e: Exception) {error=e}
                finally {verifying=false}
            } }) {Text(Lang.t(if(verifying) Lang.Key.CACHE_VERIFYING else Lang.Key.CACHE_VERIFY_FILES))}
            TextButton(onClick = { scope.launch {
                try { com.project.puk.player.DownloadDiagnostics.share(c) }
                catch(e: CancellationException) { throw e }
                catch(_: Exception) { Toast.makeText(c,Lang.t(Lang.Key.CACHE_DIAGNOSTICS_FAILED),Toast.LENGTH_LONG).show() }
            } }) { Text(Lang.t(Lang.Key.CACHE_DIAGNOSTICS)) }
            Text(Lang.t(Lang.Key.CACHE_DIAGNOSTICS_HINT),style=MaterialTheme.typography.bodySmall)
            verification?.let { Text(Lang.t(Lang.Key.CACHE_VERIFY_RESULT,it),style=MaterialTheme.typography.bodySmall) }
            error?.let { Text(SpotiDlCache.errorText(it), color = MaterialTheme.colorScheme.error) }
        }
    }, confirmButton = { TextButton(enabled=!saving,onClick = { scope.launch {
        saving=true;error=null
        try { SpotiDlCache.setDownloadSettings(c,wifi,autoWifi,quality,autoQuality,limit.toIntOrNull() ?: 0); onDismiss() }
        catch (e: CancellationException) {throw e}
        catch (e: Exception) { error = e }
        finally {saving=false}
    }
    }) { Text(Lang.t(Lang.Key.CACHE_SAVE)) } }, dismissButton = { TextButton(onClick = onDismiss) { Text(Lang.t(Lang.Key.JAM_CANCEL)) } })
}

@Composable
private fun CacheQualitySetting(title: String, value: Int, onChange: (Int) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Row(verticalAlignment=Alignment.CenterVertically) {
        Text(title,Modifier.weight(1f),style=MaterialTheme.typography.bodyMedium)
        Box {
            TextButton(onClick={expanded=true}) { Text(Lang.t(Lang.Key.CACHE_BITRATE,value)) }
            DropdownMenu(expanded=expanded,onDismissRequest={expanded=false}) {
                listOf(128,192,256).forEach { bitrate -> DropdownMenuItem(
                    text={Text(Lang.t(Lang.Key.CACHE_BITRATE,bitrate))},
                    onClick={onChange(bitrate);expanded=false}) }
            }
        }
    }
}

internal fun SpotiDlCache.Saved.toTrackRow(): com.project.puk.api.TrackRow = item.let { t ->
    com.project.puk.api.TrackRow(t.uri, t.uri.substringAfterLast(':'), t.title, t.artist, album, t.albumUri, t.imageUrl, t.durationMs)
}
