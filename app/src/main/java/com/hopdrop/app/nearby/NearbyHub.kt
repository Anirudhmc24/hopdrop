package com.hopdrop.app.nearby

import android.app.Activity
import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import android.provider.Settings
import com.hopdrop.app.core.Handshake
import com.hopdrop.app.core.Invite
import com.hopdrop.app.core.LinkKind
import com.hopdrop.app.core.Paired
import com.hopdrop.app.net.WifiHost
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.random.Random

data class NearbyState(
    val phones: List<NearbyPhone> = emptyList(),
    val bluetoothOn: Boolean = true,
    val tap: TapSupport = TapSupport.None,
    val pairingWith: String? = null,
    val problem: String = "",
)

/** Runs touch and Bluetooth together while the connect screen is open, and reports the first match. */
class NearbyHub(private val activity: Activity, private val onPaired: (Paired) -> Unit) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val mutable = MutableStateFlow(NearbyState(tap = Tap.support(activity)))
    val state: StateFlow<NearbyState> = mutable

    private val done = AtomicBoolean(false)
    private val name = deviceName(activity)
    private val fast = activity.applicationContext.getSystemService(WifiManager::class.java).is5GHzBandSupported

    private val tap = Tap(activity, ::starter, ::responder, ::finish)
    private val bluetooth = BluetoothFinder(activity.applicationContext, name, ::starter, ::responder,
        { phones -> mutable.update { it.copy(phones = phones) } }, ::finish)

    fun start() {
        scope.launch { tap.run() }
        scope.launch { bluetooth.listLoop() }
        scope.launch {
            // Keeps checking, because people switch Bluetooth or NFC on while looking at this screen.
            while (true) {
                if (!bluetooth.isOn()) bluetooth.stop()
                val on = bluetooth.start()
                mutable.update { it.copy(bluetoothOn = on, tap = Tap.support(activity)) }
                delay(1_500)
            }
        }
    }

    fun connect(phone: NearbyPhone) {
        if (mutable.value.pairingWith != null) return
        mutable.update { it.copy(pairingWith = phone.name, problem = "") }
        scope.launch(Dispatchers.Default) {
            try {
                finish(bluetooth.pair(phone))
            } catch (e: IOException) {
                mutable.update { it.copy(pairingWith = null, problem = e.message.orEmpty()) }
            }
        }
    }

    private fun finish(paired: Paired) {
        if (!done.compareAndSet(false, true)) return
        // A moment for the last answer to reach the other phone before the radios stop.
        scope.launch {
            delay(600)
            onPaired(paired)
        }
    }

    private fun starter() = Handshake.Starter(name, fast)

    /** The details are made up now. The Wi-Fi link that uses them starts once the phones have agreed. */
    private fun responder() = Handshake.Responder(name) { guestFast ->
        Invite(
            ssid = "DIRECT-" + WifiHost.randomText(2) + "-Hopdrop",
            passphrase = WifiHost.randomText(12),
            host = WifiHost.USUAL_ADDRESS,
            port = Random.nextInt(20_000, 60_000),
            token = WifiHost.randomText(12),
            kind = if (fast && guestFast) LinkKind.Direct5 else LinkKind.Direct2,
            browse = true,
        )
    }

    fun stop() {
        scope.cancel()
        tap.stop()
        bluetooth.stop()
    }

    companion object {
        /** The name the owner gave the phone, such as "Anu's phone". */
        fun deviceName(context: Context): String =
            Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME)?.ifBlank { null } ?: Build.MODEL
    }
}
