package com.baraabar.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.content.Context
import android.os.Build
import com.baraabar.sync.framing.FrameChannel
import com.baraabar.sync.framing.FramedLink
import com.baraabar.sync.transport.Link
import com.baraabar.sync.transport.LinkClosedException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedReceiveChannelException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The central side of one connection: our phone connected to a peer's GATT server.
 *
 * Setup: connect → request MTU 517 → high connection priority → discover
 * services → subscribe to TX. After that, frames go out as RX writes with
 * response and come in as TX notifications.
 *
 * **Exactly one GATT operation is in flight at a time** ([opMutex]); Android's
 * GATT client silently drops operations issued while another is pending. Any
 * failure, including the infamous status 133, closes this `BluetoothGatt`
 * completely; the next attempt creates a fresh one (design §6).
 */
@SuppressLint("MissingPermission") // Callers check BleEnvironment first; SecurityException becomes LinkClosedException.
internal class GattClientConnection(
    private val context: Context,
    private val device: BluetoothDevice,
) : FrameChannel {
    private enum class Op { MTU, DISCOVER, DESCRIPTOR_WRITE, CHARACTERISTIC_WRITE }

    private class Pending(val op: Op, val result: CompletableDeferred<Int>)

    private val opMutex = Mutex()
    private val inbox = Channel<ByteArray>(Channel.UNLIMITED)
    private val connected = CompletableDeferred<Unit>()
    private val closed = AtomicBoolean(false)

    @Volatile private var gatt: BluetoothGatt? = null
    @Volatile private var pending: Pending? = null
    @Volatile private var mtu = BleUuids.DEFAULT_MTU
    @Volatile private var rx: BluetoothGattCharacteristic? = null

    override val maxFrameBytes: Int
        get() = (mtu - BleUuids.ATT_HEADER_BYTES).coerceAtLeast(FramedLink.MIN_FRAME_BYTES)

    suspend fun open(): Link {
        try {
            val g = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
                ?: throw LinkClosedException("connectGatt returned null")
            gatt = g
            withTimeout(CONNECT_TIMEOUT_MS) { connected.await() }

            // A refused MTU request isn't fatal: the link works at 23, just slower.
            op(Op.MTU) { g.requestMtu(BleUuids.REQUESTED_MTU) }
            g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)

            if (op(Op.DISCOVER) { g.discoverServices() } != BluetoothGatt.GATT_SUCCESS) {
                throw LinkClosedException("service discovery failed")
            }
            val service = g.getService(BleUuids.SERVICE) ?: throw LinkClosedException("peer has no Baraabar service")
            val rxChar = service.getCharacteristic(BleUuids.RX)
            val txChar = service.getCharacteristic(BleUuids.TX)
            val cccd = txChar?.getDescriptor(BleUuids.CCCD)
            if (rxChar == null || txChar == null || cccd == null) throw LinkClosedException("peer's service is incomplete")
            rx = rxChar

            if (!g.setCharacteristicNotification(txChar, true)) throw LinkClosedException("can't subscribe to notifications")
            val subscribed = op(Op.DESCRIPTOR_WRITE) { writeDescriptor(g, cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) }
            if (subscribed != BluetoothGatt.GATT_SUCCESS) throw LinkClosedException("subscribing failed: status $subscribed")

            return FramedLink(this, description = "central, MTU $mtu", remoteHandleId = device.address)
        } catch (e: TimeoutCancellationException) {
            close()
            throw LinkClosedException("GATT connection timed out", e)
        } catch (e: CancellationException) {
            close()
            throw e
        } catch (e: SecurityException) {
            close()
            throw LinkClosedException("Bluetooth permission missing", e)
        } catch (e: LinkClosedException) {
            close()
            throw e
        }
    }

    override suspend fun sendFrame(frame: ByteArray) {
        val g = gatt ?: throw LinkClosedException("not connected")
        val c = rx ?: throw LinkClosedException("not connected")
        val status = op(Op.CHARACTERISTIC_WRITE) { writeCharacteristic(g, c, frame) }
        if (status != BluetoothGatt.GATT_SUCCESS) {
            close()
            throw LinkClosedException("write failed: status $status")
        }
    }

    override suspend fun receiveFrame(): ByteArray = try {
        inbox.receive()
    } catch (e: ClosedReceiveChannelException) {
        throw LinkClosedException("disconnected", e)
    }

    override fun close() = fail(LinkClosedException("closed"), disconnect = true)

    /** Starts one GATT operation and waits for its callback. Retries briefly if the stack says it's busy. */
    private suspend fun op(op: Op, start: () -> Boolean): Int = opMutex.withLock {
        if (closed.get()) throw LinkClosedException("closed")
        val result = CompletableDeferred<Int>()
        pending = Pending(op, result)
        var started = false
        for (attempt in 1..BUSY_RETRIES) {
            started = try {
                start()
            } catch (e: SecurityException) {
                throw LinkClosedException("Bluetooth permission missing", e)
            }
            if (started) break
            delay(BUSY_RETRY_DELAY_MS)
        }
        if (!started) {
            pending = null
            throw LinkClosedException("Bluetooth stack refused $op")
        }
        withTimeoutOrNull(OP_TIMEOUT_MS) { result.await() } ?: run {
            close()
            throw LinkClosedException("$op timed out")
        }
    }

    private fun complete(op: Op, status: Int) {
        val p = pending
        if (p != null && p.op == op) {
            pending = null
            p.result.complete(status)
        }
    }

    private fun fail(error: LinkClosedException, disconnect: Boolean) {
        if (!closed.compareAndSet(false, true)) return
        inbox.close()
        pending?.result?.completeExceptionally(error)
        connected.completeExceptionally(error)
        gatt?.let { g ->
            runCatching { if (disconnect) g.disconnect() }
            runCatching { g.close() }
        }
    }

    private fun writeCharacteristic(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            g.writeCharacteristic(c, value, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION")
            run {
                c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                c.value = value
                g.writeCharacteristic(c)
            }
        }

    private fun writeDescriptor(g: BluetoothGatt, d: BluetoothGattDescriptor, value: ByteArray): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            g.writeDescriptor(d, value) == BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION")
            run {
                d.value = value
                g.writeDescriptor(d)
            }
        }

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                connected.complete(Unit)
            } else {
                // Disconnected, or a connection error such as 133: tear everything down.
                fail(LinkClosedException("disconnected (status $status)"), disconnect = false)
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) this@GattClientConnection.mtu = mtu
            complete(Op.MTU, status)
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) = complete(Op.DISCOVER, status)

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) =
            complete(Op.DESCRIPTOR_WRITE, status)

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) =
            complete(Op.CHARACTERISTIC_WRITE, status)

        // Android 13+. Overriding it means the deprecated variant below is not called there.
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
            if (c.uuid == BleUuids.TX) inbox.trySend(value.copyOf())
        }

        @Deprecated("Android 12 and older")
        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) return
            val value = c.value ?: return
            if (c.uuid == BleUuids.TX) inbox.trySend(value.copyOf())
        }
    }

    private companion object {
        const val CONNECT_TIMEOUT_MS = 10_000L
        const val OP_TIMEOUT_MS = 5_000L
        const val BUSY_RETRIES = 5
        const val BUSY_RETRY_DELAY_MS = 20L
    }
}
