package com.hopdrop.app

import android.content.Context
import android.os.Build
import com.hopdrop.app.core.CancelledException
import com.hopdrop.app.core.Downloader
import com.hopdrop.app.core.Invite
import com.hopdrop.app.core.LinkKind
import com.hopdrop.app.core.Paired
import com.hopdrop.app.core.ShareServer
import com.hopdrop.app.core.SharedFile
import com.hopdrop.app.core.StorageException
import com.hopdrop.app.media.MediaSaver
import com.hopdrop.app.media.MediaSource
import com.hopdrop.app.media.NoFiles
import com.hopdrop.app.media.Picked
import com.hopdrop.app.net.HotspotHost
import com.hopdrop.app.net.Link
import com.hopdrop.app.net.LinkHost
import com.hopdrop.app.net.WifiGuest
import com.hopdrop.app.net.WifiHost
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

enum class Phase { Idle, Preparing, Hosting, Joining, Receiving, Connected, Finished, Failed }

/** Two phones that found each other and are waiting for both owners to agree. */
data class Pairing(val name: String, val code: String, val accepted: Boolean)

data class SessionState(
    val phase: Phase = Phase.Idle,
    val message: String = "",
    val invite: Invite? = null,
    val is5GHz: Boolean = true,
    val offered: Int = 0,
    val skipped: List<String> = emptyList(),
    /** True once a browser on the other phone has loaded the page. */
    val pageOpened: Boolean = false,
    val sentFiles: Int = 0,
    val sentBytes: Long = 0,
    val receivedFiles: Int = 0,
    val receivedBytes: Long = 0,
    val totalFiles: Int = 0,
    val totalBytes: Long = 0,
    val bytesPerSecond: Long = 0,
    val failed: List<String> = emptyList(),
    /** Set when trying again with the same code is worth offering. */
    val retryInvite: Invite? = null,
    /** The files still missing, or empty for all of them. */
    val retryIds: Set<Int> = emptySet(),
    /** Set once two phones are browsing each other. */
    val peerName: String? = null,
    val peerOnline: Boolean = true,
    val pairing: Pairing? = null,
)

/** The one transfer session. It outlives the screen, so rotating or leaving the app is safe. */
object Session {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mutable = MutableStateFlow(SessionState())
    val state: StateFlow<SessionState> = mutable
    private var job: Job? = null
    private var cancelled = AtomicBoolean(false)
    @Volatile private var approval = CompletableDeferred<Unit>()
    @Volatile private var lastBrowse = false
    @Volatile private var browsing: BrowseLink? = null
    @Volatile private var lastPicked: List<Picked> = emptyList()

    /** Offers the same files again over a real hotspot, with a new code. */
    fun switchToHotspot(context: Context) =
        if (lastBrowse) hostBrowsing(context, hotspot = true) else host(context, lastPicked, hotspot = true)

    /** Opens the link and offers [picked]. An empty list means "receive from an iPhone". */
    fun host(context: Context, picked: List<Picked>, hotspot: Boolean = false) = launch(context, Phase.Preparing) { app, _ ->
        lastPicked = picked
        lastBrowse = false
        val source = if (picked.isEmpty()) NoFiles else MediaSource(app, picked)
        val skipped = (source as? MediaSource)?.skipped.orEmpty()
        if (picked.isNotEmpty() && source.files.isEmpty()) {
            throw IOException("Those files could not be opened. If they are in the cloud, download them first.")
        }
        val wifi: LinkHost = if (hotspot) HotspotHost(app) else WifiHost(app)
        var server: ShareServer? = null
        try {
            val link = wifi.start()
            val sent = AtomicLong()
            val received = AtomicLong()
            val sentIds: MutableSet<Int> = ConcurrentHashMap.newKeySet()
            // Short enough to type. The Wi-Fi password already keeps strangers out.
            val token = WifiHost.randomText(8)
            val running = ShareServer(source, MediaSaver(app), token, Build.MODEL, object : ShareServer.Listener {
                override fun onPageOpened() = mutable.update { it.copy(pageOpened = true) }
                override fun onBytesSent(count: Int) { sent.addAndGet(count.toLong()) }
                override fun onBytesReceived(count: Int) { received.addAndGet(count.toLong()) }
                override fun onFileSent(file: SharedFile) {
                    if (sentIds.add(file.id)) mutable.update { it.copy(sentFiles = sentIds.size) }
                }
                override fun onUploadFinished(name: String, ok: Boolean) = mutable.update {
                    if (ok) it.copy(receivedFiles = it.receivedFiles + 1) else it.copy(failed = it.failed + name)
                }
            })
            server = running
            bind(running, link)
            mutable.update {
                it.copy(
                    phase = Phase.Hosting,
                    invite = Invite(link.ssid, link.passphrase, link.address.hostAddress.orEmpty(), running.port, token, link.kind),
                    is5GHz = link.is5GHz,
                    offered = source.files.size,
                    totalBytes = source.files.sumOf { f -> f.size },
                    skipped = skipped,
                )
            }
            meter({ sent.get() + received.get() }) { speed ->
                copy(sentBytes = sent.get(), receivedBytes = received.get(), bytesPerSecond = speed)
            }
        } finally {
            server?.stop()
            withContext(NonCancellable) { wifi.stop() }
        }
    }

