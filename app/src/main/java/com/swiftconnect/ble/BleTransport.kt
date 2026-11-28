package com.swiftconnect.ble

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.ParcelUuid
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class Peer(val deviceId: UUID, val device: BluetoothDevice)
/** One advertisement from another SwiftConnect phone. [version] changes when its earbud situation changes. */
data class Sighting(val deviceId: UUID, val version: Int, val device: BluetoothDevice)

sealed interface BleResult<out T> {
    data class Success<T>(val value: T) : BleResult<T>
    data class Failure(val reason: String) : BleResult<Nothing>
}

/** This installs permanent ID. Advertised over BLE, and used later to identify registered devices. */
object LocalIdentity {
    fun deviceId(context: Context): UUID {
        val prefs = context.getSharedPreferences("swiftconnect", Context.MODE_PRIVATE)
        prefs.getString("device_id", null)?.let { return UUID.fromString(it) }
        val id = UUID.randomUUID()
        prefs.edit().putString("device_id", id.toString()).apply()
        return id
    }
}

/**
 * BLE request/reply transport.
 *  - Server side: advertises + GATT server. Incoming requests go to [requestHandler]; its result is sent back.
 *  - Client side: [findPeer] scans, [request] connects, sends and waits for the reply.
 */
@SuppressLint("MissingPermission") // checked in hasPermissions()
class BleTransport private constructor(context: Context) {

    private val appContext = context.applicationContext
    private val manager = appContext.getSystemService(BluetoothManager::class.java)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val localId: UUID = LocalIdentity.deviceId(appContext)

    /** Runs on the receiving phone for each incoming request. Return the reply bytes, or null for no reply. */
    @Volatile
    var requestHandler: (suspend (ByteArray) -> ByteArray?)? = null

    private var server: BluetoothGattServer? = null
    private var serverChar: BluetoothGattCharacteristic? = null
    private var advertiseCallback: AdvertiseCallback? = null
    private val stateVersion = AtomicInteger(0)

