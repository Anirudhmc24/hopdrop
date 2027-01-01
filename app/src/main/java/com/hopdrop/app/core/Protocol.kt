package com.hopdrop.app.core

import java.io.IOException
import java.io.InputStream
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest

/** One file on offer. [size] is the exact number of bytes that will be sent. */
data class SharedFile(val id: Int, val name: String, val mime: String, val size: Long, val durationMs: Long = 0)

/** Where the sending phone reads files from. */
interface FileSource {
    val files: List<SharedFile>

    /** One file, with its exact size. */
    fun find(id: Int): SharedFile? = files.find { it.id == id }

    /** Opens the original, unmodified bytes, starting at [offset]. */
    fun open(id: Int, offset: Long): InputStream

    /** A small JPEG for the browser page, or null. */
    fun thumbnail(id: Int): ByteArray?
}

/** Where received files are saved. */
interface FileStore {
    fun begin(name: String, mime: String, size: Long): PendingFile
}

/** A file being received. It stays hidden from the gallery until [commit]. */
interface PendingFile {
    fun write(buffer: ByteArray, length: Int)
    fun commit()
    fun discard()
}

class StorageException(message: String, cause: Throwable? = null) : IOException(message, cause)
class ChecksumException(message: String) : IOException(message)
/** The other phone answered, but no longer has or offers this. */
class GoneException(message: String) : IOException(message)
class CancelledException : IOException("Cancelled")

object Protocol {
    const val BUFFER_SIZE = 256 * 1024

    fun encodeList(files: List<SharedFile>): String = files.joinToString("") {
        "${it.id}\t${it.size}\t${encode(it.mime)}\t${encode(it.name)}" +
            (if (it.durationMs > 0) "\t${it.durationMs}" else "") + "\n"
    }

    fun decodeList(text: String): List<SharedFile> = text.lineSequence()
        .filter { it.isNotEmpty() }
        .map { line ->
            val p = line.split('\t')
            if (p.size !in 4..5) throw IOException("Unexpected reply from the other phone")
            SharedFile(p[0].toInt(), decode(p[3]), decode(p[2]), p[1].toLong(), p.getOrNull(4)?.toLong() ?: 0)
        }.toList()

    fun encode(s: String): String = URLEncoder.encode(s, "UTF-8").replace("+", "%20")
    fun decode(s: String): String = URLDecoder.decode(s, "UTF-8")

    fun newDigest(): MessageDigest = MessageDigest.getInstance("SHA-256")
    fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }

    /** Drops folders and characters that are unsafe in a file name. */
    fun safeName(raw: String): String {
        val name = raw.substringAfterLast('/').substringAfterLast('\\')
            .filter { it >= ' ' && it !in "\"*:<>?|\u007f" }
            .trim().trimStart('.')
        if (name.isEmpty()) return "file"
        if (name.length <= 150) return name
        val ext = name.substringAfterLast('.', "").take(10)
        return name.take(135) + if (ext.isEmpty()) "" else ".$ext"
    }
}

/** How the sending phone made its Wi-Fi link, so the other one knows how to look for it. */
enum class LinkKind(val code: String) {
    Direct5("5"), Direct2("2"), Hotspot("h");

    companion object {
        fun of(code: String) = entries.find { it.code == code }
    }
}

/** Everything the other Android phone needs to join, carried in one QR code. */
data class Invite(
    val ssid: String,
    val passphrase: String,
    val host: String,
    val port: Int,
    val token: String,
    val kind: LinkKind,
    /** True if both phones will let each other look through their photos. */
    val browse: Boolean = false,
) {
    val baseUrl get() = "http://$host:$port/$token"

    fun toQr(): String = PREFIX + listOf(ssid, passphrase, host, port.toString(), token, kind.code + if (browse) BROWSE else "")
        .joinToString("&") { Protocol.encode(it) }

    /** The standard Wi-Fi QR format that the iPhone camera understands. */
    fun toWifiQr(): String = "WIFI:T:WPA;S:${escapeWifi(ssid)};P:${escapeWifi(passphrase)};;"

    companion object {
        private const val PREFIX = "hopdrop:2?"
        private const val BROWSE = "b"
        private const val OLD_PREFIX = "hopdrop:1?"

        /** True for any Hopdrop code, even one this version cannot use. */
        fun looksLikeHopdrop(text: String) = text.trim().startsWith("hopdrop:")

        fun parse(raw: String): Invite? {
            val text = raw.trim()
            // Codes from version 1.1 and older do not say what kind of link they use.
            val old = text.startsWith(OLD_PREFIX)
            if (!old && !text.startsWith(PREFIX)) return null
            return try {
                val p = text.substringAfter('?').split('&').map { Protocol.decode(it) }
                if (p.size != if (old) 5 else 6) return null
                val kind = if (old) LinkKind.Direct2 else LinkKind.of(p[5].removeSuffix(BROWSE)) ?: return null
                // Only ever connect to a private address on the direct link.
                if (!Regex("""(192\.168|10\.\d{1,3}|172\.(1[6-9]|2\d|3[01]))\.\d{1,3}\.\d{1,3}""").matches(p[2])) return null
                if (!Regex("[a-z0-9]{8,64}").matches(p[4])) return null
                val port = p[3].toInt()
                if (port !in 1..65535 || p[1].length !in 8..63) return null
                Invite(p[0], p[1], p[2], port, p[4], kind, browse = !old && p[5].endsWith(BROWSE))
            } catch (e: IllegalArgumentException) {
                null
            }
        }

        private fun escapeWifi(s: String) = s.replace(Regex("""([\\;,:"])"""), """\\$1""")
    }
}
