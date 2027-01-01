package com.hopdrop.app.ui

import android.graphics.Bitmap
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

enum class Filter(val label: String) {
    All("All"), Photos("Photos"), Videos("Videos");

    fun accepts(isVideo: Boolean) = this == All || isVideo == (this == Videos)
}

/** What a tile shows. [key] is unique across both phones, so it also names the cached thumbnail. */
data class GridItem(val key: String, val name: String, val isVideo: Boolean, val durationMs: Long)

private val thumbnails = object : LruCache<String, Bitmap>(48 * 1024 * 1024) {
    override fun sizeOf(key: String, value: Bitmap) = value.byteCount
}

@Composable
fun FilterRow(filter: Filter, onChange: (Filter) -> Unit, extra: @Composable () -> Unit) {
    Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Filter.entries.forEach { f ->
            FilterChip(selected = filter == f, onClick = { onChange(f) }, label = { Text(f.label) })
        }
        extra()
    }
}

@Composable
fun <T> PhotoGrid(
    items: List<T>,
    describe: (T) -> GridItem,
    selected: Set<String>,
    onToggle: (T, Boolean) -> Unit,
    load: suspend (T) -> Bitmap?,
) {
    LazyVerticalGrid(
        columns = GridCells.Adaptive(108.dp),
        modifier = Modifier.fillMaxSize().padding(horizontal = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        items(items, key = { describe(it).key }) { item ->
            val info = describe(item)
            Tile(info, info.key in selected, { onToggle(item, it) }, { load(item) })
        }
    }
}

@Composable
private fun Tile(item: GridItem, selected: Boolean, onToggle: (Boolean) -> Unit, load: suspend () -> Bitmap?) {
    val bitmap by produceState<Bitmap?>(thumbnails.get(item.key), item.key) {
        if (value == null) value = load()?.also { thumbnails.put(item.key, it) }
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
