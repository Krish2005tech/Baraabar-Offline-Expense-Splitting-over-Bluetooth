package com.baraabar.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.content.Context
import android.os.Build
import com.baraabar.sync.framing.FrameChannel
import com.baraabar.sync.framing.FramedLink
import com.baraabar.sync.transport.Link
import com.baraabar.sync.transport.LinkClosedException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedReceiveChannelException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The peripheral side: our GATT server, which peers connect to.
 *
 * A connection becomes a [Link] once the central subscribes to TX. Before
 * that it may not even be a Baraabar phone, so a connection that hasn't
 * subscribed within [SUBSCRIBE_TIMEOUT_MS] is dropped.
 */
@SuppressLint("MissingPermission") // The app checks BleEnvironment before starting sync.
internal class GattServer(
    private val context: Context,
    private val manager: BluetoothManager,
    private val scope: CoroutineScope,
    private val onLink: (Link) -> Unit,
    private val onConnectionCount: (Int) -> Unit,
) {
    @Volatile private var server: BluetoothGattServer? = null
    private val connections = ConcurrentHashMap<String, ServerConnection>()
    private val serviceAdded = CompletableDeferred<Int>()

    /** Notifications share one characteristic object, so they're sent one at a time across all connections. */
    private val notifyMutex = Mutex()

    private val tx = BluetoothGattCharacteristic(
        BleUuids.TX,
        BluetoothGattCharacteristic.PROPERTY_NOTIFY,
        0,
    ).apply {
        addDescriptor(
            BluetoothGattDescriptor(
                BleUuids.CCCD,
                BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE,
            ),
        )
    }

    private val rx = BluetoothGattCharacteristic(
        BleUuids.RX,
        BluetoothGattCharacteristic.PROPERTY_WRITE,
        BluetoothGattCharacteristic.PERMISSION_WRITE,
    )

    suspend fun open() {
        val s = manager.openGattServer(context, callback) ?: throw LinkClosedException("GATT server unavailable")
        server = s
        val service = BluetoothGattService(BleUuids.SERVICE, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        service.addCharacteristic(rx)
        service.addCharacteristic(tx)
        if (!s.addService(service)) throw LinkClosedException("adding the GATT service was refused")
        val status = withTimeout(5_000) { serviceAdded.await() }
        if (status != BluetoothGatt.GATT_SUCCESS) throw LinkClosedException("adding the GATT service failed: $status")
    }

    fun close() {
        connections.values.forEach { it.close() }
        connections.clear()
        runCatching { server?.close() }
        server = null
        onConnectionCount(0)
    }

    private val callback = object : BluetoothGattServerCallback() {
        override fun onServiceAdded(status: Int, service: BluetoothGattService) {
            serviceAdded.complete(status)
        }

        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    val conn = ServerConnection(device)
                    connections.put(device.address, conn)?.onDisconnected()
                    scope.launch {
                        delay(SUBSCRIBE_TIMEOUT_MS)
                        if (!conn.subscribed) conn.close()
                    }
                }
                BluetoothProfile.STATE_DISCONNECTED -> connections.remove(device.address)?.onDisconnected()
            }
            onConnectionCount(connections.size)
        }

        override fun onMtuChanged(device: BluetoothDevice, mtu: Int) {
            connections[device.address]?.mtu = mtu
        }

        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray?,
        ) {
            val conn = connections[device.address]
            // Frames always fit in one write, so long (prepared) writes are never valid here.
            val ok = conn != null && characteristic.uuid == BleUuids.RX && !preparedWrite && offset == 0 && value != null
            if (ok) conn!!.deliver(value!!.copyOf())
            if (responseNeeded) {
                runCatching {
                    server?.sendResponse(device, requestId, if (ok) BluetoothGatt.GATT_SUCCESS else BluetoothGatt.GATT_FAILURE, 0, null)
                }
            }
        }

        override fun onDescriptorWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray?,
        ) {
            val conn = connections[device.address]
            val isCccd = descriptor.uuid == BleUuids.CCCD && descriptor.characteristic?.uuid == BleUuids.TX
            if (responseNeeded) {
                runCatching {
                    server?.sendResponse(device, requestId, if (conn != null && isCccd) BluetoothGatt.GATT_SUCCESS else BluetoothGatt.GATT_FAILURE, 0, null)
                }
            }
            if (conn != null && isCccd && value.contentEquals(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)) conn.subscribe()
        }

        override fun onDescriptorReadRequest(device: BluetoothDevice, requestId: Int, offset: Int, descriptor: BluetoothGattDescriptor) {
            val enabled = connections[device.address]?.subscribed == true
            val value = if (enabled) BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE else BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE
            runCatching { server?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, value) }
        }

        override fun onNotificationSent(device: BluetoothDevice, status: Int) {
            connections[device.address]?.notificationSent(status)
        }
    }

    private inner class ServerConnection(private val device: BluetoothDevice) : FrameChannel {
        @Volatile var mtu = BleUuids.DEFAULT_MTU
        @Volatile var subscribed = false
        private val inbox = Channel<ByteArray>(Channel.UNLIMITED)
        private val closed = AtomicBoolean(false)
        private val emitted = AtomicBoolean(false)
        @Volatile private var pendingNotify: CompletableDeferred<Int>? = null

        override val maxFrameBytes: Int
            get() = (mtu - BleUuids.ATT_HEADER_BYTES).coerceAtLeast(FramedLink.MIN_FRAME_BYTES)

        fun deliver(frame: ByteArray) {
            inbox.trySend(frame)
        }

        fun subscribe() {
            subscribed = true
            if (emitted.compareAndSet(false, true)) {
                onLink(FramedLink(this, description = "peripheral, MTU $mtu", remoteHandleId = device.address))
            }
        }

        fun notificationSent(status: Int) {
            pendingNotify?.complete(status)
        }

        override suspend fun sendFrame(frame: ByteArray) {
            if (closed.get()) throw LinkClosedException("disconnected")
            notifyMutex.withLock {
                val s = server ?: throw LinkClosedException("server closed")
                val done = CompletableDeferred<Int>()
                pendingNotify = done
                var started = false
                for (attempt in 1..BUSY_RETRIES) {
                    started = try {
                        notify(s, frame)
                    } catch (e: SecurityException) {
                        throw LinkClosedException("Bluetooth permission missing", e)
                    }
                    if (started || closed.get()) break
                    delay(BUSY_RETRY_DELAY_MS)
                }
                if (!started) throw LinkClosedException("notification refused")
                val status = withTimeoutOrNull(OP_TIMEOUT_MS) { done.await() }
                    ?: throw LinkClosedException("notification timed out").also { close() }
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    close()
                    throw LinkClosedException("notification failed: status $status")
                }
            }
        }

        private fun notify(s: BluetoothGattServer, frame: ByteArray): Boolean =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                s.notifyCharacteristicChanged(device, tx, false, frame) == BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION")
                run {
                    tx.value = frame
                    s.notifyCharacteristicChanged(device, tx, false)
                }
            }

        override suspend fun receiveFrame(): ByteArray = try {
            inbox.receive()
        } catch (e: ClosedReceiveChannelException) {
            throw LinkClosedException("disconnected", e)
        }

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            inbox.close()
            pendingNotify?.completeExceptionally(LinkClosedException("closed"))
            runCatching { server?.cancelConnection(device) }
        }

        fun onDisconnected() {
            if (!closed.compareAndSet(false, true)) return
            inbox.close()
            pendingNotify?.completeExceptionally(LinkClosedException("disconnected"))
        }
    }

    private companion object {
        const val SUBSCRIBE_TIMEOUT_MS = 15_000L
        const val OP_TIMEOUT_MS = 5_000L
        const val BUSY_RETRIES = 5
        const val BUSY_RETRY_DELAY_MS = 20L
    }
}
