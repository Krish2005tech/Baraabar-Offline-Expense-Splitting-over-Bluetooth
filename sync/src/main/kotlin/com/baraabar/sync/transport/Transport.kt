package com.baraabar.sync.transport

import com.baraabar.sync.advert.Advert
import kotlinx.coroutines.flow.Flow
import java.io.IOException

/** Thrown by [Link.send] and [Link.receive] once the connection is gone. */
class LinkClosedException(message: String = "link closed", cause: Throwable? = null) : IOException(message, cause)

/**
 * A reliable, ordered, two-way channel carrying whole messages between two
 * phones: one BLE connection in the app, or a pair of queues in tests.
 *
 * Contract:
 *  - Messages arrive complete, in order, at most once. Splitting into
 *    MTU-sized frames and reassembling them is the implementation's job
 *    (BLE uses `FramedLink`).
 *  - [send] may suspend for flow control, but **must not wait for the peer
 *    to process** the message. The link keeps reading incoming data on its
 *    own, so both phones can send at the same time without deadlocking. The
 *    sync protocol allows at most one unacknowledged batch per direction, so
 *    buffering stays small.
 *  - After [close], or if the connection drops, [send] and [receive] throw
 *    [LinkClosedException].
 */
interface Link {
    /** Largest message this link accepts, in bytes. */
    val maxMessageBytes: Int

    /** Human-readable connection details for the debug log, such as role and MTU. */
    val description: String get() = ""

    /**
     * For an incoming link: the [PeerHandle.id] the peer is seen under, if the
     * transport can tell. It lets the engine avoid connecting back to a phone
     * that has just synced with us.
     */
    val remoteHandleId: String? get() = null

    suspend fun send(message: ByteArray)
    suspend fun receive(): ByteArray
    fun close()
}

/**
 * A discovered peer. [id] is opaque and only stable while the peer stays in
 * range (a BLE address rotates). [advert] is what the peer is broadcasting
 * right now. It carries no identity; that comes only from the session.
 */
data class PeerHandle(val id: String, val advert: Advert)

/**
 * Discovery plus connections. Sync code depends only on this interface, so it
 * can be tested with an in-memory fake without phones (see `InMemoryNetwork`).
 */
interface Transport {
    /** Advertising peers currently in range, updated as they come, go or change their advert. */
    val nearby: Flow<Set<PeerHandle>>

    /** Links opened by peers that connected to us. */
    val incoming: Flow<Link>

    /** Opens a link to [peer], or throws [LinkClosedException] if that fails. */
    suspend fun connect(peer: PeerHandle): Link

    /** Starts broadcasting [advert], replacing the previous one; null stops advertising. */
    suspend fun advertise(advert: Advert?)
}
