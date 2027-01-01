package com.hopdrop.app.net

import android.annotation.SuppressLint
import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import com.hopdrop.app.core.LinkKind
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface

/**
 * Turns on a real hotspot, which every phone can find. Android chooses its name
 * and band, and that is often the slower 2.4 GHz.
 */
@SuppressLint("MissingPermission") // The screens ask for permission first.
class HotspotHost(private val context: Context) : LinkHost {
    @Volatile private var reservation: WifiManager.LocalOnlyHotspotReservation? = null
    @Volatile private var stopped = false

    /** Right after another link closes, Android can start a hotspot with no address. A second try fixes it. */
    override suspend fun start(): Link {
        repeat(2) {
            tryStart()?.let { link -> return link }
            reservation?.close()
            reservation = null
            delay(3_000)
        }
        throw IOException("The hotspot started without an address (${interfaceNames()}). Switch Wi-Fi off and on, then try again.")
    }

    private suspend fun tryStart(): Link? {
        val wifi = context.applicationContext.getSystemService(WifiManager::class.java)
        val before = addresses()
        val started = CompletableDeferred<WifiManager.LocalOnlyHotspotReservation>()
        wifi.startLocalOnlyHotspot(object : WifiManager.LocalOnlyHotspotCallback() {
            override fun onStarted(r: WifiManager.LocalOnlyHotspotReservation) {
                reservation = r
                if (stopped) r.close()
                started.complete(r)
            }

            override fun onFailed(reason: Int) {
                started.completeExceptionally(IOException(
                    "Could not turn on the hotspot. If your normal hotspot is on, turn it off and try again."))
            }
        }, Handler(context.mainLooper))
        val active = withTimeoutOrNull(20_000) { started.await() }
            ?: throw IOException("The hotspot took too long to start. Please try again.")
        val (name, password) = credentials(active)
        val address = withTimeoutOrNull(15_000) { newAddress(before) } ?: return null
        return Link(name, password, address, is5GHz = false, kind = LinkKind.Hotspot)
    }

    @Suppress("DEPRECATION")
    private fun credentials(r: WifiManager.LocalOnlyHotspotReservation): Pair<String, String> {
        val name: String?
        val password: String?
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            name = r.softApConfiguration.ssid
            password = r.softApConfiguration.passphrase
        } else {
            name = r.wifiConfiguration?.SSID
            password = r.wifiConfiguration?.preSharedKey
        }
        if (name.isNullOrEmpty() || password.isNullOrEmpty()) {
            throw IOException("This phone did not share its hotspot name. Please try again.")
        }
        return name.removeSurrounding("\"") to password.removeSurrounding("\"")
    }

    private suspend fun newAddress(before: Set<InetAddress>): InetAddress {
        while (true) {
            (addresses() - before).firstOrNull()?.let { return it }
            delay(250)
        }
    }

    private fun interfaceNames() = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
        .filter { n -> n.inetAddresses.toList().any { it is Inet4Address } }.joinToString { it.name }

    /** Private addresses on Wi-Fi interfaces. Mobile data and VPN interfaces are left out. */
    private fun addresses(): Set<InetAddress> = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
        .filter { n -> listOf("rmnet", "ccmni", "tun", "ppp", "lo", "p2p").none { n.name.startsWith(it) } }
        .flatMap { it.inetAddresses.toList() }
        .filter { it is Inet4Address && it.isSiteLocalAddress }
        .toSet()

    override suspend fun stop() {
        stopped = true
        reservation?.close()
        reservation = null
    }
}
