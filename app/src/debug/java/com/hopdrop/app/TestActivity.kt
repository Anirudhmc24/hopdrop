package com.hopdrop.app

import android.app.Activity
import android.content.ContentValues
import android.graphics.Bitmap
import android.os.Bundle
import android.provider.MediaStore
import android.util.Log
import com.hopdrop.app.core.Invite
import com.hopdrop.app.media.Picked
import kotlinx.coroutines.runBlocking
import kotlin.concurrent.thread
import kotlin.random.Random

/** Debug builds only. Drives a session from adb and prints its state to the log. */
class TestActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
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
        repeat(3) { n ->
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, "${if (invite == null) "host" else "guest"}$n.jpg")
                put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
            }
            val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: error("No file")
            val colors = IntArray(1_000_000).also { a -> val r = Random(n); for (i in a.indices) a[i] = r.nextInt() }
            contentResolver.openOutputStream(uri)!!.use {
                Bitmap.createBitmap(colors, 1000, 1000, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.JPEG, 95, it)
            }
        }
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
        if (invite != null) thread(isDaemon = true) {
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
