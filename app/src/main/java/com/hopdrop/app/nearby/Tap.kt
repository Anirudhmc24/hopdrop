package com.hopdrop.app.nearby

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.nfc.cardemulation.CardEmulation
import android.nfc.cardemulation.HostApduService
import android.nfc.tech.IsoDep
import android.os.Bundle
import com.hopdrop.app.core.Handshake
import com.hopdrop.app.core.Paired
import com.hopdrop.app.core.TapCodec
import kotlinx.coroutines.delay
import java.io.IOException
import kotlin.random.Random

/** Makes this phone answer like a contactless card, but only while the connect screen is open. */
class TapService : HostApduService() {
    override fun processCommandApdu(command: ByteArray, extras: Bundle?): ByteArray {
        lastTouched = System.nanoTime()
        return TapCodec.respond(command, answer)
    }

    override fun onDeactivated(reason: Int) { onLifted?.invoke() }

    companion object {
        @Volatile var answer: ((ByteArray) -> ByteArray?)? = null
        @Volatile var onLifted: (() -> Unit)? = null
        @Volatile var lastTouched = 0L
    }
}

enum class TapSupport { Ready, Off, None }

/**
 * Connects by touch. A phone can either read or answer, never both at once, so
 * each one keeps switching at random moments until the two differ.
 */
internal class Tap(
    private val activity: Activity,
    private val newStarter: () -> Handshake.Starter,
    newResponder: () -> Handshake.Responder,
    private val onPaired: (Paired) -> Unit,
) {
    private val adapter: NfcAdapter? = NfcAdapter.getDefaultAdapter(activity)
    private val component = ComponentName(activity, TapService::class.java)
    @Volatile private var reading = false
    private var responder = newResponder()

    init {
        TapService.answer = { message ->
            // A new touch starts from the beginning.
            if (message.firstOrNull() == 1.toByte()) responder = newResponder()
            responder.answer(message)
        }
        // Wait until the phones part, so the last answer is not cut off.
        TapService.onLifted = { responder.result?.let(onPaired) }
    }

    suspend fun run() {
        val nfc = adapter ?: return
        try {
            CardEmulation.getInstance(nfc).setPreferredService(activity, component)
        } catch (_: RuntimeException) {
            // Some phones have NFC but cannot answer like a card. They can still read.
        }
        while (true) {
            val touchedRecently = (System.nanoTime() - TapService.lastTouched) / 1_000_000 < 1_500
            if (!nfc.isEnabled || touchedRecently) {
                delay(500)
                responder.result?.let(onPaired)
                continue
            }
            setReading(nfc, true)
            delay(Random.nextLong(450, 900))
            while (reading) delay(100)
            setReading(nfc, false)
            delay(Random.nextLong(700, 1_300))
        }
    }

    private fun setReading(nfc: NfcAdapter, on: Boolean) = try {
        if (on) {
            val flags = NfcAdapter.FLAG_READER_NFC_A or NfcAdapter.FLAG_READER_NFC_B or
                NfcAdapter.FLAG_READER_SKIP_NDEF_CHECK or NfcAdapter.FLAG_READER_NO_PLATFORM_SOUNDS
            nfc.enableReaderMode(activity, { read(it) }, flags, null)
        } else {
            nfc.disableReaderMode(activity)
        }
    } catch (_: RuntimeException) {
        // The screen is going away.
    }

    private fun read(tag: Tag) {
        val card = IsoDep.get(tag) ?: return
        reading = true
        try {
            card.connect()
            card.timeout = 3_000
            onPaired(TapCodec.read(newStarter()) { card.transceive(it) })
        } catch (_: IOException) {
            // Moved apart too soon, or not a phone with this screen open. They can touch again.
        } catch (_: SecurityException) {
            // The tag went out of date.
        } finally {
            try { card.close() } catch (_: Exception) {}
            reading = false
        }
    }

    fun stop() {
        TapService.answer = null
        TapService.onLifted = null
        val nfc = adapter ?: return
        setReading(nfc, false)
        try { CardEmulation.getInstance(nfc).unsetPreferredService(activity) } catch (_: RuntimeException) {}
    }

    companion object {
        fun support(context: Context): TapSupport {
            val nfc = NfcAdapter.getDefaultAdapter(context)
            return when {
                nfc == null || !context.packageManager.hasSystemFeature(PackageManager.FEATURE_NFC_HOST_CARD_EMULATION) -> TapSupport.None
                nfc.isEnabled -> TapSupport.Ready
                else -> TapSupport.Off
            }
        }
    }
}
