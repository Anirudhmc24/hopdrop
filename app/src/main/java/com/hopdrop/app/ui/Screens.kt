package com.hopdrop.app.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.hopdrop.app.Phase
import com.hopdrop.app.Session
import com.hopdrop.app.SessionState
import com.hopdrop.app.core.BrowserPage
import com.hopdrop.app.core.Invite
import com.hopdrop.app.core.LinkKind
import com.hopdrop.app.media.Picked
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions

private data class Notice(val text: String, val button: String, val canCancel: Boolean = false, val action: () -> Unit)

internal const val SHARING = "While connected, both phones can see and download the photos and videos that each one has allowed Hopdrop to use."

@Composable
fun HopdropApp(state: SessionState, onScreen: Boolean) {
    val context = LocalContext.current
    var nearby by remember { mutableStateOf(false) }
    var picking by remember { mutableStateOf(false) }
    var forIphone by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<Notice?>(null) }
    var afterPermission by remember { mutableStateOf<(() -> Unit)?>(null) }

    // Carry on even if photos are refused. That phone can still download from the other one.
    val askGallery = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        val next = afterPermission
        afterPermission = null
        next?.invoke()
    }

    fun withGallery(action: () -> Unit) {
        if (Permissions.hasGallery(context)) action() else {
            afterPermission = action
            askGallery.launch(Permissions.gallery)
        }
    }

    // Carry on without it too. Touching still works, and the screen explains the empty list.
    val askBluetooth = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { nearby = true }

    val scanner = rememberLauncherForActivityResult(ScanContract()) { result ->
        val text = result.contents
        if (text != null) {
            val invite = Invite.parse(text)
            if (invite != null && invite.browse) {
                notice = Notice("Connect to this phone? $SHARING", "Connect", canCancel = true) {
                    withGallery { Session.receive(context, invite) }
                }
            } else if (invite != null) Session.receive(context, invite)
            else notice = Notice(if (text.startsWith("WIFI:") || text.startsWith("http://")) {
                "That code is for iPhones. On the other phone, tap Connect with a code and scan that code."
            } else if (Invite.looksLikeHopdrop(text)) {
                "The phones have different versions of Hopdrop. Install the same version on both. The version is at the bottom of the first screen."
            } else "That is not a Hopdrop code. It says: ${text.take(60)}", "OK") {}
        }
    }
    val askWifi = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        val next = afterPermission
        afterPermission = null
        if (Permissions.hasWifi(context)) next?.invoke()
        else notice = Notice("Hopdrop needs this permission to connect to the other phone. You can allow it in Settings.", "Open Settings") {
            context.openAppSettings()
        }
    }

    val scan = {
        scanner.launch(
            ScanOptions()
                .setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                .setPrompt("Scan the code on the other phone")
                .setBeepEnabled(false)
                .setOrientationLocked(false)
        )
    }
    val askCamera = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) scan()
        else notice = Notice("Hopdrop needs the camera to scan the code. You can allow it in Settings.", "Open Settings") {
            context.openAppSettings()
        }
    }

    fun withWifi(action: () -> Unit) {
        val ready = {
            if (Permissions.locationSwitchNeeded(context)) {
                notice = Notice("Turn on Location. This Android version needs it to connect two phones directly. Hopdrop does not read where you are.", "Turn on") {
                    context.startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
                }
            } else action()
        }
        if (Permissions.hasWifi(context)) ready() else {
            afterPermission = ready
            askWifi.launch(Permissions.wifi)
        }
    }

    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        when {
            state.phase == Phase.Connected -> BrowseScreen(state)
            state.pairing != null && state.phase in listOf(Phase.Preparing, Phase.Hosting, Phase.Joining) -> PairScreen(state.pairing)
            state.phase != Phase.Idle -> LiveScreen(state, forIphone)
            nearby && onScreen -> NearbyScreen(
                onBack = { nearby = false },
                onUseCode = {
                    nearby = false
                    Session.hostBrowsing(context)
                },
                onPaired = {
                    nearby = false
                    Session.connectNearby(context, it)
                },
            )
            picking -> PickerScreen(
                onBack = { picking = false },
                onSend = { chosen: List<Picked> ->
                    withWifi {
                        picking = false
                        forIphone = false
                        Session.host(context, chosen)
                    }
                },
            )
            else -> HomeScreen(
                onNearby = {
                    withWifi {
                        withGallery {
                            if (Permissions.hasBluetooth(context)) nearby = true else askBluetooth.launch(Permissions.bluetooth)
                        }
                    }
                },
                onConnect = { withWifi { withGallery { Session.hostBrowsing(context) } } },
                onSend = { picking = true },
                onReceive = {
                    withWifi {
                        if (Permissions.hasCamera(context)) scan() else askCamera.launch(Manifest.permission.CAMERA)
                    }
                },
                onFromIphone = {
                    withWifi {
                        forIphone = true
                        Session.host(context, emptyList())
                    }
                },
            )
        }
    }

    notice?.let { n ->
        AlertDialog(
            onDismissRequest = { notice = null },
            text = { Text(n.text) },
            confirmButton = { TextButton(onClick = { notice = null; n.action() }) { Text(n.button) } },
            dismissButton = { if (n.canCancel) TextButton(onClick = { notice = null }) { Text("Cancel") } },
        )
    }
}

