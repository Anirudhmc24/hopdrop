package com.hopdrop.app.core

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * A small HTTP server on the hosting phone. The Android app and the iPhone's
 * browser both use it. Every path starts with a random token, so only someone
 * who scanned the code can see or send anything.
 */
class ShareServer(
    private val source: FileSource,
    private val store: FileStore,
    private val token: String,
    private val deviceName: String,
    private val listener: Listener,
    /** Who may see or fetch anything, on top of knowing the token. */
    private val mayRead: (InetAddress) -> Boolean = { true },
    /** Answers the other phone's check-ins with this phone's name, or null to turn it away. */
    private val onHello: ((Hello) -> String?)? = null,
    /** The other phone asks this one to download these files from it. */
    private val onOffer: ((List<Int>) -> Unit)? = null,
) {
    data class Hello(val from: InetAddress, val port: Int, val token: String, val name: String, val leaving: Boolean)

    interface Listener {
        fun onPageOpened() {}
        fun onBytesSent(count: Int) {}
        fun onFileSent(file: SharedFile) {}
        fun onUploadStarted(name: String, size: Long) {}
        fun onBytesReceived(count: Int) {}
        fun onUploadFinished(name: String, ok: Boolean) {}
    }

    private val pool = Executors.newCachedThreadPool()
    private val open: MutableSet<Socket> = ConcurrentHashMap.newKeySet()
    private val checksums = ConcurrentHashMap<Int, String>()
    private lateinit var server: ServerSocket
    @Volatile private var running = false

    val port: Int get() = server.localPort

    fun start(address: InetAddress, port: Int = 0) {
        server = ServerSocket()
        server.reuseAddress = true
        server.bind(InetSocketAddress(address, port))
        running = true
        pool.execute {
            while (running) {
                val socket = try { server.accept() } catch (e: IOException) { break }
                if (open.size >= MAX_CONNECTIONS) { socket.closeQuietly(); continue }
                open.add(socket)
                try { pool.execute { serve(socket) } } catch (e: Exception) { socket.closeQuietly() }
            }
        }
    }

    fun stop() {
        running = false
        if (::server.isInitialized) try { server.close() } catch (_: IOException) {}
        open.forEach { it.closeQuietly() }
        pool.shutdownNow()
    }

    private class Request(val method: String, val path: String, val query: String, val headers: Map<String, String>) {
        fun param(name: String): String? = query.split('&')
            .firstOrNull { it.startsWith("$name=") }?.let { Protocol.decode(it.substringAfter('=')) }
    }

    private fun serve(socket: Socket) {
        try {
            socket.soTimeout = 30_000
            socket.tcpNoDelay = true
            val input = BufferedInputStream(socket.getInputStream(), Protocol.BUFFER_SIZE)
            val output = BufferedOutputStream(socket.getOutputStream(), 16 * 1024)
            while (running) {
                val request = readRequest(input) ?: break
                val keepOpen = handle(request, socket.inetAddress, input, output)
                output.flush()
                if (!keepOpen || request.headers["connection"].equals("close", ignoreCase = true)) break
            }
        } catch (_: IOException) {
            // The other side went away. It reconnects and resumes by itself.
        } catch (_: RuntimeException) {
            // A malformed request, or a file that vanished. Drop this connection only.
        } finally {
            open.remove(socket)
            socket.closeQuietly()
        }
    }

    private fun readRequest(input: InputStream): Request? {
        val first = readLine(input) ?: return null
        val parts = first.split(' ')
        if (parts.size != 3) throw IOException("Bad request line")
        val headers = HashMap<String, String>()
        while (true) {
            val line = readLine(input) ?: throw IOException("Cut off")
            if (line.isEmpty()) break
            if (headers.size > 100) throw IOException("Too many headers")
            headers[line.substringBefore(':').trim().lowercase()] = line.substringAfter(':', "").trim()
        }
        return Request(parts[0], parts[1].substringBefore('?'), parts[1].substringAfter('?', ""), headers)
    }

    private fun readLine(input: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val c = input.read()
            if (c < 0) return if (sb.isEmpty()) null else throw IOException("Cut off")
            if (c == '\n'.code) return sb.toString().trimEnd('\r')
            if (sb.length > 8192) throw IOException("Line too long")
            sb.append(c.toChar())
        }
    }

    /** Returns true if the connection can be reused. */
    private fun handle(r: Request, from: InetAddress, input: InputStream, out: OutputStream): Boolean {
        val segments = r.path.trim('/').split('/')
        if (segments[0] != token) {
            text(out, r, "404 Not Found", "Not found")
            return false
        }
        val action = segments.getOrElse(1) { "" }
        if (action == "hello" && onHello != null) return hello(r, from, out)
        if (!mayRead(from)) return notFound(r, out)
        if (action == "up") return if (r.method == "PUT") upload(r, input, out) else notFound(r, out)
        if (r.method != "GET" && r.method != "HEAD") {
            text(out, r, "405 Method Not Allowed", "Not allowed")
            return false
        }
        val id = segments.getOrNull(2)?.toIntOrNull()
        val file = if (id != null && action in listOf("f", "sum", "stat")) source.find(id) else null
        when (action) {
            "" -> {
                bytes(out, r, "text/html; charset=utf-8",
                    BrowserPage.render(deviceName, token, source.files).toByteArray())
                listener.onPageOpened()
            }
            "list" -> bytes(out, r, "text/plain; charset=utf-8", Protocol.encodeList(source.files).toByteArray())
            "zip" -> { zip(r, out); return false }
            "f" -> if (file != null) sendFile(r, file, out) else return notFound(r, out)
            "sum" -> if (file != null) text(out, r, "200 OK", checksum(file)) else return notFound(r, out)
            "stat" -> {
                if (file == null) return notFound(r, out)
                checksums.remove(file.id) // The photo may have been edited since last time.
                bytes(out, r, "text/plain; charset=utf-8", Protocol.encodeList(listOf(file)).toByteArray())
            }
            "offer" -> {
                if (onOffer == null) return notFound(r, out)
                onOffer.invoke(r.param("ids").orEmpty().split(',').mapNotNull { it.toIntOrNull() })
                text(out, r, "200 OK", "ok")
            }
            "t" -> {
                val image = id?.let { source.thumbnail(it) } ?: return notFound(r, out)
                bytes(out, r, "image/jpeg", image)
            }
            else -> return notFound(r, out)
        }
        return true
    }

    private fun hello(r: Request, from: InetAddress, out: OutputStream): Boolean {
        val port = r.param("port")?.toIntOrNull()?.takeIf { it in 1..65535 }
        val theirToken = r.param("token")?.takeIf { Regex("[a-z0-9]{8,64}").matches(it) }
        if (port == null || theirToken == null) return notFound(r, out)
        val name = onHello?.invoke(Hello(from, port, theirToken, r.param("name").orEmpty().take(60), r.param("bye") == "1"))
        if (name == null) {
            text(out, r, "409 Conflict", "Busy")
            return false
        }
        text(out, r, "200 OK", name)
        return true
    }

    private fun sendFile(r: Request, file: SharedFile, out: OutputStream) {
        var start = 0L
        var end = file.size - 1
        val range = r.headers["range"]?.let { Regex("""bytes=(\d*)-(\d*)""").matchEntire(it.trim()) }
        if (range != null) {
            val (a, b) = range.destructured
            if (a.isNotEmpty()) {
                start = a.toLongOrNull() ?: Long.MAX_VALUE
                if (b.isNotEmpty()) end = minOf(b.toLongOrNull() ?: end, end)
            } else if (b.isNotEmpty()) {
                start = maxOf(0, file.size - (b.toLongOrNull() ?: 0))
            }
            if (start > end) {
                head(out, "416 Range Not Satisfiable", "Content-Range: bytes */${file.size}", "Content-Length: 0")
                return
            }
        }
        val length = end - start + 1
        val disposition = if ("view=1" in r.query) "inline" else "attachment"
        val ascii = file.name.map { if (it in ' '..'~' && it !in "\"\\") it else '_' }.joinToString("")
        val headers = mutableListOf(
            "Content-Type: ${headerSafe(file.mime)}",
            "Content-Length: $length",
            "Accept-Ranges: bytes",
            "ETag: \"$token-${file.id}\"",
            "Content-Disposition: $disposition; filename=\"$ascii\"; filename*=UTF-8''${Protocol.encode(file.name)}",
        )
        if (range != null) headers += "Content-Range: bytes $start-$end/${file.size}"
        val input = if (r.method == "HEAD" || length == 0L) null else source.open(file.id, start)
        head(out, if (range != null) "206 Partial Content" else "200 OK", *headers.toTypedArray())
        if (input == null) return
        input.use {
            val whole = start == 0L && length == file.size && !checksums.containsKey(file.id)
            val digest = if (whole) Protocol.newDigest() else null
            val buffer = ByteArray(Protocol.BUFFER_SIZE)
            var left = length
            while (left > 0) {
                val n = it.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
                if (n < 0) throw IOException("File became shorter while sending")
                left -= n
                if (digest != null) {
                    digest.update(buffer, 0, n)
                    if (left == 0L) checksums[file.id] = Protocol.hex(digest.digest())
                }
                out.write(buffer, 0, n)
                listener.onBytesSent(n)
            }
        }
        out.flush()
        if (end == file.size - 1) listener.onFileSent(file)
    }

    private fun checksum(file: SharedFile): String = checksums.getOrPut(file.id) {
        val digest = Protocol.newDigest()
        if (file.size > 0) source.open(file.id, 0).use {
            val buffer = ByteArray(Protocol.BUFFER_SIZE)
            var left = file.size
            while (left > 0) {
                val n = it.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
                if (n < 0) break
                digest.update(buffer, 0, n)
                left -= n
            }
        }
        Protocol.hex(digest.digest())
    }

    /** All files in one uncompressed ZIP, for browsers. */
    private fun zip(r: Request, out: OutputStream) {
        head(out, "200 OK", "Content-Type: application/zip", "Connection: close",
            "Content-Disposition: attachment; filename=\"Hopdrop.zip\"")
        if (r.method == "HEAD") return
        val zip = ZipOutputStream(out)
        zip.setLevel(Deflater.NO_COMPRESSION)
        val used = HashSet<String>()
        val buffer = ByteArray(Protocol.BUFFER_SIZE)
        for (file in source.files) {
            val safe = Protocol.safeName(file.name)
            val name = if (used.add(safe)) safe else "${file.id}_$safe".also { used.add(it) }
            zip.putNextEntry(ZipEntry(name))
            if (file.size > 0) source.open(file.id, 0).use {
                while (true) {
                    val n = it.read(buffer)
                    if (n < 0) break
                    zip.write(buffer, 0, n)
                    listener.onBytesSent(n)
                }
            }
            zip.closeEntry()
            listener.onFileSent(file)
        }
        zip.finish()
    }

    private fun upload(r: Request, input: InputStream, out: OutputStream): Boolean {
        val size = r.headers["content-length"]?.toLongOrNull()
        if (size == null || size < 0) {
            text(out, r, "411 Length Required", "Size missing")
            return false
        }
        val name = Protocol.safeName(r.param("name") ?: "file")
        val mime = r.headers["content-type"]?.substringBefore(';')?.ifBlank { null } ?: "application/octet-stream"
        listener.onUploadStarted(name, size)
        val pending = try {
            store.begin(name, mime, size)
        } catch (e: IOException) {
            listener.onUploadFinished(name, false)
            text(out, r, "507 Insufficient Storage", "Could not save the file")
            return false
        }
        var done = false
        try {
            val buffer = ByteArray(Protocol.BUFFER_SIZE)
            var left = size
            while (left > 0) {
                val n = input.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
                if (n < 0) throw IOException("Upload cut off")
                pending.write(buffer, n)
                left -= n
                listener.onBytesReceived(n)
            }
            pending.commit()
            done = true
        } finally {
            if (!done) pending.discard()
            listener.onUploadFinished(name, done)
        }
        text(out, r, "200 OK", "Saved")
        return true
    }

    private fun notFound(r: Request, out: OutputStream): Boolean {
        text(out, r, "404 Not Found", "Not found")
        return false
    }

    private fun text(out: OutputStream, r: Request, status: String, body: String) {
        val data = body.toByteArray()
        head(out, status, "Content-Type: text/plain; charset=utf-8", "Content-Length: ${data.size}")
        if (r.method != "HEAD") out.write(data)
    }

    private fun bytes(out: OutputStream, r: Request, type: String, data: ByteArray) {
        head(out, "200 OK", "Content-Type: $type", "Content-Length: ${data.size}", "Cache-Control: no-store")
        if (r.method != "HEAD") out.write(data)
    }

    private fun head(out: OutputStream, status: String, vararg headers: String) {
        val sb = StringBuilder("HTTP/1.1 $status\r\n")
        headers.forEach { sb.append(it).append("\r\n") }
        sb.append("X-Content-Type-Options: nosniff\r\nReferrer-Policy: no-referrer\r\n\r\n")
        out.write(sb.toString().toByteArray())
    }

    private fun headerSafe(s: String) = s.filter { it in ' '..'~' }.ifEmpty { "application/octet-stream" }

    private fun Socket.closeQuietly() = try { close() } catch (_: IOException) {}

    private companion object {
        const val MAX_CONNECTIONS = 64
    }
}
