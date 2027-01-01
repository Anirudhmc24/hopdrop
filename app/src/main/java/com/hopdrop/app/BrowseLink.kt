package com.hopdrop.app

import android.content.Context
import com.hopdrop.app.core.CancelledException
import com.hopdrop.app.core.Downloader
import com.hopdrop.app.core.Invite
import com.hopdrop.app.core.Protocol
import com.hopdrop.app.core.ShareServer
import com.hopdrop.app.core.SharedFile
import com.hopdrop.app.core.StorageException
import com.hopdrop.app.media.GallerySource
import com.hopdrop.app.media.MediaSaver
import com.hopdrop.app.nearby.NearbyHub
import com.hopdrop.app.net.WifiHost
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Two phones that can look through each other's photos. Both run a server, and
 * each downloads straight from the other. Only the paired phone gets answers.
 */
internal class BrowseLink(
    private val context: Context,
    private val stop: AtomicBoolean,
    private val state: MutableStateFlow<SessionState>,
    val token: String = WifiHost.randomText(12),
    /** False until this phone's owner has agreed to connect. */
    private val approved: () -> Boolean = { true },
    private val open: (String) -> HttpURLConnection,
) {
    private data class Peer(val address: InetAddress, val baseUrl: String, val token: String)
    private class Batch { val cancelled = AtomicBoolean(false) }
    private class Queued(val file: SharedFile, val batch: Batch)

    private val myName = NearbyHub.deviceName(context)
    val source = GallerySource(context)
    val sent = AtomicLong()
    val received = AtomicLong()
    val ended = CompletableDeferred<Unit>()

    private val saver = MediaSaver(context)
    private val sentIds: MutableSet<Int> = ConcurrentHashMap.newKeySet()
    private val queue = Channel<Queued>(Channel.UNLIMITED)
    private val thumbnailSlots = Semaphore(6)
    private val lock = Any()
    private val failed = ArrayList<SharedFile>()
    private var batch = Batch()
    @Volatile private var peer: Peer? = null
    @Volatile private var lastSeen = 0L

    private val client = downloader { stop.get() }

    /** Looks up the address on every request, because it can change after a dropped link. */
    private fun downloader(cancelled: () -> Boolean) = Downloader("", saver, { path ->
        open((peer ?: throw IOException("Not connected")).baseUrl + path)
    }, cancelled)

    fun server(asHost: Boolean) = ShareServer(
        source, saver, token, myName,
        object : ShareServer.Listener {
            override fun onBytesSent(count: Int) { sent.addAndGet(count.toLong()) }
            override fun onFileSent(file: SharedFile) {
                if (sentIds.add(file.id)) state.update { it.copy(sentFiles = sentIds.size) }
            }
        },
        mayRead = { it == peer?.address },
        onHello = { hello -> if (asHost) greetGuest(hello) else hearFromHost(hello) },
        onOffer = { ids -> enqueue(ids.map { SharedFile(it, "", "", 0) }) },
    )

    /** One phone at a time. Another can only take over after this one has gone quiet. */
    private fun greetGuest(hello: ShareServer.Hello): String? = synchronized(lock) {
        if (!approved()) return null
        val current = peer
        if (current != null && current.token != hello.token && silentFor() < 15_000) return null
        if (hello.leaving) {
            if (current?.token == hello.token) ended.complete(Unit)
            return myName
        }
        peer = Peer(hello.from, "http://${hello.from.hostAddress}:${hello.port}/${hello.token}", hello.token)
        seen(hello.name)
        myName
    }

    private fun hearFromHost(hello: ShareServer.Hello): String? {
        if (hello.from != peer?.address) return null
        if (hello.leaving) ended.complete(Unit)
        return myName
    }

    fun setHost(invite: Invite) {
        peer = Peer(InetAddress.getByName(invite.host), invite.baseUrl, invite.token)
    }

    fun checkIn(port: Int) = seen(client.getText(helloPath(port), 5_000))

    private fun helloPath(port: Int) = "hello?port=$port&token=$token&name=${Protocol.encode(myName)}"

    fun sayGoodbye(port: Int) {
        if (peer == null) return
        try { client.getText(helloPath(port) + "&bye=1", 2_000) } catch (_: IOException) {}
    }

    private fun seen(name: String) {
        lastSeen = System.nanoTime()
        // Nothing may bring the screen back once the person has disconnected.
        state.update { if (stop.get()) it else it.copy(phase = Phase.Connected, peerName = name.ifBlank { "the other phone" }, peerOnline = true, pairing = null) }
    }

    private fun silentFor() = (System.nanoTime() - lastSeen) / 1_000_000

    suspend fun presenceLoop(port: Int, guest: Boolean) {
        while (true) {
            delay(3_000)
            if (guest) try { checkIn(port) } catch (_: IOException) {}
            val online = silentFor() < 12_000
            if (peer != null && state.value.peerOnline != online) state.update { it.copy(peerOnline = online) }
        }
    }

    fun theirFiles(): List<SharedFile> = client.list()

    suspend fun theirThumbnail(id: Int): ByteArray? = thumbnailSlots.withPermit {
        try { client.thumbnail(id) } catch (e: IOException) { null }
    }

    fun offer(files: List<SharedFile>) = files.chunked(400).forEach { part ->
        client.getText("offer?ids=" + part.joinToString(",") { it.id.toString() }, 10_000)
    }

    fun enqueue(files: List<SharedFile>): Unit = synchronized(lock) {
        val now = state.value
        if (now.receivedFiles + now.failed.size >= now.totalFiles) {
            // Everything before this has finished, so count from zero.
            received.set(0)
            failed.clear()
            state.update { it.copy(receivedFiles = 0, receivedBytes = 0, totalFiles = 0, totalBytes = 0, failed = emptyList(), message = "") }
        }
        if (batch.cancelled.get()) batch = Batch()
        state.update { it.copy(totalFiles = it.totalFiles + files.size, totalBytes = it.totalBytes + files.sumOf { f -> f.size }) }
        files.forEach { queue.trySend(Queued(it, batch)) }
    }

    fun cancelDownloads(): Unit = synchronized(lock) { batch.cancelled.set(true) }

    fun retryFailed(): Unit = synchronized(lock) {
        val again = failed.toList()
        failed.clear()
        state.update {
            it.copy(totalFiles = it.totalFiles - again.size, totalBytes = it.totalBytes - again.sumOf { f -> f.size },
                failed = emptyList(), message = "")
        }
        enqueue(again)
    }

    suspend fun downloadLoop() {
        for (next in queue) {
            val cancelled = { next.batch.cancelled.get() || stop.get() }
            var file = next.file
            var counted = 0L
            try {
                if (cancelled()) throw CancelledException()
                val downloader = downloader(cancelled)
                val exact = downloader.stat(file.id)
                state.update { it.copy(totalBytes = it.totalBytes + exact.size - file.size) }
                file = exact
                downloader.fetch(file) { n -> counted += n; received.addAndGet(n) }
                state.update { it.copy(receivedFiles = it.receivedFiles + 1) }
            } catch (e: CancelledException) {
                received.addAndGet(-counted)
                state.update { it.copy(totalFiles = it.totalFiles - 1, totalBytes = it.totalBytes - file.size) }
            } catch (e: IOException) {
                received.addAndGet(-counted)
                synchronized(lock) { failed.add(file) }
                state.update {
                    it.copy(failed = it.failed + file.name.ifEmpty { "a file" },
                        message = if (e is StorageException) e.message.orEmpty() else it.message)
                }
            }
        }
    }
}