    /** The address can take a moment to appear on the new Wi-Fi interface. */
    private suspend fun bind(server: ShareServer, link: Link, port: Int? = null) {
        repeat(20) { attempt ->
            try {
                // A fixed port keeps the address easy to type. Fall back if another app has it.
                server.start(link.address, port ?: if (attempt % 2 == 0) 8080 else 0)
                return
            } catch (e: IOException) {
                delay(250)
            }
        }
        throw IOException("Could not start sharing. Please try again.")
    }

    fun receive(context: Context, invite: Invite, only: Set<Int> = emptySet()) = launch(context, Phase.Joining) session@{ app, stop ->
        val wifi = WifiGuest(app)
        try {
            val joined = wifi.join(invite)
            if (!joined) {
                mutable.update {
                    it.copy(
                        phase = Phase.Failed,
                        message = if (invite.kind == LinkKind.Hotspot) "Could not find the other phone. Keep both phones close, with the code still open on the other one."
                        else "Could not find the other phone. ${WifiGuest.USE_HOTSPOT}",
                        retryInvite = invite,
                    )
                }
                return@session
            }
            if (invite.browse) {
                browseAsGuest(app, stop, invite, wifi)
                return@session
            }
            val done = AtomicLong()
            val downloader = Downloader(invite.baseUrl, MediaSaver(app), wifi::open, stop::get)
            val files = firstList(downloader).filter { only.isEmpty() || it.id in only }
            mutable.update {
                it.copy(phase = Phase.Receiving, totalFiles = files.size, totalBytes = files.sumOf { f -> f.size })
            }
            coroutineScope {
                val meter = launch {
                    meter({ done.get() }) { speed -> copy(receivedBytes = done.get(), bytesPerSecond = speed) }
                }
                download(downloader, files, done)
                meter.cancelAndJoin()
            }
            mutable.update {
                it.copy(phase = Phase.Finished, retryInvite = if (it.failed.isEmpty()) null else invite, receivedBytes = done.get(), bytesPerSecond = 0)
            }
        } finally {
            withContext(NonCancellable) { wifi.leave() }
        }
    }

    /** Opens the link and lets the phone that scans the code browse this one, and the other way round. */
    fun hostBrowsing(context: Context, hotspot: Boolean = false) = launch(context, Phase.Preparing) { app, stop ->
        lastBrowse = true
        val wifi: LinkHost = if (hotspot) HotspotHost(app) else WifiHost(app)
        var server: ShareServer? = null
        try {
            val link = wifi.start()
            val pair = BrowseLink(app, stop, mutable) { URL(it).openConnection() as HttpURLConnection }
            val running = pair.server(asHost = true)
            server = running
            bind(running, link)
            browsing = pair
            mutable.update {
                it.copy(
                    phase = Phase.Hosting,
                    invite = Invite(link.ssid, link.passphrase, link.address.hostAddress.orEmpty(), running.port,
                        pair.token, link.kind, browse = true),
                    is5GHz = link.is5GHz,
                )
            }
            run(pair, running.port)
        } finally {
            browsing = null
            server?.stop()
            withContext(NonCancellable) { wifi.stop() }
        }
    }

