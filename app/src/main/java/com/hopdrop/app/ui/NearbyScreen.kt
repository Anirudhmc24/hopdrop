package com.hopdrop.app.ui

import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.hopdrop.app.Pairing
import com.hopdrop.app.Session
import com.hopdrop.app.core.Paired
import com.hopdrop.app.nearby.NearbyHub
import com.hopdrop.app.nearby.TapSupport

/** Both phones open this. They touch, or one picks the other from the list. */
@Composable
fun NearbyScreen(onBack: () -> Unit, onUseCode: () -> Unit, onPaired: (Paired) -> Unit) {
    val context = LocalContext.current
    val hub = remember { NearbyHub(context as Activity, onPaired) }
    DisposableEffect(hub) {
        hub.start()
        onDispose { hub.stop() }
    }
    val state by hub.state.collectAsState()
    BackHandler(onBack = onBack)

    Column(
        Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text(
            if (state.tap == TapSupport.Ready) "Touch the two phones together" else "Pick the other phone",
            style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold,
        )
        Text(
            "Open this screen on both phones." + when (state.tap) {
                TapSupport.Ready -> " Hold them back to back, and move them slowly until they connect. Or pick the other phone below."
                TapSupport.Off -> " Turn on NFC on both to connect by touching."
                TapSupport.None -> " This phone can't connect by touching, so use the list."
            },
            style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (state.tap == TapSupport.Off) {
            FilledTonalButton(onClick = { context.startActivity(Intent(Settings.ACTION_NFC_SETTINGS)) }) { Text("Turn on NFC") }
        }

        Text("Nearby phones", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        when {
            !Permissions.hasBluetooth(context) -> {
                Text("Allow Nearby devices to see phones here.")
                FilledTonalButton(onClick = { context.openAppSettings() }) { Text("Open Settings") }
            }
            !state.bluetoothOn -> {
                Text("Bluetooth is off.")
                FilledTonalButton(onClick = { context.startActivity(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)) }) { Text("Turn on Bluetooth") }
            }
            else -> {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                if (state.phones.isEmpty()) Text("Looking for phones with this screen open.")
                state.phones.forEach { phone ->
                    Button(
                        onClick = { hub.connect(phone) },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 64.dp),
                        enabled = state.pairingWith == null,
                    ) { Text(phone.name, style = MaterialTheme.typography.titleMedium) }
                }
            }
        }
        state.pairingWith?.let { Text("Contacting $it") }
        if (state.problem.isNotEmpty()) Text(state.problem, color = MaterialTheme.colorScheme.error)

        OutlinedButton(onUseCode, Modifier.fillMaxWidth().heightIn(min = 56.dp)) { Text("Show a code instead") }
        TextButton(onBack) { Text("Back") }
    }
}

/** Asks both owners before anything is shared. */
@Composable
fun PairScreen(pairing: Pairing) {
    BackHandler { Session.stop() }
    Column(
        Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text(
            if (pairing.accepted) "Connecting to ${pairing.name}" else "Connect to ${pairing.name}?",
            style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold,
        )
        Text("Check that both phones show this number:", color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(pairing.code, style = MaterialTheme.typography.displaySmall, fontWeight = FontWeight.Bold)
        if (pairing.accepted) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            Text("This can take up to a minute. Tap Connect on the other phone too.")
        } else {
            Text(SHARING, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Button({ Session.acceptPairing() }, Modifier.fillMaxWidth().heightIn(min = 64.dp)) {
                Text("Connect", style = MaterialTheme.typography.titleMedium)
            }
        }
        OutlinedButton({ Session.stop() }, Modifier.fillMaxWidth().heightIn(min = 56.dp)) { Text("Cancel") }
    }
}
