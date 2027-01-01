package com.hopdrop.app.nearby

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.ParcelUuid
import com.hopdrop.app.core.Handshake
import com.hopdrop.app.core.Paired
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

data class NearbyPhone(val address: String, val name: String, val strength: Int)

/** Shows this phone to others nearby over Bluetooth, lists them, and pairs with one. */
@SuppressLint("MissingPermission") // The screen asks first. A refusal only turns this part off.
internal class BluetoothFinder(
    private val context: Context,
    private val name: String,
    private val newStarter: () -> Handshake.Starter,
    private val newResponder: () -> Handshake.Responder,
    private val onPhones: (List<NearbyPhone>) -> Unit,
    private val onPaired: (Paired) -> Unit,
) {
    private class Found(val device: BluetoothDevice, val phone: NearbyPhone, val seenAt: Long)
    private class Visitor(val responder: Handshake.Responder) {
        @Volatile var reply = ByteArray(0)
        @Volatile var mtu = 23
    }

    private val manager = context.getSystemService(BluetoothManager::class.java)
    private val found = ConcurrentHashMap<String, Found>()
    private val visitors = ConcurrentHashMap<String, Visitor>()
    @Volatile private var server: BluetoothGattServer? = null
    private var started = false

    fun isOn() = manager?.adapter?.isEnabled == true

    /** Returns false if Bluetooth is off or not allowed. */
    fun start(): Boolean {
        if (started) return true
        val adapter = manager?.adapter ?: return false
        if (!adapter.isEnabled) return false
        try {
            server = manager.openGattServer(context, serverCallback)?.also {
                val service = BluetoothGattService(SERVICE, BluetoothGattService.SERVICE_TYPE_PRIMARY)
                service.addCharacteristic(BluetoothGattCharacteristic(EXCHANGE,
                    BluetoothGattCharacteristic.PROPERTY_READ or BluetoothGattCharacteristic.PROPERTY_WRITE,
                    BluetoothGattCharacteristic.PERMISSION_READ or BluetoothGattCharacteristic.PERMISSION_WRITE))
                it.addService(service)
            }
            val id = ParcelUuid(SERVICE)
            adapter.bluetoothLeAdvertiser?.startAdvertising(
                AdvertiseSettings.Builder()
                    .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
                    .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM)
                    .setConnectable(true).build(),
                AdvertiseData.Builder().addServiceUuid(id).build(),
                // The second packet only has room for a short name.
                AdvertiseData.Builder().addServiceData(id, Handshake.nameBytes(name, 13)).build(),
                advertiseCallback,
            )
            adapter.bluetoothLeScanner?.startScan(
                listOf(ScanFilter.Builder().setServiceUuid(id).build()),
                ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(),
                scanCallback,
            )
            started = true
        } catch (e: SecurityException) {
            stop()
        } catch (e: IllegalStateException) {
            stop() // Bluetooth was switched off at that moment.
        }
        return started
    }

    private val advertiseCallback = object : AdvertiseCallback() {}

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(type: Int, result: ScanResult) {
            val label = result.scanRecord?.getServiceData(ParcelUuid(SERVICE))?.toString(Charsets.UTF_8)
                ?.filter { it >= ' ' }?.ifBlank { null } ?: found[result.device.address]?.phone?.name ?: return
            found[result.device.address] = Found(result.device,
                NearbyPhone(result.device.address, label, result.rssi), System.nanoTime())
        }
    }

    /** Refreshes the list once a second, closest first, and drops phones that went away. */
    suspend fun listLoop() {
        while (true) {
            val now = System.nanoTime()
            found.values.removeAll { now - it.seenAt > 8_000_000_000 }
            onPhones(found.values.map { it.phone }.sortedByDescending { it.strength / 10 })
            delay(1_000)
        }
    }

    private val serverCallback = object : BluetoothGattServerCallback() {
        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) visitors[device.address] = Visitor(newResponder())
            else visitors.remove(device.address)
        }

        override fun onMtuChanged(device: BluetoothDevice, mtu: Int) {
            visitors[device.address]?.mtu = mtu
        }

        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice, requestId: Int, characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray,
        ) {
            val visitor = visitors[device.address]
            val reply = if (preparedWrite || offset != 0) null else visitor?.responder?.answer(value)
            if (reply != null) visitor?.reply = reply
            if (responseNeeded) respond(device, requestId, reply != null, 0, null)
        }

        override fun onCharacteristicReadRequest(
            device: BluetoothDevice, requestId: Int, offset: Int, characteristic: BluetoothGattCharacteristic,
        ) {
            val visitor = visitors[device.address]
            if (visitor == null || offset > visitor.reply.size) {
                respond(device, requestId, false, offset, null)
                return
            }
            val part = visitor.reply.copyOfRange(offset, visitor.reply.size)
            respond(device, requestId, true, offset, part)
            // A shorter part than the limit is the last one, so the other phone has everything.
            if (part.size < visitor.mtu - 1) visitor.responder.result?.let(onPaired)
        }
    }

    private fun respond(device: BluetoothDevice, id: Int, ok: Boolean, offset: Int, value: ByteArray?) {
        try {
            server?.sendResponse(device, id, if (ok) BluetoothGatt.GATT_SUCCESS else BluetoothGatt.GATT_FAILURE, offset, value)
        } catch (_: SecurityException) {
        }
    }

    /** Pairs with a phone from the list. A first attempt often fails on busy radios, so it tries three times. */
    suspend fun pair(phone: NearbyPhone): Paired {
        val device = found[phone.address]?.device ?: throw IOException("${phone.name} is no longer nearby.")
        repeat(3) { attempt ->
            val paired = withTimeoutOrNull(12_000) {
                try { exchange(device) } catch (e: IOException) { null } catch (e: SecurityException) { null }
            }
            if (paired != null) return paired
            delay(500L * (attempt + 1))
        }
        throw IOException("Could not reach ${phone.name}. Keep this screen open on both phones and try again.")
    }

    private class Event(val kind: String, val ok: Boolean, val value: ByteArray = ByteArray(0))

    @Suppress("DEPRECATION") // The older calls work on every version this app supports.
    private suspend fun exchange(device: BluetoothDevice): Paired {
        val events = Channel<Event>(Channel.UNLIMITED)
        val gatt = device.connectGatt(context, false, object : BluetoothGattCallback() {
            override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                val up = newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS
                events.trySend(Event(if (up) "connected" else "lost", up))
            }
            override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
                events.trySend(Event("mtu", status == BluetoothGatt.GATT_SUCCESS && mtu >= 130))
            }
            override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
                events.trySend(Event("services", status == BluetoothGatt.GATT_SUCCESS))
            }
            override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
                events.trySend(Event("written", status == BluetoothGatt.GATT_SUCCESS))
            }
            @Deprecated("Deprecated in Java")
            override fun onCharacteristicRead(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
                events.trySend(Event("read", status == BluetoothGatt.GATT_SUCCESS, characteristic.value ?: ByteArray(0)))
            }
        }, BluetoothDevice.TRANSPORT_LE) ?: throw IOException("Bluetooth is not ready")

        suspend fun expect(kind: String): ByteArray {
            while (true) {
                val e = events.receive()
                if (e.kind == "lost" || (e.kind == kind && !e.ok)) throw IOException("Bluetooth dropped at $kind")
                if (e.kind == kind) return e.value
            }
        }

        try {
            expect("connected")
            if (!gatt.requestMtu(517)) throw IOException("No room for the keys")
            expect("mtu")
            gatt.discoverServices()
            expect("services")
            val point = gatt.getService(SERVICE)?.getCharacteristic(EXCHANGE) ?: throw IOException("Not on the connect screen")
            suspend fun ask(message: ByteArray): ByteArray {
                point.value = message
                if (!gatt.writeCharacteristic(point)) throw IOException("Busy")
                expect("written")
                if (!gatt.readCharacteristic(point)) throw IOException("Busy")
                return expect("read")
            }
            val starter = newStarter()
            return starter.finish(ask(starter.second(ask(starter.first()))))
        } finally {
            gatt.disconnect()
            gatt.close()
        }
    }

    fun stop() {
        started = false
        val adapter = manager?.adapter
        try { adapter?.bluetoothLeAdvertiser?.stopAdvertising(advertiseCallback) } catch (_: RuntimeException) {}
        try { adapter?.bluetoothLeScanner?.stopScan(scanCallback) } catch (_: RuntimeException) {}
        try { server?.close() } catch (_: RuntimeException) {}
        server = null
        found.clear()
        visitors.clear()
    }

    private companion object {
        val SERVICE: UUID = UUID.fromString("7b1f0c52-5d0e-4a63-9d5e-4f6f70647270")
        val EXCHANGE: UUID = UUID.fromString("7b1f0c53-5d0e-4a63-9d5e-4f6f70647270")
    }
}