    fun hasPermissions(): Boolean = listOf(
        Manifest.permission.BLUETOOTH_CONNECT,
        Manifest.permission.BLUETOOTH_SCAN,
        Manifest.permission.BLUETOOTH_ADVERTISE
    ).all { appContext.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    // ------------------------------------------------------------------ server

    /** Safe to call repeatedly. Call again after permissions are granted. */
    @Synchronized
    fun startServer() {
        if (server != null || !hasPermissions()) return
        val adapter = manager?.adapter ?: return
        if (!adapter.isEnabled) return

        val srv = manager.openGattServer(appContext, serverCallback) ?: return
        val ch = BluetoothGattCharacteristic(
            CHAR_UUID,
            BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_NOTIFY,
            BluetoothGattCharacteristic.PERMISSION_WRITE
        )
        ch.addDescriptor(
            BluetoothGattDescriptor(
                CCCD_UUID,
                BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE
            )
        )
        val svc = BluetoothGattService(SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        svc.addCharacteristic(ch)

        server = srv
        serverChar = ch
        srv.addService(svc) // advertising starts in onServiceAdded
    }

    @Synchronized
    fun stopServer() {
        advertiseCallback?.let { manager?.adapter?.bluetoothLeAdvertiser?.stopAdvertising(it) }
        advertiseCallback = null
        server?.close()
        server = null
        serverChar = null
    }

    private fun startAdvertising() {
        val advertiser = manager?.adapter?.bluetoothLeAdvertiser ?: return
        advertiseCallback?.let { advertiser.stopAdvertising(it) } // makes this safe to call again
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_BALANCED)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .setConnectable(true)
            .setTimeout(0)
            .build()
        val data = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .addServiceUuid(ParcelUuid(SERVICE_UUID))
            .build()
        // 16 bytes device id + 1 byte state version.
        val scanResponse = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .addManufacturerData(
                MANUFACTURER_ID,
                uuidToBytes(localId) + byteArrayOf(stateVersion.get().toByte())
            )
            .build()
        val cb = object : AdvertiseCallback() {
            override fun onStartSuccess(settingsInEffect: AdvertiseSettings) {
                Log.i(TAG, "advertising started")
            }
            override fun onStartFailure(errorCode: Int) {
                Log.i(TAG, "advertising failed: $errorCode")
            }
        }
        advertiseCallback = cb
        advertiser.startAdvertising(settings, data, scanResponse, cb)
    }

    /** Call when this phone's earbud connection changes. Other phones notice and re-query. */
    fun bumpStateVersion() {
        stateVersion.incrementAndGet()
        if (server != null) startAdvertising()
    }

    private val serverCallback = object : BluetoothGattServerCallback() {
        override fun onServiceAdded(status: Int, service: BluetoothGattService) {
            if (status == BluetoothGatt.GATT_SUCCESS) startAdvertising()
        }

        // The client enabling notifications on our characteristic.
        override fun onDescriptorWriteRequest(
            device: BluetoothDevice, requestId: Int, descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray
        ) {
            if (responseNeeded) {
                server?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value)
            }
        }

        // An incoming request.
        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice, requestId: Int, characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray
        ) {
            if (responseNeeded) {
                server?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value)
            }
            scope.launch {
                try {
                    val reply = requestHandler?.invoke(value) ?: return@launch
                    val ch = serverChar ?: return@launch
                    server?.notifyCharacteristicChanged(device, ch, false, reply)
                } catch (e: Exception) {
                    Log.i(TAG, "request handler failed: $e")
                }
            }
        }
    }

    // ------------------------------------------------------------------ client: find

    /**
     * Scans for another SwiftConnect phone. With [matchId] set, only that phone counts.
     * Returns null if nothing is found within [timeoutMs].
     */
    suspend fun findPeer(
        timeoutMs: Long,
        matchId: UUID? = null,
        exclude: Set<UUID> = emptySet(),
        onlyIds: Set<UUID>? = null
    ): Peer? =
        withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine<Peer> { cont ->
                val scanner = manager?.adapter?.bluetoothLeScanner
                if (scanner == null || !hasPermissions()) {
                    cont.resumeWithException(IllegalStateException("BLE scanner unavailable"))
                    return@suspendCancellableCoroutine
                }
                val callback = object : ScanCallback() {
                    override fun onScanResult(callbackType: Int, result: ScanResult) {
                        // The ID is in the scan response, which can arrive as a separate result.
                        val bytes = result.scanRecord?.getManufacturerSpecificData(MANUFACTURER_ID)
                            ?: return
                        if (bytes.size < 16) return
                        val id = bytesToUuid(bytes.copyOfRange(0, 16))
                        if (id == localId || id in exclude) return
                        if (onlyIds != null && id !in onlyIds) return
                        if (matchId != null && id != matchId) return
                        if (cont.isActive) {
                            scanner.stopScan(this)
                            cont.resume(Peer(id, result.device))
                        }
                    }

                    override fun onScanFailed(errorCode: Int) {
                        if (cont.isActive) {
                            cont.resumeWithException(IllegalStateException("scan failed ($errorCode)"))
                        }
                    }
                }
                val filter = ScanFilter.Builder().setServiceUuid(ParcelUuid(SERVICE_UUID)).build()
                val settings = ScanSettings.Builder()
                    .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                    .build()
                scanner.startScan(listOf(filter), settings, callback)
                cont.invokeOnCancellation { scanner.stopScan(callback) }
            }
        }

    /** Streams every SwiftConnect advertisement while collected. Used for presence + change detection. */
    fun observePeers(): Flow<Sighting> = callbackFlow {
        val scanner = manager?.adapter?.bluetoothLeScanner
        if (scanner == null || !hasPermissions()) {
            close(IllegalStateException("BLE scanner unavailable"))
            return@callbackFlow
        }
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                // The id lives in the scan response, which can arrive as its own result.
                val bytes = result.scanRecord?.getManufacturerSpecificData(MANUFACTURER_ID) ?: return
                if (bytes.size < 16) return
                val id = bytesToUuid(bytes.copyOfRange(0, 16))
                if (id == localId) return
                val version = if (bytes.size >= 17) bytes[16].toInt() and 0xFF else 0
                trySend(Sighting(id, version, result.device))
            }

            override fun onScanFailed(errorCode: Int) {
                close(IllegalStateException("scan failed ($errorCode)"))
            }
        }
        val filter = ScanFilter.Builder().setServiceUuid(ParcelUuid(SERVICE_UUID)).build()
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_BALANCED)
            .build()
        scanner.startScan(listOf(filter), settings, callback)
        awaitClose { scanner.stopScan(callback) }
    }

    // ------------------------------------------------------------------ client: request

    private class Session : BluetoothGattCallback() {
        val connected = CompletableDeferred<Unit>()
        val mtu = CompletableDeferred<Int>()
        val servicesFound = CompletableDeferred<Boolean>()
        val notificationsOn = CompletableDeferred<Boolean>()
        val written = CompletableDeferred<Boolean>()
        val reply = CompletableDeferred<ByteArray>()

        private fun failAll(e: Exception) {
            connected.completeExceptionally(e)
            mtu.completeExceptionally(e)
            servicesFound.completeExceptionally(e)
            notificationsOn.completeExceptionally(e)
            written.completeExceptionally(e)
            reply.completeExceptionally(e)
        }

        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                connected.complete(Unit)
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                failAll(IllegalStateException("link dropped (status $status)"))
            }
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            this.mtu.complete(if (status == BluetoothGatt.GATT_SUCCESS) mtu else 23)
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            servicesFound.complete(status == BluetoothGatt.GATT_SUCCESS)
        }

        override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            notificationsOn.complete(status == BluetoothGatt.GATT_SUCCESS)
        }

        override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            written.complete(status == BluetoothGatt.GATT_SUCCESS)
        }

        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
            reply.complete(value)
        }
    }

    /**
     * Connects to [peer], sends [payload], and waits for the reply.
     * [timeoutMs] covers the whole thing (connect + send + reply).
     */
    suspend fun request(
        peer: Peer,
        payload: ByteArray,
        timeoutMs: Long,
        onSent: () -> Unit = {}
    ): BleResult<ByteArray> {
        if (!hasPermissions()) return BleResult.Failure("Bluetooth permissions not granted")
        val session = Session()
        val gatt = peer.device.connectGatt(appContext, false, session, BluetoothDevice.TRANSPORT_LE)
            ?: return BleResult.Failure("Could not start GATT connection")

        try {
            val outcome = withTimeoutOrNull(timeoutMs) {
                session.connected.await()

                var mtu = 23
                if (gatt.requestMtu(REQUESTED_MTU)) mtu = session.mtu.await()
                if (payload.size > mtu - 3) {
                    return@withTimeoutOrNull BleResult.Failure("Message too large for this link (${payload.size} bytes)")
                }

                if (!gatt.discoverServices() || !session.servicesFound.await()) {
                    return@withTimeoutOrNull BleResult.Failure("Service discovery failed")
                }
                val ch = gatt.getService(SERVICE_UUID)?.getCharacteristic(CHAR_UUID)
                    ?: return@withTimeoutOrNull BleResult.Failure("SwiftConnect service not found on peer")

                gatt.setCharacteristicNotification(ch, true)
                val cccd = ch.getDescriptor(CCCD_UUID)
                    ?: return@withTimeoutOrNull BleResult.Failure("Notification descriptor missing")
                if (gatt.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) != BluetoothStatusCodes.SUCCESS ||
                    !session.notificationsOn.await()
                ) {
                    return@withTimeoutOrNull BleResult.Failure("Could not enable notifications")
                }

                if (gatt.writeCharacteristic(ch, payload, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) != BluetoothStatusCodes.SUCCESS ||
                    !session.written.await()
                ) {
                    return@withTimeoutOrNull BleResult.Failure("Write failed")
                }

                onSent()

                BleResult.Success(session.reply.await())
            }
            return outcome ?: BleResult.Failure("Timed out")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return BleResult.Failure(e.message ?: e.toString())
        } finally {
            gatt.disconnect()
            gatt.close()
        }
    }

    companion object {
        private const val TAG = "SwiftConnect"
        private const val MANUFACTURER_ID = 0xFFFF // placeholder "test" company ID
        private const val REQUESTED_MTU = 185

        val SERVICE_UUID: UUID = UUID.fromString("6e5a1b10-8c4f-4f3e-9a21-5b7c0d3e9a42")
        val CHAR_UUID: UUID = UUID.fromString("6e5a1b11-8c4f-4f3e-9a21-5b7c0d3e9a42")
        private val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        @Volatile private var instance: BleTransport? = null

        // Singleton: the foreground service (Step 7) shares this instance.
        fun get(context: Context): BleTransport =
            instance ?: synchronized(this) {
                instance ?: BleTransport(context).also { instance = it }
            }

        fun uuidToBytes(id: UUID): ByteArray =
            ByteBuffer.allocate(16).putLong(id.mostSignificantBits).putLong(id.leastSignificantBits).array()

        fun bytesToUuid(b: ByteArray): UUID {
            val buf = ByteBuffer.wrap(b)
            return UUID(buf.long, buf.long)
        }
    }
}