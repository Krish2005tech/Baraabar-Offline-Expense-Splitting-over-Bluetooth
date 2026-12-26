package com.baraabar.sync.transport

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
 *    MTU-sized chunks and reassembling is the implementation's job (Phase 3).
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

    suspend fun send(message: ByteArray)
    suspend fun receive(): ByteArray
    fun close()
}

/**
 * An opaque handle to a discovered peer. For BLE it wraps the advert and
 * address; it carries no identity until the session handshake.
 */
data class PeerHandle(val id: String)

/**
 * Discovery plus connections. Sync code depends only on this interface, so it
 * can be tested with an in-memory fake without phones (see `InMemoryNetwork`).
 */
interface Transport {
    /** Peers currently in range, updated as they come and go. */
    val nearby: Flow<Set<PeerHandle>>

    /** Links opened by peers that connected to us. */
    val incoming: Flow<Link>

    /** Opens a link to [peer], or throws [LinkClosedException] if that fails. */
    suspend fun connect(peer: PeerHandle): Link
}
