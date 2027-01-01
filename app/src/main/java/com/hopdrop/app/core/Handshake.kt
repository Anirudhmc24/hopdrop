package com.hopdrop.app.core

import java.io.IOException
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** The result of two phones finding each other. Both sides show the same [code]. */
data class Paired(val isHost: Boolean, val invite: Invite, val name: String, val code: String)

/**
 * Passes an [Invite] between two phones over NFC or Bluetooth, in two round trips.
 *
 * The starting phone first commits to its key and only then sees the other key, so
 * someone in the middle cannot search for keys that would make both codes match.
 * The Wi-Fi details travel encrypted.
 */
object Handshake {
    private const val FIRST: Byte = 1
    private const val SECOND: Byte = 2
    private const val MAX_NAME = 40

    /** The phone that was touched second or picked a name. It joins the link. */
    class Starter(private val name: String, private val supports5GHz: Boolean) {
        private val keys = newKeys()
        private val ownKey = keys.public.encoded
        private val commitment = sha256(ownKey)
        private lateinit var theirKey: ByteArray
        private lateinit var theirName: String

        fun first(): ByteArray = byteArrayOf(FIRST, if (supports5GHz) 1 else 0) + commitment + nameBytes(name)

        fun second(reply: ByteArray): ByteArray {
            val size = reply.firstOrNull()?.toInt()?.and(0xff) ?: throw IOException("Empty reply")
            if (reply.size <= size) throw IOException("Short reply")
            theirKey = reply.copyOfRange(1, 1 + size)
            theirName = readName(reply, 1 + size)
            return byteArrayOf(SECOND) + ownKey
        }

        fun finish(reply: ByteArray): Paired = secure {
            val secret = secret(keys, theirKey, starter = ownKey, responder = theirKey)
            val invite = Invite.parse(decrypt(secret, reply)) ?: throw IOException("Unexpected reply")
            Paired(false, invite, theirName, code(secret))
        }
    }

    /** The phone that answers. It makes the link. */
    class Responder(private val name: String, private val makeInvite: (guestSupports5GHz: Boolean) -> Invite) {
        private val keys = newKeys()
        private var commitment: ByteArray? = null
        private var fast = false
        private var theirName = ""

        /** Set once the second answer is ready to go out. */
        var result: Paired? = null
            private set

        /** Returns the answer, or null if the message makes no sense. */
        fun answer(message: ByteArray): ByteArray? = try {
            when (message.firstOrNull()) {
                FIRST -> if (message.size < 34 || commitment != null) null else {
                    fast = message[1] == 1.toByte()
                    commitment = message.copyOfRange(2, 34)
                    theirName = readName(message, 34)
                    val key = keys.public.encoded
                    byteArrayOf(key.size.toByte()) + key + nameBytes(name)
                }
                SECOND -> {
                    val theirKey = message.copyOfRange(1, message.size)
                    if (result != null || commitment == null || !MessageDigest.isEqual(commitment, sha256(theirKey))) null else {
                        val secret = secret(keys, theirKey, starter = theirKey, responder = keys.public.encoded)
                        val invite = makeInvite(fast)
                        encrypt(secret, invite.toQr()).also { result = Paired(true, invite, theirName, code(secret)) }
                    }
                }
                else -> null
            }
        } catch (e: GeneralSecurityException) {
            null
        }
    }

    private fun newKeys(): KeyPair = KeyPairGenerator.getInstance("EC")
        .apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()

    private fun secret(own: KeyPair, theirs: ByteArray, starter: ByteArray, responder: ByteArray): ByteArray {
        val key = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(theirs))
        val shared = KeyAgreement.getInstance("ECDH").run { init(own.private); doPhase(key, true); generateSecret() }
        return sha256(shared + sha256(starter) + sha256(responder))
    }

    private fun code(secret: ByteArray): String {
        val h = sha256(secret + "code".toByteArray())
        val n = h.take(4).fold(0L) { a, b -> a * 256 + (b.toInt() and 0xff) }
        return "%04d".format(java.util.Locale.US, n % 10_000)
    }

    private fun aesKey(secret: ByteArray) = SecretKeySpec(sha256(secret + "key".toByteArray()), "AES")

    private fun encrypt(secret: ByteArray, text: String): ByteArray {
        val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, aesKey(secret), GCMParameterSpec(128, iv))
        return iv + cipher.doFinal(text.toByteArray())
    }

    private fun decrypt(secret: ByteArray, data: ByteArray): String {
        if (data.size < 29) throw IOException("Short reply")
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, aesKey(secret), GCMParameterSpec(128, data, 0, 12))
        return cipher.doFinal(data, 12, data.size - 12).toString(Charsets.UTF_8)
    }

    private fun sha256(data: ByteArray) = MessageDigest.getInstance("SHA-256").digest(data)

    private fun <T> secure(block: () -> T): T = try {
        block()
    } catch (e: GeneralSecurityException) {
        throw IOException("The phones could not agree on a secure link", e)
    }

    /** Cuts a name to [limit] bytes without splitting a character. */
    fun nameBytes(name: String, limit: Int = MAX_NAME): ByteArray {
        var s = name.filter { it >= ' ' }
        while (s.toByteArray().size > limit) s = s.dropLast(if (s.last().isLowSurrogate()) 2 else 1)
        return s.toByteArray()
    }

    private fun readName(data: ByteArray, from: Int) =
        data.copyOfRange(from, minOf(data.size, from + MAX_NAME)).toString(Charsets.UTF_8)
            .filter { it >= ' ' }.ifBlank { "Another phone" }
}

/** Wraps the handshake in the card commands that NFC uses. */
object TapCodec {
    /** Hopdrop's own card ID. It must match res/xml/tap_service.xml. */
    const val AID = "F0484F5044524F5001"
    private val OK = byteArrayOf(0x90.toByte(), 0)
    private val NOT_READY = byteArrayOf(0x69, 0x85.toByte())

    val select: ByteArray = AID.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        .let { byteArrayOf(0, 0xA4.toByte(), 4, 0, it.size.toByte()) + it + byteArrayOf(0) }

    fun wrap(message: ByteArray) = byteArrayOf(0x80.toByte(), 0x10, 0, 0, message.size.toByte()) + message + byteArrayOf(0)

    fun unwrap(response: ByteArray): ByteArray {
        if (response.size < 2 || !response.copyOfRange(response.size - 2, response.size).contentEquals(OK)) {
            throw IOException("The other phone is not ready")
        }
        return response.copyOf(response.size - 2)
    }

    /** What the touched phone replies. [answer] is null while it is not on the connect screen. */
    fun respond(command: ByteArray, answer: ((ByteArray) -> ByteArray?)?): ByteArray {
        if (answer == null) return NOT_READY
        if (command.contentEquals(select)) return OK
        if (command.size < 6 || command[0] != 0x80.toByte() || command[1] != 0x10.toByte()) return NOT_READY
        val size = command[4].toInt() and 0xff
        if (command.size < 5 + size) return NOT_READY
        return answer(command.copyOfRange(5, 5 + size))?.let { it + OK } ?: NOT_READY
    }

    /** The whole exchange, seen from the phone doing the reading. */
    fun read(starter: Handshake.Starter, transceive: (ByteArray) -> ByteArray): Paired {
        unwrap(transceive(select))
        val second = starter.second(unwrap(transceive(wrap(starter.first()))))
        return starter.finish(unwrap(transceive(wrap(second))))
    }
}
