package com.baraabar.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.ParcelUuid
import android.os.SystemClock
import com.baraabar.sync.advert.Advert
import com.baraabar.sync.transport.Link
import com.baraabar.sync.transport.LinkClosedException
import com.baraabar.sync.transport.PeerHandle
import com.baraabar.sync.transport.Transport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap

/** What the radio is doing, for the debug screen. */
data class BleTransportStatus(
    val scanning: Boolean = false,
    val scanError: String? = null,
    val advertising: Boolean = false,
    val advertiseError: String? = null,
    val serverOpen: Boolean = false,
    val serverError: String? = null,
    val serverConnections: Int = 0,
    /** Scan results seen since scanning started, including non-Baraabar noise filtered by the OS. */
    val scanResults: Long = 0,
)

/**
 * [Transport] over Bluetooth Low Energy, with every phone in both roles
 * (design §6):
 *  - **Advertiser:** one legacy packet, flags plus service data
 *    `SERVICE_UUID → 9-byte Advert` (30 of 31 bytes). No name, no other fields.
 *  - **Scanner:** filters on the service-data UUID; a peer counts as nearby
 *    while it has been heard in the last [PEER_EXPIRY_MS].
 *  - **GATT server:** RX (write) and TX (notify); see [GattServer].
 *  - **GATT client:** see [GattClientConnection].
 *
 * Scanning runs while [nearby] is collected and the server is open while
 * [incoming] is collected, so the sync engine's lifetime decides the radio's.
 */
@SuppressLint("MissingPermission") // The app checks BleEnvironment.check() before starting; SecurityExceptions are reported.
class BleTransport(private val context: Context) : Transport {
    private val manager: BluetoothManager? = context.getSystemService(BluetoothManager::class.java)
    private val serviceUuid = ParcelUuid(BleUuids.SERVICE)

    private val _status = MutableStateFlow(BleTransportStatus())
    val status: StateFlow<BleTransportStatus> = _status.asStateFlow()

    override val nearby: Flow<Set<PeerHandle>> = callbackFlow {
        val scanner = manager?.adapter?.bluetoothLeScanner
        if (scanner == null) {
            _status.update { it.copy(scanning = false, scanError = "Bluetooth is off or unavailable") }
            send(emptySet())
            awaitClose { }
            return@callbackFlow
        }
        val heard = ConcurrentHashMap<String, Pair<PeerHandle, Long>>()
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) = handle(result)
            override fun onBatchScanResults(results: MutableList<ScanResult>) = results.forEach(::handle)
            override fun onScanFailed(errorCode: Int) {
                _status.update { it.copy(scanning = false, scanError = "scan failed: ${scanErrorName(errorCode)}") }
            }