internal fun Context.openAppSettings() = startActivity(
    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))

@Composable
private fun HomeScreen(onNearby: () -> Unit, onConnect: () -> Unit, onSend: () -> Unit, onReceive: () -> Unit, onFromIphone: () -> Unit) {
    Column(
        Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Hopdrop", style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(24.dp))
        Text("Send the original, straight to the next phone.", style = MaterialTheme.typography.displaySmall, fontWeight = FontWeight.SemiBold)
        Text(
            "No internet, no mobile data, no compression. Keep the phones close together.",
            style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(24.dp))
        Button(onNearby, Modifier.fillMaxWidth().heightIn(min = 64.dp)) {
            Text("Connect a nearby phone", style = MaterialTheme.typography.titleMedium)
        }
        OutlinedButton(onConnect, Modifier.fillMaxWidth().heightIn(min = 64.dp)) {
            Text("Connect with a code", style = MaterialTheme.typography.titleMedium)
        }
        OutlinedButton(onReceive, Modifier.fillMaxWidth().heightIn(min = 64.dp)) {
            Text("Scan a code", style = MaterialTheme.typography.titleMedium)
        }
        OutlinedButton(onSend, Modifier.fillMaxWidth().heightIn(min = 64.dp)) {
            Text("Send only what I choose", style = MaterialTheme.typography.titleMedium)
        }
        OutlinedButton(onFromIphone, Modifier.fillMaxWidth().heightIn(min = 64.dp)) {
            Text("Receive from iPhone", style = MaterialTheme.typography.titleMedium)
        }
        val context = LocalContext.current
        val version = remember { context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty() }
        Text("Version $version. Use the same version on both phones.", color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun LiveScreen(state: SessionState, forIphone: Boolean) {
    val context = LocalContext.current
    var confirmStop by remember { mutableStateOf(false) }
    val busy = state.phase == Phase.Hosting || state.phase == Phase.Receiving
    BackHandler { if (busy) confirmStop = true else Session.stop() }

    Column(
        Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        when (state.phase) {
            Phase.Idle, Phase.Connected -> Unit
            Phase.Preparing -> Waiting("Creating a private Wi-Fi link")
            Phase.Joining -> Waiting("Joining the other phone. This can take up to a minute. If Android asks, tap Connect.")
            Phase.Hosting -> Hosting(state, forIphone)
            Phase.Receiving -> Receiving(state)
            Phase.Finished -> Finished(state)
            Phase.Failed -> Title("Not connected", state.message)
        }
        val invite = state.retryInvite
        if (invite != null) {
            Button(
                onClick = { Session.receive(context, invite, only = state.retryIds) },
                modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
            ) { Text(if (state.phase == Phase.Failed) "Try the same code again" else "Get the missing files") }
        }
        OutlinedButton(
            onClick = { if (busy) confirmStop = true else Session.stop() },
            modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
        ) {
            Text(when (state.phase) {
                Phase.Finished, Phase.Failed -> "Back to start"
                Phase.Hosting -> "Stop sharing"
                else -> "Cancel"
            })
        }
    }

    if (confirmStop) {
        AlertDialog(
            onDismissRequest = { confirmStop = false },
            title = { Text("Stop now?") },
            text = { Text("The phones disconnect. Files that already arrived are kept.") },
            confirmButton = { TextButton(onClick = { confirmStop = false; Session.stop() }) { Text("Stop") } },
            dismissButton = { TextButton(onClick = { confirmStop = false }) { Text("Keep going") } },
        )
    }
}

@Composable
private fun Title(title: String, detail: String = "") {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(title, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold)
        if (detail.isNotEmpty()) {
            Text(detail, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun Waiting(text: String) {
    Spacer(Modifier.height(96.dp))
    CircularProgressIndicator()
    Text(text, style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
    Spacer(Modifier.height(48.dp))
}

@Composable
private fun Hosting(state: SessionState, forIphone: Boolean) {
    val invite = state.invite ?: return
    if (invite.browse) {
        Title("Connect the other phone", SHARING)
        Step("On the other phone, open Hopdrop, tap Scan a code and scan this")
        QrCode(invite.toQr(), "Hopdrop code")
        LinkHelp(state, invite)
        return
    }
    val receiveOnly = state.offered == 0
    var iphone by remember { mutableStateOf(forIphone) }
    var joined by remember { mutableStateOf(false) }
    Title(
        if (receiveOnly) "Ready to receive" else "Ready to send",
        if (receiveOnly) "" else "${count(state.offered)}, ${BrowserPage.formatSize(state.totalBytes)}",
    )
    if (!receiveOnly) {
        TabRow(selectedTabIndex = if (iphone) 1 else 0) {
            Tab(selected = !iphone, onClick = { iphone = false }, text = { Text("Android") })
            Tab(selected = iphone, onClick = { iphone = true }, text = { Text("iPhone") })
        }
    }
    if (iphone || receiveOnly) {
        // One code at a time, so the camera cannot pick up the wrong one.
        if (state.pageOpened) {
            Step("Connected. The page is open on the other phone.")
        } else if (!joined) {
            Step("Step 1 of 2: join the Wi-Fi")
            Text("Scan with the iPhone camera, then tap Join. No page opens yet.", textAlign = TextAlign.Center)
            QrCode(invite.toWifiQr(), "Wi-Fi code")
            Text("Wi-Fi: ${invite.ssid}\nPassword: ${invite.passphrase}", textAlign = TextAlign.Center, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Button(onClick = { joined = true }, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp)) {
                Text("It has joined, show the page code")
            }
        } else {
            Step("Step 2 of 2: open the page")
            Text("Scan with the same camera, or type this address in Safari:", textAlign = TextAlign.Center)
            Text(invite.baseUrl, style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
            QrCode(invite.baseUrl + "/", "Page code")
            Text(
                "Page not opening? On that phone, check that Wi-Fi shows ${invite.ssid}, choose to stay connected if it says there is no internet, and turn off mobile data and any VPN.",
                textAlign = TextAlign.Center, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            TextButton(onClick = { joined = false }) { Text("Show the Wi-Fi code again") }
        }
    } else {
        Step("On the other phone, open Hopdrop, tap Scan a code and scan this")
        QrCode(invite.toQr(), "Hopdrop code")
        Text("The normal camera app cannot open this code. For a phone without Hopdrop, use the iPhone tab.", textAlign = TextAlign.Center, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    LinkHelp(state, invite)
    if (state.sentBytes > 0) {
        Stat("Sent", "${state.sentFiles} of ${state.offered} files, ${BrowserPage.formatSize(state.sentBytes)}")
    }
    if (state.receivedBytes > 0) Stat("Received", "${count(state.receivedFiles)}, ${BrowserPage.formatSize(state.receivedBytes)}")
    if (state.bytesPerSecond > 0) Stat("Speed", speed(state.bytesPerSecond))
    if (state.skipped.isNotEmpty()) Problem("Could not open these, so they are not included:", state.skipped)
    if (state.failed.isNotEmpty()) Problem("These did not finish. Send them again from the iPhone:", state.failed)
}

/** Says how the phones are linked, and offers the hotspot when they cannot find each other. */
@Composable
private fun LinkHelp(state: SessionState, invite: Invite) {
    if (invite.kind == LinkKind.Hotspot) {
        Text("Hotspot mode is on: ${invite.ssid}. It is easier to find but can be slower for large videos.", textAlign = TextAlign.Center, color = MaterialTheme.colorScheme.onSurfaceVariant)
    } else if (state.sentBytes == 0L && state.receivedBytes == 0L) {
        val context = LocalContext.current
        OutlinedButton(onClick = { Session.switchToHotspot(context) }, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp)) {
            Text("Can't connect? Use hotspot mode")
        }
    }
    if (!state.is5GHz && invite.kind != LinkKind.Hotspot) {
        Text("This link uses the slower 2.4 GHz band, so large videos will take longer.", color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun Receiving(state: SessionState) {
    val fraction = if (state.totalBytes > 0) (state.receivedBytes.toFloat() / state.totalBytes).coerceIn(0f, 1f) else 0f
    Title("${(fraction * 100).toInt()}%", "${state.receivedFiles} of ${state.totalFiles} files")
    LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth().height(10.dp))
    Stat("Received", "${BrowserPage.formatSize(state.receivedBytes)} of ${BrowserPage.formatSize(state.totalBytes)}")
    Stat("Speed", speed(state.bytesPerSecond))
    if (state.bytesPerSecond > 0) {
        Stat("Time left", timeLeft((state.totalBytes - state.receivedBytes) / state.bytesPerSecond))
    }
}

@Composable
private fun Finished(state: SessionState) {
    if (state.peerName != null) {
        Title("Disconnected", "${state.peerName} ended the connection. Files that already arrived are in Pictures/Hopdrop and Movies/Hopdrop.")
        return
    }
    if (state.failed.isEmpty()) {
        Title("All ${count(state.receivedFiles)} arrived", "Each one was checked and matches the original exactly.")
    } else {
        Title("${state.receivedFiles} of ${state.totalFiles} files arrived", state.message)
        Problem("Still missing:", state.failed)
    }
    Text(
        "Photos are in Pictures/Hopdrop, videos in Movies/Hopdrop and other files in Download/Hopdrop.",
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun Step(text: String) = Text(text, style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)

@Composable
private fun Stat(label: String, value: String) {
    Column(Modifier.fillMaxWidth()) {
        Text(label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.titleLarge)
    }
}

@Composable
private fun Problem(intro: String, names: List<String>) {
    val more = if (names.size > 5) "\nand ${names.size - 5} more" else ""
    Text(intro + "\n" + names.take(5).joinToString("\n") + more, Modifier.fillMaxWidth(), color = MaterialTheme.colorScheme.error)
}

internal fun count(files: Int) = if (files == 1) "1 file" else "$files files"
internal fun speed(bytes: Long) = "%.1f MB/s".format(bytes / 1e6)
private fun timeLeft(seconds: Long) = when {
    seconds < 60 -> "${seconds + 1} sec"
    seconds < 3600 -> "${seconds / 60} min ${seconds % 60} sec"
    else -> "${seconds / 3600} hr ${seconds % 3600 / 60} min"
}
