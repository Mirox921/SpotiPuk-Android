package com.project.puk.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import com.project.puk.R
import com.project.puk.api.Card
import com.project.puk.api.TrackRow
import com.project.puk.core.Lang
import com.project.puk.player.PlaybackService
import com.project.puk.player.SpotiDlCache
import com.project.puk.ui.theme.EmberIcons

/** Same collection scaffold, navigation and playback callbacks as the online playlist. */
@Composable
internal fun OfflineCollectionScreen(route: ContentRoute, uri: String, onBack: () -> Unit,
    onPlay: (List<TrackRow>, Int) -> Unit, onTrackActions: (TrackRow) -> Unit) {
    val context = LocalContext.current
    val revision by SpotiDlCache.revision.collectAsState()
    var collection by remember(uri) { mutableStateOf<SpotiDlCache.Collection?>(null) }
    var rows by remember(uri) { mutableStateOf<List<TrackRow>>(emptyList()) }
    var loaded by remember(uri) { mutableStateOf(false) }
    var sort by remember { mutableStateOf(false) }
    val engine = PlaybackService.engine
    val playback = engine?.state?.collectAsState()?.value
    LaunchedEffect(uri, revision) {
        collection = SpotiDlCache.collections(context).firstOrNull { it.uri == uri }
        val saved = SpotiDlCache.saved(context).associateBy { it.item.uri }
        rows = collection?.tracks?.mapNotNull { saved[it]?.toTrackRow() }.orEmpty()
        loaded = true
    }
    val selected = collection
    val title = selected?.title ?: Lang.t(Lang.Key.JAM_PLAYLIST)
    val visible = sortedPlaylist(rows.filter { route.playlistQuery.isBlank() || "${it.name} ${it.artists} ${it.albumName}".contains(route.playlistQuery.trim(), true) }, route.playlistSort)
    val current = playback?.queue?.getOrNull(playback.index)
    val active = playback?.queueContext == uri
    val actions = selected?.let { cardActions(Card(uri, title, Lang.t(Lang.Key.CACHE_OFFLINE), it.imageUrl,
        if (uri.startsWith("spotify:album:")) "album" else "playlist"), onOpen = null) }
    TrackCollection(
        title = title,
        subtitle = if (selected == null) "" else listOfNotNull(
            selected.creator.takeIf { it.isNotBlank() },
            if (rows.size == selected.tracks.size) playlistCountLabel(rows, false, rows.size)
            else Lang.t(Lang.Key.CACHE_AVAILABLE_COUNT, rows.size, selected.tracks.size),
            "${rows.sumOf { it.durationMs } / 60000} ${Lang.t(Lang.Key.LIB_MIN_SHORT)}",
            Lang.t(Lang.Key.CACHE_OFFLINE),
        ).joinToString(" • "),
        imageUrl = selected?.imageUrl.orEmpty(), tracks = visible, scroll = route.scroll,
        empty = loaded && selected != null && rows.isEmpty(), onBack = onBack,
        onPlay = onPlay, onTrackActions = onTrackActions,
        searchQuery = route.playlistQuery, onSearchQuery = { route.playlistQuery = it },
        playing = active && playback?.playing == true, currentTrackUri = current?.uri,
        currentTrackPlaying = playback?.playing == true,
        onTogglePlayback = if (active && current != null) ({ engine?.togglePlayPause(); Unit }) else null,
        actions = {
            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp)) {
                IconButton(onClick = { sort = true }) { Icon(painterResource(R.drawable.ember_ctx_sort), Lang.t(Lang.Key.LIB_SORT_BY), Modifier.size(24.dp)) }
                actions?.let { IconButton(onClick = it) { Icon(EmberIcons.MoreVert, Lang.t(Lang.Key.LIB_PLAYLIST_ACTIONS)) } }
            }
        },
        footer = {
            if (!loaded) CircularProgressIndicator(Modifier.padding(16.dp))
            else if (selected == null) Text(Lang.t(Lang.Key.CACHE_COLLECTION_NOT_SAVED), Modifier.padding(20.dp))
        },
    )
    if (sort) EmberActionSheet(onDismissRequest = { sort = false }, heading = Lang.t(Lang.Key.LIB_SORT_BY), headingIcon = painterResource(R.drawable.ember_ctx_sort)) {
        PlaylistSort.entries.filter { it != PlaylistSort.ADDED }.forEach { order ->
            EmberSheetChoice(order.label, selected = route.playlistSort == order) { route.playlistSort = order; sort = false }
        }
    }
}
