package com.hopdrop.app

import android.app.Activity
import android.content.ContentValues
import android.graphics.Bitmap
import android.os.Bundle
import android.provider.MediaStore
import android.util.Log
import com.hopdrop.app.core.Invite
import com.hopdrop.app.media.Picked
import com.hopdrop.app.nearby.NearbyHub
import kotlinx.coroutines.runBlocking
import kotlin.concurrent.thread
import kotlin.random.Random

/** Debug builds only. Drives a session from adb and prints its state to the log. */
class TestActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent.getBooleanExtra("nearby", false)) { nearby(intent.getBooleanExtra("pick", false)); return }
        if (intent.getBooleanExtra("browse", false)) { browse(); return }
        val invite = intent.getStringExtra("invite")
        if (invite != null) {
            Session.receive(this, Invite.parse(invite) ?: error("Bad invite"))
        } else {
            val values = ContentValues().apply { put(MediaStore.MediaColumns.DISPLAY_NAME, "test.bin") }
            val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: error("No file")
            contentResolver.openOutputStream(uri)!!.use { it.write(Random(7).nextBytes(30_000_000)) }
            Session.host(this, listOf(Picked(uri, "test.bin", "application/octet-stream", false)),
                hotspot = intent.getBooleanExtra("hotspot", false))
        }
        report()
    }

    /** Each phone adds three photos. The guest downloads all from the host, then sends its own. */
    private fun browse() {
        val invite = intent.getStringExtra("invite")
        addPhotos(if (invite == null) "host" else "guest")
        if (invite == null) {
            Session.hostBrowsing(this)
            // The same thing the "Use hotspot mode" button does.
            if (intent.getBooleanExtra("hotspot", false)) thread(isDaemon = true) {
                while (Session.state.value.phase != Phase.Hosting) Thread.sleep(300)
                Thread.sleep(2_000)
                Session.switchToHotspot(this)
            }
        }
        else Session.receive(this, Invite.parse(invite) ?: error("Bad invite"))
        report()
        if (invite != null) swapPhotos()
    }

    /** Finds the other phone over Bluetooth. Touching needs real phones. */
    private fun nearby(pick: Boolean) {
        addPhotos(if (pick) "guest" else "host")
        report()
        val hub = NearbyHub(this) { paired ->
            Log.i("HopdropTest", "PAIRED host=${paired.isHost} with=${paired.name} code=${paired.code} kind=${paired.invite.kind}")
            Session.connectNearby(this, paired)
            if (!paired.isHost) swapPhotos()
            thread(isDaemon = true) { Thread.sleep(if (paired.isHost) 9_000 else 1_000); Session.acceptPairing() }
        }
        hub.start()
        thread(isDaemon = true) {
            var last = ""
            var tried = false
            while (Session.state.value.phase == Phase.Idle) {
                val s = hub.state.value
                if (s.toString() != last) Log.i("HopdropTest", "NEARBY $s")
                last = s.toString()
                if (pick && !tried && s.phones.isNotEmpty()) { tried = true; hub.connect(s.phones.first()) }
                Thread.sleep(500)
            }
            Thread.sleep(1_000)
            hub.stop()
        }
    }

    private fun addPhotos(owner: String) {
        repeat(3) { n ->
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, "$owner$n.jpg")
                put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
            }
            val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: error("No file")
            val colors = IntArray(1_000_000).also { a -> val r = Random(n); for (i in a.indices) a[i] = r.nextInt() }
            contentResolver.openOutputStream(uri)!!.use {
                Bitmap.createBitmap(colors, 1000, 1000, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.JPEG, 95, it)
            }
        }
    }

    private fun swapPhotos() {
        thread(isDaemon = true) {
            while (Session.state.value.phase != Phase.Connected) Thread.sleep(300)
            runBlocking {
                val theirs = Session.theirFiles()
                Log.i("HopdropTest", "THEIRS ${theirs.map { it.name }} thumb=${Session.theirThumbnail(theirs.first().id)?.size}")
                Session.download(theirs.filter { it.name.startsWith("host") })
                val mine = Session.myFiles().filter { it.name.startsWith("guest") }
                Log.i("HopdropTest", "SEND ${mine.size} ok=${Session.send(mine)}")
            }
        }
    }

    private fun report() {
        thread(isDaemon = true) {
            var last = ""
            while (true) {
                val s = Session.state.value
                val line = "${s.phase} got=${s.receivedFiles}/${s.totalFiles} bytes=${s.receivedBytes} sent=${s.sentFiles} failed=${s.failed} peer=${s.peerName}/${s.peerOnline} ${s.message} QR[${s.invite?.toQr().orEmpty()}]"
                if (line != last) Log.i("HopdropTest", line)
                last = line
                Thread.sleep(300)
            }
        }
    }
}
