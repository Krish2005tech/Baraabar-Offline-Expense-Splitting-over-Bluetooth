package com.baraabar.sync.testing

import com.baraabar.sync.advert.Advert
import com.baraabar.sync.transport.Link
import com.baraabar.sync.transport.LinkClosedException
import com.baraabar.sync.transport.PeerHandle
import com.baraabar.sync.transport.Transport
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedReceiveChannelException
import kotlinx.coroutines.channels.ClosedSendChannelException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.receiveAsFlow
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Faults injected into one link, to simulate radio problems. */
data class LinkFaults(
    /** Break the link after this many messages in total (both directions). Null means never. */
    val dropAfterMessages: Int? = null,
    /** Delay before each message is delivered (virtual time under runTest). */
    val latencyMs: Long = 0,
    val maxMessageBytes: Int = 64 * 1024,
) {
    companion object {
        val NONE = LinkFaults()
    }
}

/**
 * Two connected [Link] ends. Messages are delivered in order, and both
 * directions are buffered, as the [Link] contract requires.
 *
 * A fault-triggered drop discards anything in flight, as a radio disconnect
 * would. A graceful [Link.close] lets the peer drain what was already sent.
 */
class InMemoryLinkPair(
    faults: LinkFaults = LinkFaults.NONE,
    /** What each end reports as [Link.remoteHandleId]. */
    aRemote: String? = null,
    bRemote: String? = null,
) {
    private val sent = AtomicInteger(0)
    private val broken = AtomicBoolean(false)
    private val aInbox = Channel<ByteArray>(Channel.UNLIMITED)
    private val bInbox = Channel<ByteArray>(Channel.UNLIMITED)

    val a: Link = End(inbox = aInbox, outbox = bInbox, faults = faults, remoteHandleId = aRemote)
    val b: Link = End(inbox = bInbox, outbox = aInbox, faults = faults, remoteHandleId = bRemote)

    /** True once a fault broke the link. */
    val wasDropped: Boolean get() = broken.get()

    private fun breakLink() {
        broken.set(true)
        aInbox.cancel()
        bInbox.cancel()
    }

    private inner class End(
        private val inbox: Channel<ByteArray>,
        private val outbox: Channel<ByteArray>,
        private val faults: LinkFaults,
        override val remoteHandleId: String?,
    ) : Link {
        override val maxMessageBytes: Int = faults.maxMessageBytes
        override val description: String = "in-memory"

        override suspend fun send(message: ByteArray) {
            if (broken.get()) throw LinkClosedException("link dropped")
            require(message.size <= maxMessageBytes) { "message of ${message.size} bytes exceeds $maxMessageBytes" }
            val n = sent.incrementAndGet()
            val limit = faults.dropAfterMessages
            if (limit != null && n > limit) {
                breakLink()
                throw LinkClosedException("link dropped after $limit messages")
            }
            if (faults.latencyMs > 0) delay(faults.latencyMs)
            try {
                outbox.send(message.copyOf())
            } catch (e: ClosedSendChannelException) {
                throw LinkClosedException("peer closed", e)
            } catch (e: kotlinx.coroutines.CancellationException) {
                if (broken.get()) throw LinkClosedException("link dropped", e) else throw e
            }
        }

        override suspend fun receive(): ByteArray = try {
            inbox.receive()
        } catch (e: ClosedReceiveChannelException) {
            throw LinkClosedException("link closed", e)
        } catch (e: kotlinx.coroutines.CancellationException) {
            // A cancelled inbox means the link broke; a cancelled caller must still propagate.
            if (broken.get()) throw LinkClosedException("link dropped", e) else throw e
        }

        override fun close() {
            outbox.close()
            inbox.close()
        }
    }
}

/**
 * A fake radio neighbourhood. Phones are "in range" when the test says so,
 * and [faults] decides what goes wrong on each new link. As with BLE, a phone
 * is visible to others only while it advertises, and only with its current advert.
 */
class InMemoryNetwork {
    private val inRange = MutableStateFlow<Set<Set<String>>>(emptySet())
    private val adverts = MutableStateFlow<Map<String, Advert>>(emptyMap())

    /** How many links have been opened, per (from, to). */
    private val connectCounts = HashMap<Pair<String, String>, Int>()

    @Synchronized
    fun connections(from: String, to: String): Int = connectCounts[from to to] ?: 0
    private val transports = HashMap<String, InMemoryTransport>()

    /** Decides the faults for a link from `from` to `to`. */
    @Volatile
    var faults: (from: String, to: String) -> LinkFaults = { _, _ -> LinkFaults.NONE }

    @Synchronized
    fun transport(name: String): InMemoryTransport = transports.getOrPut(name) { InMemoryTransport(name, this) }

    fun setInRange(a: String, b: String, value: Boolean) {
        val pair = setOf(a, b)
        inRange.value = if (value) inRange.value + setOf(pair) else inRange.value - setOf(pair)
    }

    internal fun setAdvert(name: String, advert: Advert?) =
        adverts.update { if (advert == null) it - name else it + (name to advert) }

    internal fun nearbyOf(name: String): Flow<Set<PeerHandle>> = combine(inRange, adverts) { pairs, ads ->
        pairs.filter { name in it }
            .mapNotNull { pair -> pair.first { it != name }.let { other -> ads[other]?.let { PeerHandle(other, it) } } }
            .toSet()
    }.distinctUntilChanged()

    internal suspend fun connect(from: String, to: String): Link {
        if (setOf(from, to) !in inRange.value) throw LinkClosedException("$to is out of range")
        val target = synchronized(this) { transports[to] } ?: throw LinkClosedException("$to has no transport")
        synchronized(this) { connectCounts.merge(from to to, 1, Int::plus) }
        val pair = InMemoryLinkPair(faults(from, to), aRemote = to, bRemote = from)
        target.accept(pair.b)
        return pair.a
    }
}

class InMemoryTransport internal constructor(
    val name: String,
    private val network: InMemoryNetwork,
) : Transport {
    private val incomingLinks = Channel<Link>(Channel.UNLIMITED)

    override val nearby: Flow<Set<PeerHandle>> = network.nearbyOf(name)
    override val incoming: Flow<Link> = incomingLinks.receiveAsFlow()

    override suspend fun connect(peer: PeerHandle): Link = network.connect(name, peer.id)

    override suspend fun advertise(advert: Advert?) = network.setAdvert(name, advert)

    internal suspend fun accept(link: Link) = incomingLinks.send(link)
}