    /** Starts what the two phones agreed on by touch or Bluetooth. Nothing is shared before [acceptPairing]. */
    fun connectNearby(context: Context, paired: Paired) {
        val agreed = CompletableDeferred<Unit>()
        approval = agreed
        val pairing = { Pairing(paired.name, paired.code, agreed.isCompleted) }
        if (paired.isHost) hostNearby(context, paired.invite, agreed, pairing) else joinNearby(context, paired.invite, agreed, pairing)
    }

    fun acceptPairing() {
        approval.complete(Unit)
        mutable.update { it.copy(pairing = it.pairing?.copy(accepted = true)) }
    }

    /** Makes the link while the owner is still deciding, which saves time. It answers nobody until they agree. */
    private fun hostNearby(context: Context, plan: Invite, agreed: CompletableDeferred<Unit>, pairing: () -> Pairing) =
        launch(context, Phase.Preparing, pairing) { app, stop ->
            val wifi = WifiHost(app, plan)
            var server: ShareServer? = null
            try {
                val link = wifi.start()
                val pair = BrowseLink(app, stop, mutable, plan.token, { agreed.isCompleted }) { URL(it).openConnection() as HttpURLConnection }
                val running = pair.server(asHost = true)
                server = running
                bind(running, link, plan.port)
                browsing = pair
                mutable.update { it.copy(phase = Phase.Hosting) }
                run(pair, running.port)
            } finally {
                browsing = null
                server?.stop()
                withContext(NonCancellable) { wifi.stop() }
            }
        }

    private fun joinNearby(context: Context, invite: Invite, agreed: CompletableDeferred<Unit>, pairing: () -> Pairing) =
        launch(context, Phase.Joining, pairing) { app, stop ->
            agreed.await()
            val wifi = WifiGuest(app)
            try {
                if (!wifi.joinNearby(invite)) {
                    throw IOException("Could not join the other phone. Check that Wi-Fi is on for both, or connect with a code and use hotspot mode.")
                }
                val host = wifi.hostAddress?.hostAddress ?: invite.host
                browseAsGuest(app, stop, invite.copy(host = host), wifi, attempts = 85,
                    noAnswer = "The other phone did not accept in time. Please try again.")
            } finally {
                withContext(NonCancellable) { wifi.leave() }
            }
        }

    private suspend fun browseAsGuest(
        app: Context, stop: AtomicBoolean, invite: Invite, wifi: WifiGuest, attempts: Int = 10,
        noAnswer: String = "Connected, but the other phone did not answer. Turn off any VPN and try again.",
    ) {
        val pair = BrowseLink(app, stop, mutable, open = wifi::open)
        val server = pair.server(asHost = false)
        try {
            pair.setHost(invite)
            // Only the host's address gets an answer, so listening on every interface is safe,
            // and it keeps working if this phone gets a new address after a drop.
            withContext(Dispatchers.IO) { server.start(InetAddress.getByName("0.0.0.0")) }
            var last: IOException? = null
            for (attempt in 1..attempts) {
                last = try { pair.checkIn(server.port); null } catch (e: IOException) { e }
                if (last == null) break
                delay(700)
            }
            if (last != null) throw IOException(noAnswer, last)
            browsing = pair
            run(pair, server.port, guest = true)
        } finally {
            browsing = null
            server.stop()
        }
    }

    private suspend fun run(pair: BrowseLink, port: Int, guest: Boolean = false) {
        try {
            coroutineScope {
                val work = launch {
                    repeat(3) { launch(Dispatchers.IO) { pair.downloadLoop() } }
                    launch(Dispatchers.IO) { pair.presenceLoop(port, guest) }
                    launch {
                        meter({ pair.sent.get() + pair.received.get() }) { speed ->
                            copy(sentBytes = pair.sent.get(), receivedBytes = pair.received.get(), bytesPerSecond = speed)
                        }
                    }
                }
                pair.ended.await()
                work.cancel()
            }
            mutable.update { it.copy(phase = Phase.Finished, bytesPerSecond = 0) }
        } finally {
            withContext(NonCancellable + Dispatchers.IO) { pair.sayGoodbye(port) }
        }
    }

