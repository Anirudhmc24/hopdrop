package com.hopdrop.app.ui

import android.graphics.BitmapFactory
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.hopdrop.app.Session
import com.hopdrop.app.SessionState
import com.hopdrop.app.core.BrowserPage
import com.hopdrop.app.core.SharedFile
import kotlinx.coroutines.launch
import java.io.IOException

/** Two connected phones. Pick from the other phone to download, or from this one to send. */
@Composable
fun BrowseScreen(state: SessionState) {
    val peer = state.peerName.orEmpty()
    val scope = rememberCoroutineScope()
    var mine by remember { mutableStateOf(false) }
    var confirmStop by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf("") }
    BackHandler { confirmStop = true }

    Column(Modifier.fillMaxSize().safeDrawingPadding()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                if (state.peerOnline) "Connected to $peer" else "Reconnecting to $peer",
                Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold,
            )
            TextButton(onClick = { confirmStop = true }) { Text("Disconnect") }
        }
        TabRow(selectedTabIndex = if (mine) 1 else 0) {
            Tab(selected = !mine, onClick = { mine = false }, text = { Text("Other phone") })
            Tab(selected = mine, onClick = { mine = true }, text = { Text("This phone") })
        }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            if (mine) {
                Pane(
                    cacheName = "mine", action = "Send", load = { Session.myFiles() }, thumbnail = { Session.myThumbnail(it) },
                    empty = "No photos are shared from this phone yet.", canChangeAccess = true,
                ) { files ->
                    scope.launch {
                        note = if (Session.send(files)) "Sending ${count(files.size)}. Progress shows on the other phone."
                        else "The other phone did not answer. Please try again."
                    }
                }
            } else {
                Pane(
                    cacheName = "theirs/$peer", action = "Download", load = { Session.theirFiles() }, thumbnail = { Session.theirThumbnail(it) },
                    empty = "The other phone has not shared any photos. On that phone, open This phone and tap Change access.", canChangeAccess = false,
                ) { files ->
                    note = ""
                    Session.download(files)
                }
            }
        }
        TransferBar(state, note)
    }

    if (confirmStop) {
        AlertDialog(
            onDismissRequest = { confirmStop = false },
            title = { Text("Disconnect?") },
            text = { Text("The phones stop sharing. Files that already arrived are kept.") },
            confirmButton = { TextButton(onClick = { confirmStop = false; Session.stop() }) { Text("Disconnect") } },
            dismissButton = { TextButton(onClick = { confirmStop = false }) { Text("Stay connected") } },
        )
    }
}

@Composable
private fun Pane(
    cacheName: String,
    action: String,
    load: suspend () -> List<SharedFile>,
    thumbnail: suspend (Int) -> ByteArray?,
    empty: String,
    canChangeAccess: Boolean,
    onAction: (List<SharedFile>) -> Unit,
) {
    val context = LocalContext.current
    var refresh by remember { mutableStateOf(0) }
    var items by remember { mutableStateOf<List<SharedFile>?>(null) }
    var problem by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf<Map<String, SharedFile>>(emptyMap()) }
    var filter by remember { mutableStateOf(Filter.All) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { refresh++ }

    LaunchedEffect(refresh) {
        problem = false
        try { items = load() } catch (e: IOException) { problem = true }
    }
    val describe = { f: SharedFile -> GridItem("$cacheName/${f.id}/${f.size}", f.name, f.mime.startsWith("video/"), f.durationMs) }
    val shown = remember(items, filter) { items.orEmpty().filter { filter.accepts(it.mime.startsWith("video/")) } }

    Column(Modifier.fillMaxSize()) {
        FilterRow(filter, { filter = it }) {
            TextButton(onClick = { refresh++ }) { Text("Refresh") }
        }
        Row(Modifier.padding(horizontal = 8.dp)) {
            val all = shown.isNotEmpty() && shown.all { describe(it).key in selected }
            if (shown.isNotEmpty()) TextButton(onClick = {
                selected = if (all) emptyMap() else selected + shown.associateBy { describe(it).key }
            }) { Text(if (all) "Clear" else "Select all ${shown.size}") }
            if (canChangeAccess) TextButton(onClick = {
                if (Permissions.hasFullGallery(context)) context.openAppSettings() else ask.launch(Permissions.gallery)
            }) { Text("Change access") }
        }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            when {
                problem -> Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("Could not load the photos. Check that the phones are close together.")
                    Button(onClick = { refresh++ }) { Text("Try again") }
                }
                items == null -> Text("Loading photos", Modifier.padding(24.dp))
                shown.isEmpty() -> Text(if (items.orEmpty().isEmpty()) empty else "Nothing here.", Modifier.padding(24.dp))
                else -> PhotoGrid(
                    shown, describe, selected.keys,
                    onToggle = { f, on ->
                        val key = describe(f).key
                        selected = if (on) selected + (key to f) else selected - key
                    },
                    load = { f -> thumbnail(f.id)?.let { BitmapFactory.decodeByteArray(it, 0, it.size) } },
                )
            }
        }
        if (selected.isNotEmpty()) {
            Button(
                onClick = { onAction(selected.values.toList()); selected = emptyMap() },
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp).heightIn(min = 56.dp),
            ) { Text("$action ${selected.size} (${BrowserPage.formatSize(selected.values.sumOf { it.size })})") }
        }
    }
}

/** Progress of files arriving on this phone, and a count of what the other phone took. */
@Composable
private fun TransferBar(state: SessionState, note: String) {
    val done = state.receivedFiles + state.failed.size
    val active = done < state.totalFiles
    Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (active) {
            val fraction = if (state.totalBytes > 0) (state.receivedBytes.toFloat() / state.totalBytes).coerceIn(0f, 1f) else 0f
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("Saving ${done + 1} of ${state.totalFiles} to this phone, ${speed(state.bytesPerSecond)}", Modifier.weight(1f))
                TextButton(onClick = { Session.cancelDownloads() }) { Text("Cancel") }
            }
            LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
        } else if (state.receivedFiles > 0) {
            Text("${count(state.receivedFiles)} saved in Pictures/Hopdrop or Movies/Hopdrop. Exact copies.")
        }
        if (state.failed.isNotEmpty()) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("${count(state.failed.size)} did not arrive. ${state.message}", Modifier.weight(1f), color = MaterialTheme.colorScheme.error)
                TextButton(onClick = { Session.retryDownloads() }) { Text("Try again") }
            }
        }
        if (state.sentFiles > 0) {
            Text("Other phone has ${count(state.sentFiles)} from this one (${BrowserPage.formatSize(state.sentBytes)}).")
        } else if (note.isNotEmpty()) Text(note)
    }
}
