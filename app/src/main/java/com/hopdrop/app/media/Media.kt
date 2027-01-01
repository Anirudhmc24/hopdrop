package com.hopdrop.app.media

import android.Manifest
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.StatFs
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.Size
import com.hopdrop.app.core.FileSource
import com.hopdrop.app.core.FileStore
import com.hopdrop.app.core.PendingFile
import com.hopdrop.app.core.SharedFile
import com.hopdrop.app.core.StorageException
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream

data class GalleryItem(val uri: Uri, val name: String, val mime: String, val isVideo: Boolean, val size: Long, val durationMs: Long)

data class Picked(val uri: Uri, val name: String, val mime: String, val fromGallery: Boolean)

object Gallery {
    fun load(context: Context): List<GalleryItem> {
        val columns = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.MIME_TYPE,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DURATION,
            MediaStore.Files.FileColumns.MEDIA_TYPE,
        )
        val video = MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO
        val image = MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE
        val items = ArrayList<GalleryItem>()
        context.contentResolver.query(
            MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL),
            columns,
            "${MediaStore.Files.FileColumns.MEDIA_TYPE} IN ($image, $video) AND ${MediaStore.MediaColumns.IS_PENDING} = 0",
            null,
            "${MediaStore.MediaColumns.DATE_ADDED} DESC",
        )?.use { c ->
            while (c.moveToNext()) {
                val isVideo = c.getInt(5) == video
                val base = if (isVideo) MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                else MediaStore.Images.Media.EXTERNAL_CONTENT_URI
                items += GalleryItem(
                    uri = ContentUris.withAppendedId(base, c.getLong(0)),
                    name = c.getString(1) ?: "file",
                    mime = c.getString(2) ?: if (isVideo) "video/mp4" else "image/jpeg",
                    isVideo = isVideo,
                    size = c.getLong(3),
                    durationMs = c.getLong(4),
                )
            }
        }
        return items
    }

    /** Name and type of a file chosen in Android's file picker. */
    fun describe(context: Context, uri: Uri): Picked {
        var name: String? = null
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) name = it.getString(0)
        }
        val mime = context.contentResolver.getType(uri) ?: "application/octet-stream"
        return Picked(uri, name ?: "file", mime, fromGallery = false)
    }
}

/** Reads the chosen files exactly as they are stored. */
class MediaSource(context: Context, picked: List<Picked>) : FileSource {
    private val originals = Originals(context)
    private val byId = HashMap<Int, Picked>()

    /** Files that could not be read, such as cloud files that are not on this phone. */
    val skipped = ArrayList<String>()
    override val files: List<SharedFile>

    init {
        val ready = ArrayList<SharedFile>()
        picked.forEachIndexed { id, p ->
            val size = try {
                originals.descriptor(p).use { it.statSize }
            } catch (e: IOException) {
                -1L
            } catch (e: SecurityException) {
                -1L
            }
            if (size < 0) {
                skipped += p.name
            } else {
                byId[id] = p
                ready += SharedFile(id, p.name, p.mime, size)
            }
        }
        files = ready
    }

    override fun open(id: Int, offset: Long): InputStream =
        originals.open(byId[id] ?: throw IOException("No such file"), offset)

    override fun thumbnail(id: Int): ByteArray? = byId[id]?.let { originals.thumbnail(it.uri) }
}

/** Every photo and video this phone's owner has allowed Hopdrop to see. */
class GallerySource(private val context: Context) : FileSource {
    private val originals = Originals(context)
    @Volatile private var items: Map<Int, GalleryItem> = emptyMap()

    /** Looks again each time, so new photos show up after a refresh. */
    override val files: List<SharedFile>
        get() {
            val found = Gallery.load(context).filter { ContentUris.parseId(it.uri) <= Int.MAX_VALUE }
                .associateBy { ContentUris.parseId(it.uri).toInt() }
            items = found
            return found.map { (id, item) -> SharedFile(id, item.name, item.mime, item.size, item.durationMs) }
        }

    override fun find(id: Int): SharedFile? {
        val item = items[id] ?: return null
        return try {
            val size = originals.descriptor(item.picked()).use { it.statSize }
            if (size < 0) null else SharedFile(id, item.name, item.mime, size, item.durationMs)
        } catch (e: IOException) {
            null
        } catch (e: SecurityException) {
            null
        }
    }

