package com.hopdrop.app.ui

import android.graphics.Bitmap
import android.util.LruCache
import android.util.Size
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.hopdrop.app.core.BrowserPage
import com.hopdrop.app.media.Gallery
import com.hopdrop.app.media.GalleryItem
import com.hopdrop.app.media.Picked
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException

private enum class Filter(val label: String) { All("All"), Photos("Photos"), Videos("Videos") }

private val thumbnails = object : LruCache<String, Bitmap>(48 * 1024 * 1024) {
    override fun sizeOf(key: String, value: Bitmap) = value.byteCount
}

@Composable
fun PickerScreen(onBack: () -> Unit, onSend: (List<Picked>) -> Unit) {
    val context = LocalContext.current
    var allowed by remember { mutableStateOf(Permissions.hasGallery(context)) }
    var refresh by remember { mutableStateOf(0) }
    var items by remember { mutableStateOf<List<GalleryItem>?>(null) }
    var selected by remember { mutableStateOf<Map<String, GalleryItem>>(emptyMap()) }
    var filter by remember { mutableStateOf(Filter.All) }

    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        allowed = Permissions.hasGallery(context)
        refresh++
    }
    val files = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) onSend(uris.map { Gallery.describe(context, it) })
    }
    BackHandler(onBack = onBack)
    LaunchedEffect(Unit) { if (!allowed) ask.launch(Permissions.gallery) }
    LaunchedEffect(allowed, refresh) {
        if (allowed) items = withContext(Dispatchers.IO) { Gallery.load(context) }
    }

    Column(Modifier.fillMaxSize().safeDrawingPadding()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onBack) { Text("Back") }
            Text("Choose what to send", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            TextButton(onClick = { files.launch(arrayOf("*/*")) }) { Text("Other files") }
        }
        Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Filter.entries.forEach { f ->
                FilterChip(selected = filter == f, onClick = { filter = f }, label = { Text(f.label) })
            }
            if (allowed && !Permissions.hasFullGallery(context)) {
                TextButton(onClick = { ask.launch(Permissions.gallery) }) { Text("Allow more") }
            }
        }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            val shown = remember(items, filter) {
                items.orEmpty().filter {
                    filter == Filter.All || it.isVideo == (filter == Filter.Videos)
                }
            }
            when {
                !allowed -> Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("Allow access to photos and videos to choose them here. You can also use Other files.")
                    Button(onClick = { ask.launch(Permissions.gallery) }) { Text("Allow access") }
                    TextButton(onClick = { context.openAppSettings() }) { Text("Open Settings") }
                }
                items == null -> Text("Loading your gallery", Modifier.padding(24.dp))
                shown.isEmpty() -> Text("Nothing here yet.", Modifier.padding(24.dp))
                else -> LazyVerticalGrid(
                    columns = GridCells.Adaptive(108.dp),
                    modifier = Modifier.fillMaxSize().padding(horizontal = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    items(shown, key = { it.uri.toString() }) { item ->
                        val key = item.uri.toString()
                        Tile(item, key in selected) { on ->
                            selected = if (on) selected + (key to item) else selected - key
                        }
                    }
                }
            }
        }
        Button(
            onClick = { onSend(selected.values.map { Picked(it.uri, it.name, it.mime, fromGallery = true) }) },
            enabled = selected.isNotEmpty(),
            modifier = Modifier.fillMaxWidth().padding(16.dp).heightIn(min = 56.dp),
        ) {
            Text(
                if (selected.isEmpty()) "Tap photos or videos"
                else "Send ${selected.size} (${BrowserPage.formatSize(selected.values.sumOf { it.size })})"
            )
        }
    }
}

@Composable
private fun Tile(item: GalleryItem, selected: Boolean, onToggle: (Boolean) -> Unit) {
    val context = LocalContext.current
    val key = item.uri.toString()
    val bitmap by produceState<Bitmap?>(thumbnails.get(key), key) {
        if (value == null) value = withContext(Dispatchers.IO) {
            try {
                context.contentResolver.loadThumbnail(item.uri, Size(256, 256), null).also { thumbnails.put(key, it) }
            } catch (e: IOException) {
                null
            }
        }
    }
    Box(
        Modifier.aspectRatio(1f)
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .toggleable(value = selected, onValueChange = onToggle)
            .semantics { contentDescription = item.name }
    ) {
        bitmap?.let {
            Image(it.asImageBitmap(), contentDescription = null, modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        }
        if (item.isVideo) {
            Text(
                "%d:%02d".format(item.durationMs / 60_000, item.durationMs / 1_000 % 60),
                Modifier.align(Alignment.BottomEnd).padding(4.dp).background(Color(0xAA000000)).padding(horizontal = 4.dp),
                color = Color.White, style = MaterialTheme.typography.labelMedium,
            )
        }
        if (selected) {
            Box(Modifier.fillMaxSize().background(Color(0x66000000)).border(4.dp, MaterialTheme.colorScheme.primary))
            Text(
                "✓",
                Modifier.align(Alignment.TopEnd).padding(8.dp).background(MaterialTheme.colorScheme.primary).padding(horizontal = 8.dp, vertical = 2.dp),
                color = MaterialTheme.colorScheme.onPrimary, fontWeight = FontWeight.Bold,
            )
        }
    }
}
