package com.hopdrop.app

import android.app.Activity
import android.content.ContentValues
import android.os.Bundle
import android.provider.MediaStore
import android.util.Log
import com.hopdrop.app.core.Invite
import com.hopdrop.app.media.Picked
import kotlin.concurrent.thread
import kotlin.random.Random

/** Debug builds only. Drives a session from adb and prints its state to the log. */
class TestActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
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
        thread(isDaemon = true) {
            var last = ""
            while (true) {
                val s = Session.state.value
                val line = "${s.phase} got=${s.receivedFiles}/${s.totalFiles} bytes=${s.receivedBytes} sent=${s.sentFiles} ${s.message} QR[${s.invite?.toQr().orEmpty()}]"
                if (line != last) Log.i("HopdropTest", line)
                last = line
                Thread.sleep(300)
            }
        }
    }
}
