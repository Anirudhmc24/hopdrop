package com.hopdrop.app.core

import java.io.IOException
import java.net.HttpURLConnection
import java.security.MessageDigest

/** Receives files on the joining Android phone, resuming after dropped connections. */
class Downloader(
    private val baseUrl: String,
    private val store: FileStore,
    private val connect: (String) -> HttpURLConnection,
    private val isCancelled: () -> Boolean = { false },
    private val giveUpAfterMs: Long = 60_000,
    private val retryDelayMs: Long = 1_000,
) {
    /** Fresh details with the exact size, which a phone's photo index can get wrong. */
    fun stat(id: Int): SharedFile = retrying { Protocol.decodeList(getText("stat/$id", 15_000)).single() }

    fun thumbnail(id: Int): ByteArray = request("t/$id", 15_000)

    fun list(): List<SharedFile> = Protocol.decodeList(getText("list", 15_000))

    /**
     * Saves [file] and confirms that it matches the original.
     * [onBytes] gets a negative count if a damaged copy is thrown away.
     */
    fun fetch(file: SharedFile, onBytes: (Long) -> Unit) {
        try {
            fetchOnce(file, onBytes)
        } catch (e: ChecksumException) {
            onBytes(-file.size)
            fetchOnce(file, onBytes)
        }
    }

    private fun fetchOnce(file: SharedFile, onBytes: (Long) -> Unit) {
        val pending = store.begin(Protocol.safeName(file.name), file.mime, file.size)
        var saved = false
        try {
            val digest = Protocol.newDigest()
            receive(file, pending, digest, onBytes)
            val expected = retrying { getText("sum/${file.id}", 600_000) }
            if (Protocol.hex(digest.digest()) != expected) {
                throw ChecksumException("${file.name} did not match the original")
            }
            pending.commit()
            saved = true
        } finally {
            if (!saved) pending.discard()
        }
    }

    private fun receive(file: SharedFile, pending: PendingFile, digest: MessageDigest, onBytes: (Long) -> Unit) {
        var position = 0L
        val buffer = ByteArray(Protocol.BUFFER_SIZE)
        var lastProgress = System.nanoTime()
        while (position < file.size) {
            if (isCancelled()) throw CancelledException()
            var connection: HttpURLConnection? = null
            try {
                connection = connect("$baseUrl/f/${file.id}")
                connection.connectTimeout = 5_000
                connection.readTimeout = 10_000
                connection.setRequestProperty("Accept-Encoding", "identity")
                connection.setRequestProperty("Range", "bytes=$position-")
                val code = connection.responseCode
                if (code == 404) throw GoneException("${file.name} is no longer on the other phone")
                if (code != 206) throw IOException("Unexpected reply $code")
                if (connection.getHeaderField("Content-Range") != "bytes $position-${file.size - 1}/${file.size}") {
                    throw IOException("Unexpected range")
                }
                val input = connection.inputStream
                while (position < file.size) {
                    if (isCancelled()) throw CancelledException()
                    val n = input.read(buffer, 0, minOf(buffer.size.toLong(), file.size - position).toInt())
                    if (n < 0) throw IOException("Connection dropped")
                    try {
                        pending.write(buffer, n)
                    } catch (e: IOException) {
                        throw StorageException("Could not save ${file.name}. Is storage full?", e)
                    }
                    digest.update(buffer, 0, n)
                    position += n
                    lastProgress = System.nanoTime()
                    onBytes(n.toLong())
                }
                input.read() // Reach the end, so the connection can be reused.
            } catch (e: StorageException) {
                connection?.disconnect()
                throw e
            } catch (e: CancelledException) {
                connection?.disconnect()
                throw e
            } catch (e: IOException) {
                connection?.disconnect()
                if (position < file.size) pauseOrGiveUp(lastProgress, e)
            }
        }
    }

    private fun <T> retrying(block: () -> T): T {
        val started = System.nanoTime()
        while (true) {
            if (isCancelled()) throw CancelledException()
            try {
                return block()
            } catch (e: IOException) {
                pauseOrGiveUp(started, e)
            }
        }
    }

    private fun pauseOrGiveUp(since: Long, cause: IOException) {
        if (cause is GoneException) throw cause
        if ((System.nanoTime() - since) / 1_000_000 > giveUpAfterMs) throw IOException("Lost the other phone", cause)
        try {
            Thread.sleep(retryDelayMs)
        } catch (e: InterruptedException) {
            throw CancelledException()
        }
    }

    fun getText(path: String, timeoutMs: Int): String = request(path, timeoutMs).toString(Charsets.UTF_8)

    private fun request(path: String, timeoutMs: Int): ByteArray {
        val connection = connect("$baseUrl/$path")
        connection.connectTimeout = 5_000
        connection.readTimeout = timeoutMs
        if (connection.responseCode == 404) throw GoneException("Not available on the other phone")
        if (connection.responseCode != 200) throw IOException("Unexpected reply ${connection.responseCode}")
        return connection.inputStream.use { it.readBytes() }
    }
}
