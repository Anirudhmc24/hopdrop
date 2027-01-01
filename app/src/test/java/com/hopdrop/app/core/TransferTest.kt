package com.hopdrop.app.core

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipInputStream
import kotlin.random.Random

class TransferTest {
    private val data = listOf(
        "IMG 1 (é).HEIC" to Random(1).nextBytes(3_000_001),
        "clip.mp4" to Random(2).nextBytes(20_000_000),
        "empty.txt" to ByteArray(0),
        "clip.mp4" to Random(3).nextBytes(10),
    )

    /** Breaks the first [failures] reads of the big file partway through. */
    private inner class Source(var failures: Int = 0) : FileSource {
        override val files = data.mapIndexed { i, (n, b) -> SharedFile(i, n, "application/x-test", b.size.toLong()) }
        val offsets = ArrayList<Long>()
        override fun open(id: Int, offset: Long): InputStream {
            if (id == 1) synchronized(offsets) { offsets.add(offset) }
            val base = ByteArrayInputStream(data[id].second).apply { skip(offset) }
            if (id != 1 || failures <= 0) return base
            failures--
            var served = 0
            return object : FilterInputStream(base) {
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (served > 4_000_000) throw IOException("simulated drop")
                    return super.read(b, off, len).also { served += it }
                }
            }
        }
        override fun thumbnail(id: Int): ByteArray? = null
    }

    private class Memory(val full: Boolean = false) : FileStore {
        val saved = ConcurrentHashMap<String, ByteArray>()
        val discarded = AtomicInteger()
        override fun begin(name: String, mime: String, size: Long) = object : PendingFile {
            val out = ByteArrayOutputStream()
            override fun write(buffer: ByteArray, length: Int) {
                if (full) throw IOException("disk full")
                out.write(buffer, 0, length)
            }
            override fun commit() { saved["$name:$size"] = out.toByteArray() }
            override fun discard() { discarded.incrementAndGet() }
        }
    }

    private var server: ShareServer? = null
    private val token = "abcdefgh1234"

    private fun start(source: FileSource, store: FileStore = Memory()): String {
        val s = ShareServer(source, store, token, "Test <phone>", object : ShareServer.Listener {})
        s.start(InetAddress.getByName("127.0.0.1"))
        server = s
        return "http://127.0.0.1:${s.port}/$token"
    }

    private fun connect(url: String) = URL(url).openConnection() as HttpURLConnection
    private fun downloader(base: String, store: FileStore, giveUp: Long = 5_000) =
        Downloader(base, store, ::connect, giveUpAfterMs = giveUp, retryDelayMs = 20)

    @After fun stop() { server?.stop() }

    @Test fun everyFileArrivesByteForByte() {
        val store = Memory()
        val d = downloader(start(Source()), store)
        val files = d.list()
        assertEquals(data.map { it.first }, files.map { it.name })
        var total = 0L
        files.forEach { f -> d.fetch(f) { total += it } }
        files.forEach { assertArrayEquals(data[it.id].second, store.saved["${it.name}:${it.size}"]) }
        assertEquals(data.sumOf { it.second.size.toLong() }, total)
    }

    @Test fun resumesAfterDropsWithoutStartingAgain() {
        val source = Source(failures = 3)
        val store = Memory()
        val d = downloader(start(source), store)
        d.fetch(d.list()[1]) {}
        assertArrayEquals(data[1].second, store.saved["clip.mp4:20000000"])
        val firstFour = source.offsets.take(4)
        assertEquals(firstFour.sorted().distinct(), firstFour)
        assertTrue(firstFour[3] > 8_000_000)
    }

    @Test fun damagedCopyIsNeverSaved() {
        val good = Source()
        val bad = object : FileSource by good {
            var opens = 0
            override fun open(id: Int, offset: Long): InputStream {
                val bytes = data[id].second.copyOf()
                if (++opens % 2 == 1) bytes[5] = (bytes[5] + 1).toByte()
                return ByteArrayInputStream(bytes).apply { skip(offset) }
            }
        }
        val base = start(bad)
        connect("$base/sum/3").inputStream.readBytes() // Fixes the expected checksum first.
        val store = Memory()
        val d = downloader(base, store)
        val file = d.list()[3]
        val broken = Downloader(base, store, { u ->
            val c = connect(u); if ("/f/" in u) bad.opens = if (bad.opens % 2 == 0) 1 else bad.opens; c
        }, giveUpAfterMs = 1_000, retryDelayMs = 20)
        try {
            broken.fetch(file) {}
            fail("A mismatch must not be accepted")
        } catch (e: ChecksumException) {
            assertTrue(store.saved.isEmpty())
            assertEquals(2, store.discarded.get())
        }
    }

    @Test fun fullStorageStopsAtOnce() {
        val store = Memory(full = true)
        val d = downloader(start(Source()), store)
        try { d.fetch(d.list()[0]) {}; fail() } catch (e: StorageException) { assertEquals(1, store.discarded.get()) }
    }

    @Test fun wrongTokenSeesNothing() {
        val base = start(Source()).replace(token, "wrongtoken99")
        for (p in listOf("", "/list", "/f/0", "/zip")) assertEquals(404, connect(base + p).responseCode)
    }

    @Test fun browserRangesAndPage() {
        val base = start(Source())
        val c = connect("$base/f/0").apply { setRequestProperty("Range", "bytes=0-1") }
        assertEquals(206, c.responseCode)
        assertEquals("bytes 0-1/3000001", c.getHeaderField("Content-Range"))
        assertArrayEquals(data[0].second.copyOf(2), c.inputStream.readBytes())
        val beyond = connect("$base/f/0").apply { setRequestProperty("Range", "bytes=9000000-") }
        assertEquals(416, beyond.responseCode)
        val html = connect("$base/").inputStream.readBytes().toString(Charsets.UTF_8)
        assertTrue("Test &lt;phone&gt;" in html)
        assertFalse("Test <phone>" in html)
    }

    @Test fun zipHoldsExactOriginals() {
        val zip = ZipInputStream(connect("${start(Source())}/zip").inputStream)
        val names = ArrayList<String>()
        for (i in data.indices) {
            names += zip.nextEntry.name
            assertArrayEquals(data[i].second, zip.readBytes())
        }
        assertNull(zip.nextEntry)
        assertEquals(4, names.toSet().size)
    }

    @Test fun browserUploadIsSavedExactly() {
        val store = Memory()
        val base = start(Source(), store)
        val body = data[1].second
        val c = connect("$base/up?name=${Protocol.encode("../../été.mov")}").apply {
            requestMethod = "PUT"; doOutput = true; setFixedLengthStreamingMode(body.size)
        }
        c.outputStream.use { it.write(body) }
        assertEquals(200, c.responseCode)
        assertArrayEquals(body, store.saved["été.mov:${body.size}"])
    }

    @Test fun inviteRoundTrip() {
        val i = Invite("DIRECT-ab-Hop drop;", "pass&word1", "192.168.49.1", 40123, token, LinkKind.Direct5)
        assertEquals(i, Invite.parse(i.toQr()))
        assertEquals("""WIFI:T:WPA;S:DIRECT-ab-Hop drop\;;P:pass&word1;;""", i.toWifiQr())
        val old = "hopdrop:1?DIRECT-ab-Hopdrop&passw0rd1234&192.168.49.1&40123&abcdefghjkmnpqrstuvw"
        assertEquals("DIRECT-ab-Hopdrop", Invite.parse(old)?.ssid)
        assertNull(Invite.parse("https://example.com"))
        assertNull(Invite.parse(i.copy(host = "8.8.8.8").toQr()))
    }

    @Test fun twoPhonesPairAndOnlyThePairedOneMayRead() {
        var paired = false
        var offered = emptyList<Int>()
        val s = ShareServer(Source(), Memory(), token, "Host", object : ShareServer.Listener {},
            mayRead = { paired },
            onHello = { h -> if (h.token == "busyphone1") null else { paired = true; "Host of ${h.name}:${h.port}" } },
            onOffer = { offered = it })
        s.start(InetAddress.getByName("127.0.0.1"))
        server = s
        val base = "http://127.0.0.1:${s.port}/$token"
        assertEquals(404, connect("$base/list").responseCode)
        assertEquals(409, connect("$base/hello?port=5&token=busyphone1&name=x").responseCode)
        assertEquals(404, connect("$base/hello?port=5&token=BAD&name=x").responseCode)
        assertEquals(404, connect("$base/f/0").responseCode)
        val store = Memory()
        val d = downloader(base, store)
        assertEquals("Host of My Phone:5", d.getText("hello?port=5&token=goodphone1&name=My%20Phone", 2_000))
        assertEquals(20_000_000L, d.stat(1).size)
        d.getText("offer?ids=3,1", 2_000)
        assertEquals(listOf(3, 1), offered)
        try { d.stat(99); fail() } catch (e: GoneException) {}
        val film = SharedFile(7, "a\tb.mp4", "video/mp4", 5, 61_000)
        assertEquals(listOf(film), Protocol.decodeList(Protocol.encodeList(listOf(film))))
        val invite = Invite("DIRECT-ab-Hopdrop", "passw0rd1234", "192.168.49.1", 8080, token, LinkKind.Direct5, browse = true)
        assertEquals(invite, Invite.parse(invite.toQr()))
    }

    private val nearby = Invite("DIRECT-ab-Hopdrop", "passw0rd1234", "192.168.49.1", 43210, token, LinkKind.Direct5, browse = true)

    @Test fun touchingPhonesAgreeOnInviteAndCode() {
        var fast = false
        val responder = Handshake.Responder("Amma's phone with a very long name that goes on and on") { fast = it; nearby }
        var longest = 0
        val guest = TapCodec.read(Handshake.Starter("Redmi é", true)) { c ->
            TapCodec.respond(c, responder::answer).also { longest = maxOf(longest, c.size, it.size) }
        }
        val host = responder.result!!
        assertTrue(fast && host.isHost && !guest.isHost)
        assertEquals(nearby, guest.invite)
        assertEquals(host.code, guest.code)
        assertEquals("Redmi é", host.name)
        assertTrue(guest.name.startsWith("Amma's phone"))
        assertTrue("fits one NFC message: $longest", longest <= 255)
    }

    @Test fun handshakeRejectsSwappedKeysAndTampering() {
        val responder = Handshake.Responder("B") { nearby }
        val a = Handshake.Starter("A", true)
        val attacker = Handshake.Starter("X", true)
        val reply = responder.answer(a.first())!!
        assertNull(responder.answer(attacker.second(reply))) // Not the key that was promised.
        val last = responder.answer(a.second(reply))!!
        last[20] = (last[20] + 1).toByte()
        try { a.finish(last); fail() } catch (e: IOException) {}
        assertNull(Handshake.Responder("B") { nearby }.answer(a.second(reply)))
        try { TapCodec.read(a) { TapCodec.respond(it, null) }; fail() } catch (e: IOException) {}
    }
}
