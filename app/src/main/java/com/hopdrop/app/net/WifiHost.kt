package com.hopdrop.app.net

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.net.wifi.WifiManager
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import com.hopdrop.app.core.Invite
import com.hopdrop.app.core.LinkKind
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.net.InetAddress
import java.security.SecureRandom
import kotlin.coroutines.resume

data class Link(val ssid: String, val passphrase: String, val address: InetAddress, val is5GHz: Boolean, val kind: LinkKind)

/** One way of making a private Wi-Fi link that other phones can join. */
interface LinkHost {
    suspend fun start(): Link
    suspend fun stop()
}

/** Creates the private Wi-Fi link that the other phone joins. */
@SuppressLint("MissingPermission") // The screens ask for permission first.
class WifiHost(
    private val context: Context,
    /** Details already promised to the other phone, or null to make new ones. */
    private val plan: Invite? = null,
) : LinkHost {
    private val p2p = P2p(context)

    override suspend fun start(): Link {
        if (!context.packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI_DIRECT)) {
            throw IOException("This phone does not support Wi-Fi Direct.")
        }
        val wifi = context.applicationContext.getSystemService(WifiManager::class.java)
        if (!wifi.isWifiEnabled) throw IOException("Turn on Wi-Fi, then try again. You don't need to join a network.")

        p2p.removeGroup() // A group left over from an earlier session blocks a new one.
        val ssid = plan?.ssid ?: ("DIRECT-" + randomText(2) + "-Hopdrop")
        val passphrase = plan?.passphrase ?: randomText(12)
        val bands = if (plan?.kind == LinkKind.Direct2) {
            // The other phone can only use 2.4 GHz, so never pick a band it cannot see.
            listOf(WifiP2pConfig.GROUP_OWNER_BAND_2GHZ, WifiP2pConfig.GROUP_OWNER_BAND_AUTO)
        } else if (wifi.is5GHzBandSupported) {
            listOf(WifiP2pConfig.GROUP_OWNER_BAND_5GHZ, WifiP2pConfig.GROUP_OWNER_BAND_AUTO)
        } else {
            listOf(WifiP2pConfig.GROUP_OWNER_BAND_AUTO)
        }
        for (band in bands) {
            val config = WifiP2pConfig.Builder()
                .setNetworkName(ssid)
                .setPassphrase(passphrase)
                .setGroupOperatingBand(band)
                .build()
            if (p2p.createGroup(config)) {
                val link = withTimeoutOrNull(12_000) { awaitLink(ssid, passphrase) }
                if (link != null) return link
            }
            p2p.removeGroup()
            delay(500)
        }
        throw IOException("Could not create the Wi-Fi link. Turn off your hotspot, switch Wi-Fi off and on, then try again.")
    }

    private suspend fun awaitLink(ssid: String, passphrase: String): Link {
        while (true) {
            val info = p2p.connectionInfo()
            val group = p2p.groupInfo()
            val address = info?.groupOwnerAddress
            if (info != null && info.groupFormed && info.isGroupOwner && address != null && group != null) {
                val fast = group.frequency >= 5000
                return Link(group.networkName ?: ssid, group.passphrase ?: passphrase, address, fast,
                    if (fast) LinkKind.Direct5 else LinkKind.Direct2)
            }
            delay(250)
        }
    }

    override suspend fun stop() {
        p2p.removeGroup()
        p2p.close()
    }

    companion object {
        /** Android gives the phone that makes a Wi-Fi Direct link this address. */
        const val USUAL_ADDRESS = "192.168.49.1"

        /** Lower-case letters and digits, without the ones that look alike. */
        fun randomText(length: Int): String {
            val alphabet = "abcdefghjkmnpqrstuvwxyz23456789"
            val random = SecureRandom()
            return (1..length).map { alphabet[random.nextInt(alphabet.length)] }.joinToString("")
        }
    }
}

/** Turns WifiP2pManager's callbacks into suspend functions. */
@SuppressLint("MissingPermission")
internal class P2p(context: Context) {
    private val manager: WifiP2pManager = context.getSystemService(WifiP2pManager::class.java)
        ?: throw IOException("This phone does not support Wi-Fi Direct.")
    private val channel: WifiP2pManager.Channel = manager.initialize(context, context.mainLooper, null)
        ?: throw IOException("Wi-Fi Direct is not available right now.")

    private suspend fun action(block: (WifiP2pManager.ActionListener) -> Unit): Boolean =
        withTimeoutOrNull(10_000) {
            suspendCancellableCoroutine<Boolean> { c ->
                block(object : WifiP2pManager.ActionListener {
                    override fun onSuccess() { if (c.isActive) c.resume(true) }
                    override fun onFailure(reason: Int) { if (c.isActive) c.resume(false) }
                })
            }
        } ?: false

    suspend fun createGroup(config: WifiP2pConfig) = action { manager.createGroup(channel, config, it) }
    suspend fun connect(config: WifiP2pConfig) = action { manager.connect(channel, config, it) }
    suspend fun cancelConnect() = action { manager.cancelConnect(channel, it) }
    suspend fun removeGroup() = action { manager.removeGroup(channel, it) }

    suspend fun connectionInfo(): WifiP2pInfo? = withTimeoutOrNull(3_000) {
        suspendCancellableCoroutine<WifiP2pInfo?> { c ->
            manager.requestConnectionInfo(channel) { if (c.isActive) c.resume(it) }
        }
    }

    suspend fun groupInfo(): WifiP2pGroup? = withTimeoutOrNull(3_000) {
        suspendCancellableCoroutine<WifiP2pGroup?> { c ->
            manager.requestGroupInfo(channel) { if (c.isActive) c.resume(it) }
        }
    }

    fun close() = channel.close()
}