    override fun open(id: Int, offset: Long): InputStream =
        originals.open(items[id]?.picked() ?: throw IOException("No such file"), offset)

    override fun thumbnail(id: Int): ByteArray? = items[id]?.let { originals.thumbnail(it.uri) }

    private fun GalleryItem.picked() = Picked(uri, name, mime, fromGallery = true)
}

/** Opens files without letting Android change them on the way. */
internal class Originals(private val context: Context) {
    private val resolver = context.contentResolver

    fun descriptor(p: Picked): ParcelFileDescriptor {
        if (p.fromGallery && context.checkSelfPermission(Manifest.permission.ACCESS_MEDIA_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            try {
                // Without this, Android removes the location saved in a photo.
                return raw(MediaStore.setRequireOriginal(p.uri))
            } catch (_: UnsupportedOperationException) {
            } catch (_: SecurityException) {
            }
        }
        return raw(p.uri)
    }

    private fun raw(uri: Uri): ParcelFileDescriptor {
        val file = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            // Without this, Android may convert HEVC or HDR video for this app.
            val options = Bundle().apply { putBoolean(MediaStore.EXTRA_ACCEPT_ORIGINAL_MEDIA_FORMAT, true) }
            resolver.openTypedAssetFileDescriptor(uri, "*/*", options)
        } else {
            resolver.openAssetFileDescriptor(uri, "r")
        }
        return file?.parcelFileDescriptor ?: throw IOException("Could not open the file")
    }

    fun open(picked: Picked, offset: Long): InputStream {
        val stream = ParcelFileDescriptor.AutoCloseInputStream(descriptor(picked))
        try {
            stream.channel.position(offset)
        } catch (e: IOException) {
            stream.close()
            throw e
        }
        return stream
    }

    fun thumbnail(uri: Uri): ByteArray? {
        return try {
            val bitmap = resolver.loadThumbnail(uri, Size(256, 256), null)
            ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.JPEG, 80, it) }.toByteArray()
        } catch (e: IOException) {
            null
        }
    }
}

/** Nothing to send. Used when this phone only wants to receive from an iPhone. */
object NoFiles : FileSource {
    override val files = emptyList<SharedFile>()
    override fun open(id: Int, offset: Long): InputStream = throw IOException("No such file")
    override fun thumbnail(id: Int): ByteArray? = null
}

/** Saves into the gallery: Pictures/Hopdrop, Movies/Hopdrop or Download/Hopdrop. */
class MediaSaver(context: Context) : FileStore {
    private val resolver = context.contentResolver

    override fun begin(name: String, mime: String, size: Long): PendingFile {
        @Suppress("DEPRECATION")
        val free = StatFs(Environment.getExternalStorageDirectory().path).availableBytes
        if (size > free) throw StorageException("Not enough free storage for $name")

        val volume = MediaStore.VOLUME_EXTERNAL_PRIMARY
        val downloads = MediaStore.Downloads.getContentUri(volume)
        val uri = when {
            mime.startsWith("image/") ->
                insert(MediaStore.Images.Media.getContentUri(volume), Environment.DIRECTORY_PICTURES, name, mime)
            mime.startsWith("video/") ->
                insert(MediaStore.Video.Media.getContentUri(volume), Environment.DIRECTORY_MOVIES, name, mime)
            else -> null
        } ?: insert(downloads, Environment.DIRECTORY_DOWNLOADS, name, mime)
            ?: throw StorageException("Could not save $name")

        val output = try {
            ParcelFileDescriptor.AutoCloseOutputStream(
                resolver.openFileDescriptor(uri, "w") ?: throw IOException("Could not open $name"))
        } catch (e: IOException) {
            resolver.delete(uri, null, null)
            throw StorageException("Could not save $name", e)
        }

        return object : PendingFile {
            override fun write(buffer: ByteArray, length: Int) = output.write(buffer, 0, length)

            override fun commit() {
                output.close()
                val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
                if (resolver.update(uri, done, null, null) != 1) throw StorageException("Could not save $name")
            }

            override fun discard() {
                try { output.close() } catch (_: IOException) {}
                resolver.delete(uri, null, null)
            }
        }
    }

    private fun insert(collection: Uri, folder: String, name: String, mime: String): Uri? {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, "$folder/Hopdrop")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        return try {
            resolver.insert(collection, values)
        } catch (e: IllegalArgumentException) {
            null
        } catch (e: IllegalStateException) {
            null
        }
    }
}