    private fun link() = browsing ?: throw IOException("Not connected")
    suspend fun theirFiles(): List<SharedFile> = withContext(Dispatchers.IO) { link().theirFiles() }
    suspend fun myFiles(): List<SharedFile> = withContext(Dispatchers.IO) { link().source.files }
    suspend fun theirThumbnail(id: Int): ByteArray? = withContext(Dispatchers.IO) { browsing?.theirThumbnail(id) }
    suspend fun myThumbnail(id: Int): ByteArray? = withContext(Dispatchers.IO) { browsing?.source?.thumbnail(id) }

    /** Copies files from the other phone to this one. */
    fun download(files: List<SharedFile>) { browsing?.enqueue(files) }

    /** Asks the other phone to copy these files from this one. Returns false if it did not answer. */
    suspend fun send(files: List<SharedFile>): Boolean = withContext(Dispatchers.IO) {
        try { link().offer(files); true } catch (e: IOException) { false }
    }

    fun cancelDownloads() { browsing?.cancelDownloads() }
    fun retryDownloads() { browsing?.retryFailed() }

    private suspend fun firstList(downloader: Downloader): List<SharedFile> {
        var last: IOException? = null
        repeat(10) {
            try {
                return withContext(Dispatchers.IO) { downloader.list() }
            } catch (e: IOException) {
                last = e
                delay(700)
            }
        }
        throw IOException("Connected, but the other phone did not answer. Turn off any VPN and try again.", last)
    }

    /** Three at a time keeps the link full when there are many small photos. */
    private suspend fun download(downloader: Downloader, files: List<SharedFile>, done: AtomicLong) = coroutineScope {
        val queue = ConcurrentLinkedQueue(files)
        repeat(3) {
            launch(Dispatchers.IO) {
                while (isActive) {
                    val file = queue.poll() ?: break
                    try {
                        downloader.fetch(file) { n -> done.addAndGet(n) }
                        mutable.update { it.copy(receivedFiles = it.receivedFiles + 1) }
                    } catch (e: CancelledException) {
                        break
                    } catch (e: StorageException) {
                        val rest = generateSequence { queue.poll() }.toList() + file
                        mutable.update {
                            it.copy(
                                failed = it.failed + rest.map { f -> f.name },
                                retryIds = it.retryIds + rest.map { f -> f.id },
                                message = e.message.orEmpty(),
                            )
                        }
                    } catch (e: IOException) {
                        mutable.update { it.copy(failed = it.failed + file.name, retryIds = it.retryIds + file.id) }
                    }
                }
            }
        }
    }

    /** Updates the numbers on screen twice a second until cancelled. */
    private suspend fun meter(total: () -> Long, apply: SessionState.(Long) -> SessionState) {
        var last = total()
        var time = System.nanoTime()
        var speed = 0.0
        while (true) {
            delay(500)
            val now = total()
            val at = System.nanoTime()
            val current = maxOf(0L, now - last) * 1e9 / (at - time)
            speed = if (speed == 0.0) current else speed * 0.6 + current * 0.4
            if (current == 0.0 && speed < 50_000) speed = 0.0
            last = now
            time = at
            mutable.update { it.apply(speed.toLong()) }
        }
    }

    private fun launch(context: Context, phase: Phase, pairing: () -> Pairing? = { null }, block: suspend (Context, AtomicBoolean) -> Unit) {
        val app = context.applicationContext
        val previous = job
        cancelled.set(true)
        val stop = AtomicBoolean(false)
        cancelled = stop
        // Show the next screen at once. Cleaning up an earlier session can take several seconds.
        mutable.value = SessionState(phase = phase, pairing = pairing())
        KeepAliveService.start(app)
        job = scope.launch {
            previous?.cancelAndJoin()
            mutable.value = SessionState(phase = phase, pairing = pairing())
            try {
                block(app, stop)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!stop.get()) {
                    mutable.update { it.copy(phase = Phase.Failed, message = e.message ?: "Something went wrong. Please try again.") }
                }
            } finally {
                if (cancelled === stop) KeepAliveService.stop(app)
            }
        }
    }

    fun stop() {
        cancelled.set(true)
        job?.cancel()
        mutable.value = SessionState()
    }
}