            private fun handle(result: ScanResult) {
                _status.update { it.copy(scanResults = it.scanResults + 1) }
                val advert = Advert.fromBytes(result.scanRecord?.getServiceData(serviceUuid)) ?: return
                heard[result.device.address] = PeerHandle(result.device.address, advert) to SystemClock.elapsedRealtime()
            }
        }
        val filters = listOf(ScanFilter.Builder().setServiceData(serviceUuid, ByteArray(0)).build())
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        try {
            scanner.startScan(filters, settings, callback)
            _status.update { it.copy(scanning = true, scanError = null) }
        } catch (e: SecurityException) {
            _status.update { it.copy(scanning = false, scanError = "permission missing: ${e.message}") }
        }
        val ticker = launch {
            while (isActive) {
                val now = SystemClock.elapsedRealtime()
                heard.entries.removeIf { now - it.value.second > PEER_EXPIRY_MS }
                send(heard.values.map { it.first }.toSet())
                delay(1_000)
            }
        }
        awaitClose {
            ticker.cancel()
            runCatching { scanner.stopScan(callback) }
            _status.update { it.copy(scanning = false) }
        }
    }.distinctUntilChanged()

    override val incoming: Flow<Link> = callbackFlow {
        val m = manager
        if (m == null) {
            _status.update { it.copy(serverOpen = false, serverError = "Bluetooth unavailable") }
            awaitClose { }
            return@callbackFlow
        }
        val server = GattServer(
            context, m, this,
            onLink = { trySend(it) },
            onConnectionCount = { n -> _status.update { it.copy(serverConnections = n) } },
        )
        try {
            server.open()
            _status.update { it.copy(serverOpen = true, serverError = null) }
        } catch (e: LinkClosedException) {
            server.close()
            _status.update { it.copy(serverOpen = false, serverError = e.message) }
        } catch (e: SecurityException) {
            server.close()
            _status.update { it.copy(serverOpen = false, serverError = "permission missing: ${e.message}") }
        }
        awaitClose {
            server.close()
            _status.update { it.copy(serverOpen = false, serverConnections = 0) }
        }
    }

    override suspend fun connect(peer: PeerHandle): Link {
        val adapter = manager?.adapter ?: throw LinkClosedException("Bluetooth unavailable")
        val device = try {
            adapter.getRemoteDevice(peer.id)
        } catch (e: IllegalArgumentException) {
            throw LinkClosedException("bad address ${peer.id}", e)
        }
        return GattClientConnection(context, device).open()
    }

    private val advertiseMutex = Mutex()
    private var advertiseCallback: AdvertiseCallback? = null

    override suspend fun advertise(advert: Advert?) = advertiseMutex.withLock {
        val adapter = manager?.adapter
        val advertiser = adapter?.bluetoothLeAdvertiser
        advertiseCallback?.let { cb -> runCatching { advertiser?.stopAdvertising(cb) } }
        advertiseCallback = null
        if (advert == null) {
            _status.update { it.copy(advertising = false, advertiseError = null) }
            return@withLock
        }
        if (advertiser == null || !adapter.isMultipleAdvertisementSupported) {
            _status.update { it.copy(advertising = false, advertiseError = "this phone can't advertise; it can find others but can't be found") }
            throw IllegalStateException("advertising not supported")
        }
        val started = CompletableDeferred<Int?>()
        val callback = object : AdvertiseCallback() {
            override fun onStartSuccess(settingsInEffect: AdvertiseSettings) {
                started.complete(null)
            }

            override fun onStartFailure(errorCode: Int) {
                started.complete(errorCode)
            }
        }
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM)
            .setConnectable(true)
            .setTimeout(0)
            .build()
        val data = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .setIncludeTxPowerLevel(false)
            .addServiceData(serviceUuid, advert.toBytes())
            .build()
        try {
            advertiser.startAdvertising(settings, data, callback)
        } catch (e: SecurityException) {
            _status.update { it.copy(advertising = false, advertiseError = "permission missing") }
            throw IllegalStateException("advertising permission missing", e)
        }
        // Null here means no callback within the timeout: assume it's running and let the callback correct it.
        val error = withTimeoutOrNull(2_000) { started.await() }
        if (error != null) {
            _status.update { it.copy(advertising = false, advertiseError = "advertising failed: ${advertiseErrorName(error)}") }
            throw IllegalStateException("advertising failed: ${advertiseErrorName(error)}")
        }
        advertiseCallback = callback
        _status.update { it.copy(advertising = true, advertiseError = null) }
    }

    companion object {
        /** A peer not heard for this long is treated as gone. */
        const val PEER_EXPIRY_MS = 10_000L

        fun scanErrorName(code: Int) = when (code) {
            ScanCallback.SCAN_FAILED_ALREADY_STARTED -> "already started"
            ScanCallback.SCAN_FAILED_APPLICATION_REGISTRATION_FAILED -> "app registration failed (try toggling Bluetooth)"
            ScanCallback.SCAN_FAILED_FEATURE_UNSUPPORTED -> "unsupported"
            ScanCallback.SCAN_FAILED_INTERNAL_ERROR -> "internal error"
            else -> "code $code"
        }

        fun advertiseErrorName(code: Int) = when (code) {
            AdvertiseCallback.ADVERTISE_FAILED_DATA_TOO_LARGE -> "data too large"
            AdvertiseCallback.ADVERTISE_FAILED_TOO_MANY_ADVERTISERS -> "too many advertisers"
            AdvertiseCallback.ADVERTISE_FAILED_ALREADY_STARTED -> "already started"
            AdvertiseCallback.ADVERTISE_FAILED_INTERNAL_ERROR -> "internal error"
            AdvertiseCallback.ADVERTISE_FAILED_FEATURE_UNSUPPORTED -> "unsupported"
            else -> "code $code"
        }
    }
}
