package com.pulsemix.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.DragHandle
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.PlaylistAdd
import androidx.compose.material.icons.rounded.PlaylistPlay
import androidx.compose.material.icons.rounded.Shuffle
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.pulsemix.app.PlayerViewModel
import com.pulsemix.app.data.Track

/**
 * Contenu d'une playlist : ses morceaux dans l'ordre, lecture à partir de
 * n'importe lequel, réordonnancement à la poignée, renommage, et sélection
 * multiple par appui long (retirer, lire, lire ensuite, copier ailleurs).
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun PlaylistDetailScreen(vm: PlayerViewModel, name: String, onBack: () -> Unit) {
    val playlists by vm.playlists.collectAsStateWithLifecycle()
    val tracks by vm.tracks.collectAsStateWithLifecycle()
    var currentName by remember { mutableStateOf(name) }
    val playlist = playlists.firstOrNull { it.name == currentName }
    var selected by remember { mutableStateOf(setOf<Int>()) }
    var showAddTo by remember { mutableStateOf(false) }
    var showRename by remember { mutableStateOf(false) }
    var confirmRemove by remember { mutableStateOf(false) }

    BackHandler { if (selected.isNotEmpty()) selected = emptySet() else onBack() }

    // Playlist supprimée entre-temps (autre écran) : retour à la liste
    if (playlist == null) {
        LaunchedEffect(Unit) { onBack() }
        return
    }
    val uris = playlist.uris
    val byUri = remember(tracks) { tracks.associateBy { it.uri } }
    // Morceaux présents dans la bibliothèque, avec leur rang dans la playlist
    val rows: List<Pair<Int, Track>> = remember(uris, byUri) {
        uris.mapIndexedNotNull { i, u -> byUri[u]?.let { i to it } }
    }
    val playable = rows.map { it.second }
    val missing = uris.size - rows.size
    LaunchedEffect(uris) { selected = selected.filter { it in uris.indices }.toSet() }
    val picked = rows.filter { it.first in selected }

    if (showRename) {
        var newName by remember { mutableStateOf(currentName) }
        var taken by remember { mutableStateOf(false) }
        AlertDialog(
            onDismissRequest = { showRename = false },
            title = { Text("Renommer la playlist") },
            text = {
                OutlinedTextField(
                    value = newName,
                    onValueChange = { newName = it; taken = false },
                    label = { Text("Nom") },
                    singleLine = true,
                    supportingText = if (taken) {
                        { Text("Ce nom est déjà pris.") }
                    } else null
                )
            },
            confirmButton = {
                Button(enabled = newName.isNotBlank(), onClick = {
                    val n = newName.trim()
                    if (n == currentName) showRename = false
                    else if (vm.renamePlaylist(currentName, n)) {
                        currentName = n
                        showRename = false
                    } else taken = true
                }) { Text("Renommer") }
            },
            dismissButton = { TextButton(onClick = { showRename = false }) { Text("Annuler") } }
        )
    }
    if (showAddTo) {
        AddToPlaylistDialog(
            count = picked.size,
            playlists = playlists.filter { it.name != currentName },
            onPick = { target ->
                vm.addToPlaylist(target, picked.map { it.second })
                showAddTo = false
                selected = emptySet()
            },
            onDismiss = { showAddTo = false }
        )
    }
    if (confirmRemove) {
        ConfirmBatchDialog(
            title = if (picked.size <= 1) "Retirer 1 morceau ?"
            else "Retirer ${picked.size} morceaux ?",
            message = "Ils sont retirés de « $currentName » seulement : les fichiers " +
                "restent dans la bibliothèque.",
            confirmLabel = "Retirer",
            onConfirm = {
                vm.setPlaylistUris(currentName, uris.filterIndexed { i, _ -> i !in selected })
                selected = emptySet()
                confirmRemove = false
            },
            onDismiss = { confirmRemove = false }
        )
    }

    Column(Modifier.fillMaxSize().padding(16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) { Icon(Icons.Rounded.ArrowBack, "Retour") }
            Text(
                currentName,
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            IconButton(onClick = { showRename = true }) {
                Icon(Icons.Rounded.Edit, "Renommer")
            }
        }
        val totalMs = playable.sumOf { it.durationMs }
        Text(
            buildString {
                append("${uris.size} morceaux")
                if (totalMs > 0) append(" · ${totalMs / 60_000} min")
                if (missing > 0) append(" · $missing introuvable(s)")
            },
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.secondary
        )
        Spacer(Modifier.height(8.dp))
        if (selected.isEmpty()) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { vm.playTracks(playable) }, enabled = playable.isNotEmpty()) {
                    Icon(Icons.Rounded.PlayArrow, null)
                    Spacer(Modifier.width(4.dp))
                    Text("Lire")
                }
                OutlinedButton(
                    onClick = { vm.playTracks(playable.shuffled()) },
                    enabled = playable.size > 1
                ) {
                    Icon(Icons.Rounded.Shuffle, null)
                    Spacer(Modifier.width(4.dp))
                    Text("Aléatoire")
                }
                if (missing > 0) {
                    TextButton(onClick = {
                        vm.setPlaylistUris(currentName, uris.filter { it in byUri })
                    }) { Text("Retirer les introuvables") }
                }
            }
        } else {
            SelectionBar(
                count = picked.size,
                total = rows.size,
                onClose = { selected = emptySet() },
                onSelectAll = { selected = rows.map { it.first }.toSet() },
                actions = listOf(
                    SelectionAction("Lire", Icons.Rounded.PlayArrow) {
                        vm.playTracks(picked.map { it.second })
                        selected = emptySet()
                    },
                    SelectionAction("Lire ensuite", Icons.Rounded.PlaylistPlay) {
                        vm.playNext(picked.map { it.second })
                        selected = emptySet()
                    },
                    SelectionAction("Copier vers…", Icons.Rounded.PlaylistAdd) {
                        showAddTo = true
                    },
                    SelectionAction("Retirer", Icons.Rounded.Delete, destructive = true) {
                        confirmRemove = true
                    }
                )
            )
        }
        Spacer(Modifier.height(6.dp))

        if (rows.isEmpty()) {
            Text(
                if (uris.isEmpty()) "Playlist vide. Ajoute des morceaux depuis la " +
                    "bibliothèque (appui long, puis « En playlist… »)."
                else "Aucun de ses morceaux n'est dans la bibliothèque " +
                    "(fichiers déplacés ou supprimés ?).",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f)
            )
        }
        val selecting = selected.isNotEmpty()
        // Clés par OCCURRENCE (URI, suffixé pour un doublon) : une clé
        // « rang|URI » changeait à chaque échange — la ligne tenue sous le
        // doigt était recréée et le glisser s'arrêtait après une place.
        val rowKeys = remember(rows) {
            val seen = HashMap<String, Int>()
            rows.map { (_, t) ->
                val n = (seen[t.uri] ?: 0) + 1
                seen[t.uri] = n
                if (n == 1) t.uri else "${t.uri}#$n"
            }
        }
        // Bibliothèque À JOUR pour le geste en cours (lu au moment du pas)
        val byUriNow by androidx.compose.runtime.rememberUpdatedState(byUri)
        LazyColumn {
            itemsIndexed(
                rows,
                key = { i, r -> rowKeys.getOrNull(i) ?: "${r.second.uri}#i$i" }
            ) { pos, (idx, t) ->
                val isSel = idx in selected
                val toggle = { selected = if (isSel) selected - idx else selected + idx }
                Row(
                    Modifier
                        .fillMaxWidth()
                        .background(
                            if (isSel) MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)
                            else Color.Transparent
                        )
                        .combinedClickable(onLongClick = toggle) {
                            if (selecting) toggle() else vm.playTracks(playable, pos)
                        }
                        .padding(vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (selecting) SelectionCheck(isSel) { toggle() }
                    TrackArtwork(
                        uri = t.uri,
                        modifier = Modifier.size(40.dp),
                        corner = 8.dp,
                        targetPx = 96,
                        fallback = "🎵",
                        fallbackStyle = MaterialTheme.typography.titleMedium
                    )
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            t.title,
                            style = MaterialTheme.typography.bodyLarge,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            buildString {
                                if (t.artist.isNotBlank()) append(t.artist).append(" · ")
                                if (t.analyzed) append("${t.bpm} BPM · ${t.camelot}")
                                if (t.durationMs > 0) {
                                    append(" · %d:%02d".format(
                                        t.durationMs / 60_000, (t.durationMs / 1000) % 60
                                    ))
                                }
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    if (!selecting) {
                        // Poignée : glisser pour déplacer le morceau (même
                        // mécanique que la file de lecture)
                        var dragAccum by remember { mutableFloatStateOf(0f) }
                        var rowPos by remember { mutableStateOf(pos) }
                        rowPos = pos
                        Icon(
                            Icons.Rounded.DragHandle, "Déplacer",
                            tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f),
                            modifier = Modifier
                                .size(36.dp)
                                .pointerInput(currentName) {
                                    detectDragGestures(
                                        onDragStart = { dragAccum = 0f },
                                        onDrag = { change, amount ->
                                            change.consume()
                                            dragAccum += amount.y
                                            val step = 56.dp.toPx()
                                            while (dragAccum > step / 2 &&
                                                moveRow(vm, currentName, byUriNow, rowPos, +1)
                                            ) {
                                                rowPos++
                                                dragAccum -= step
                                            }
                                            while (dragAccum < -step / 2 &&
                                                moveRow(vm, currentName, byUriNow, rowPos, -1)
                                            ) {
                                                rowPos--
                                                dragAccum += step
                                            }
                                        }
                                    )
                                }
                        )
                    }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant)
            }
        }
    }
}

/**
 * Échange la ligne visible [pos] avec sa voisine ([dir] = ±1) dans la
 * playlist, en lisant l'état DU MOMENT (le geste dure, la liste change
 * sous le doigt). Les morceaux introuvables, invisibles, restent en place.
 * @return faux en bout de liste.
 */
private fun moveRow(
    vm: PlayerViewModel,
    name: String,
    byUri: Map<String, Track>,
    pos: Int,
    dir: Int
): Boolean {
    val uris = vm.playlists.value.firstOrNull { it.name == name }?.uris ?: return false
    val visible = uris.indices.filter { uris[it] in byUri }
    val from = visible.getOrNull(pos) ?: return false
    val to = visible.getOrNull(pos + dir) ?: return false
    val m = uris.toMutableList()
    m[from] = uris[to]
    m[to] = uris[from]
    vm.setPlaylistUris(name, m)
    return true
}
