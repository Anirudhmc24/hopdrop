package com.hopdrop.app.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSpecifier
import android.net.wifi.p2p.WifiP2pConfig
import com.hopdrop.app.core.Invite
import com.hopdrop.app.core.LinkKind
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL

/** Joins the link made by [WifiHost] and opens connections over it. */
class WifiGuest(private val context: Context) {
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val lock = Any()
    private var callback: ConnectivityManager.NetworkCallback? = null
    private var p2p: P2p? = null
    private var left = false
    @Volatile private var network: Network? = null
    @Volatile private var direct = false

    /**
     * Wi-Fi Direct links are joined the Wi-Fi Direct way first, because the normal
     * search prompt hides them on many phones. The prompt is used for hotspots.
     */
    suspend fun join(invite: Invite): Boolean {
        val wifi = context.applicationContext.getSystemService(WifiManager::class.java)
        if (!wifi.isWifiEnabled) throw IOException("Turn on Wi-Fi, then scan again.")
        if (invite.kind == LinkKind.Direct5 && !wifi.is5GHzBandSupported) {
            throw IOException("This phone can't use the faster 5 GHz link. $USE_HOTSPOT")
        }
        if (invite.kind != LinkKind.Hotspot) {
            if (joinDirect(invite)) return true
            closeDirect()
        }
        return joinWithPrompt(invite)
    }

    /** The host's real address, once known. It can differ from the one promised while pairing. */
    @Volatile var hostAddress: InetAddress? = null
        private set

    /** The other phone may still be making its link or waiting for a tap, so this keeps trying. */
    suspend fun joinNearby(invite: Invite): Boolean {
        val wifi = context.applicationContext.getSystemService(WifiManager::class.java)
        if (!wifi.isWifiEnabled) throw IOException("Turn on Wi-Fi on both phones, then connect again.")
        repeat(3) {
            if (joinDirect(invite)) return true
            closeDirect()
            delay(1_000)
        }
        return joinWithPrompt(invite)
    }

    private suspend fun joinWithPrompt(invite: Invite): Boolean {
        val result = CompletableDeferred<Boolean>()
        request(invite, result)
        return result.await()
    }

    private suspend fun joinDirect(invite: Invite): Boolean {
        val link = try {
            P2p(context)
        } catch (e: IOException) {
            return false
        }
        synchronized(lock) { p2p = link }
        link.removeGroup()
        val config = WifiP2pConfig.Builder()
            .setNetworkName(invite.ssid)
            .setPassphrase(invite.passphrase)
            .build()
        if (!link.connect(config)) return false
        val joined = withTimeoutOrNull(20_000) {
            while (true) {
                val info = link.connectionInfo()
                if (info != null && info.groupFormed && !info.isGroupOwner) {
                    hostAddress = info.groupOwnerAddress
                    break
                }
                delay(300)
            }
            true
        } ?: false
        if (!joined) link.cancelConnect()
        direct = joined
        return joined
    }

    private suspend fun closeDirect() {
        val link = synchronized(lock) { p2p.also { p2p = null } }
        link?.removeGroup()
        link?.close()
    }

    private fun request(invite: Invite, result: CompletableDeferred<Boolean>?) {
        val specifier = WifiNetworkSpecifier.Builder()
            .setSsid(invite.ssid)
            .setWpa2Passphrase(invite.passphrase)
            .build()
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .setNetworkSpecifier(specifier)
            .build()
        val next = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                this@WifiGuest.network = network
                result?.complete(true)
            }

            override fun onLost(network: Network) {
                this@WifiGuest.network = null
                val again = synchronized(lock) { !left && callback === this }
                // Downloads wait for up to a minute, so rejoining lets them carry on.
                if (again) request(invite, null)
            }

            override fun onUnavailable() {
                result?.complete(false)
            }
        }
        synchronized(lock) {
            if (left) return
            callback?.let { connectivity.unregister(it) }
            callback = next
            connectivity.requestNetwork(request, next, 60_000)
        }
    }

    fun open(url: String): HttpURLConnection {
        val target = URL(url)
        val connection = if (direct) target.openConnection()
        else (network ?: throw IOException("Not connected")).openConnection(target)
        return connection as HttpURLConnection
    }

    suspend fun leave() {
        synchronized(lock) {
            left = true
            callback?.let { connectivity.unregister(it) }
            callback = null
        }
        network = null
        direct = false
        closeDirect()
    }

    companion object {
        const val USE_HOTSPOT = "On the other phone, tap Use hotspot mode, then scan its new code."
    }

    private fun ConnectivityManager.unregister(callback: ConnectivityManager.NetworkCallback) = try {
        unregisterNetworkCallback(callback)
    } catch (_: IllegalArgumentException) {
        // Android had already dropped it.
    }
}
