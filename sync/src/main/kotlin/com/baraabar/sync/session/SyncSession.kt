package com.baraabar.sync.session

import com.baraabar.domain.id.DeviceId
import com.baraabar.domain.id.GroupId
import com.baraabar.domain.time.Hlc
import com.baraabar.domain.time.HlcClock
import com.baraabar.sync.protocol.AbortReason
import com.baraabar.sync.protocol.MessageCodec
import com.baraabar.sync.protocol.ProtocolException
import com.baraabar.sync.protocol.SyncMessage
import com.baraabar.sync.store.EventIngestor
import com.baraabar.sync.store.EventStore
import com.baraabar.sync.store.RejectedEvent
import com.baraabar.sync.store.StoredEvent
import com.baraabar.sync.store.seqs
import com.baraabar.sync.transport.Link
import com.baraabar.sync.transport.LinkClosedException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import java.util.PriorityQueue

/**
 * One sync conversation over a [Link]. Both phones run the same code; there
 * are no "client" or "server" roles at this level.
 *
 * ```
 * both:   Hello{version, device, groups}  →  shared groups (see [sharedGroups]), in sorted order
 * per shared group, both directions at once:
 *         Summary{author → highest seq}
 *         Events{batch} ─────────────→  ingest (validate and store atomically)
 *                       ←───────────── Ack{batch, heads after storing}
 *         … one unacknowledged batch per direction, continuing from the Ack's heads …
 *         Done
 * both:   Bye
 * ```
 *
 * Properties:
 *  - **Only missing events are sent:** the summary says exactly what the peer
 *    holds (gapless-prefix invariant).
 *  - **Relay:** summaries cover every author, not just the two phones, so
 *    events written by C reach A through B.
 *  - **Resume:** each acknowledged batch is already stored, so after a drop the
 *    next session's summary starts where this one stopped. The most a drop
 *    can cost is one batch.
 *  - **Termination:** each side sends Done only when it has nothing left for
 *    the peer, and authors the peer keeps refusing are marked stuck, not
 *    retried forever.
 */
class SyncSession(
    private val local: DeviceId,
    private val store: EventStore,
    private val clock: HlcClock,
    private val wallClock: () -> Long,
    private val status: SyncStatusStore,
    private val config: SyncConfig = SyncConfig(),
) {
    private class PeerAbortedException(val reason: AbortReason) : Exception("peer aborted: $reason")

    private class Counters {
        var messagesSent = 0
        var messagesReceived = 0
        var bytesSent = 0L
        var bytesReceived = 0L
        var maxAheadMs = 0L
    }

    private class GroupProgress(val groupId: GroupId) {
        var sent = 0
        var received = 0
        var duplicates = 0
        val rejected = mutableListOf<RejectedEvent>()
        val stuck = mutableSetOf<DeviceId>()
        val divergent = mutableSetOf<DeviceId>()
        var completed = false

        fun toStats() = GroupSyncStats(groupId, sent, received, duplicates, rejected.toList(), stuck.toSet(), divergent.toSet(), completed)
    }

    suspend fun run(link: Link): SyncResult {
        val started = wallClock()
        val counters = Counters()
        val progress = mutableListOf<GroupProgress>()
        var peer: DeviceId? = null

        val outcome: SyncOutcome = try {
            val myGroups = store.transaction { groupIds() }.sorted()
            send(link, counters, SyncMessage.Hello(SyncMessage.PROTOCOL_VERSION, local, myGroups, config.offerAllGroups))
            val hello = receive(link, counters) as? SyncMessage.Hello
                ?: throw ProtocolException("Expected Hello")
            peer = hello.device
            when {
                hello.protocolVersion != SyncMessage.PROTOCOL_VERSION -> {
                    trySend(link, counters, SyncMessage.Abort(AbortReason.UNSUPPORTED_VERSION))
                    SyncOutcome.Failed(FailureReason.UNSUPPORTED_VERSION, "peer speaks version ${hello.protocolVersion}")
                }
                hello.device == local -> {
                    trySend(link, counters, SyncMessage.Abort(AbortReason.SELF_CONNECTION))
                    SyncOutcome.Failed(FailureReason.SELF_CONNECTION, "connected to ourselves")
                }
                else -> {
                    val shared = sharedGroups(myGroups, config.offerAllGroups, hello.groups, hello.offersAllGroups)
                    for (groupId in shared) {
                        val p = GroupProgress(groupId).also { progress += it }
                        syncGroup(link, counters, hello.device, p)
                    }
                    send(link, counters, SyncMessage.Bye)
                    awaitBye(link, counters)
                    SyncOutcome.Completed
                }
            }
        } catch (e: TimeoutCancellationException) {
            SyncOutcome.Failed(FailureReason.TIMEOUT, "no message from peer for ${config.receiveTimeoutMs} ms")
        } catch (e: LinkClosedException) {
            SyncOutcome.Failed(FailureReason.DISCONNECTED, e.message ?: "link closed")
        } catch (e: PeerAbortedException) {
            SyncOutcome.Failed(FailureReason.PEER_ABORTED, e.reason.name)
        } catch (e: ProtocolException) {
            trySend(link, counters, SyncMessage.Abort(AbortReason.PROTOCOL_ERROR))
            SyncOutcome.Failed(FailureReason.PROTOCOL_ERROR, e.message ?: "protocol error")
        } finally {
            link.close()
        }

        return SyncResult(
            peer = peer,
            outcome = outcome,
            groups = progress.map { it.toStats() },
            maxPeerClockAheadMs = counters.maxAheadMs,
            messagesSent = counters.messagesSent,
            messagesReceived = counters.messagesReceived,
            bytesSent = counters.bytesSent,
            bytesReceived = counters.bytesReceived,
            durationMs = wallClock() - started,
        )
    }

    /**
     * The groups both sides sync, in order. Normally the intersection; a side
     * offering all its groups (A28) adds all of them. The rule is symmetric, so
     * both phones compute the same list without further messages.
     */
    internal fun sharedGroups(mine: List<GroupId>, iOffer: Boolean, theirs: List<GroupId>, theyOffer: Boolean): List<GroupId> {
        val result = mine.toSet().intersect(theirs.toSet()).toMutableSet()
        if (iOffer) result += mine
        if (theyOffer) result += theirs
        return result.sorted()
    }

    private suspend fun syncGroup(link: Link, counters: Counters, peer: DeviceId, p: GroupProgress) {
        val groupId = p.groupId
        send(link, counters, SyncMessage.Summary(groupId, store.transaction { heads(groupId) }))

        var peerHeads: MutableMap<DeviceId, Long>? = null
        var outstanding: OutgoingBatch? = null
        var nextBatchNo = 1
        var sentDone = false
        var peerDone = false

        suspend fun sendNextOrDone() {
            val known = peerHeads ?: return
            val batch = nextBatch(groupId, known, p.stuck, nextBatchNo, link.maxMessageBytes)
            if (batch == null) {
                send(link, counters, SyncMessage.Done(groupId))
                sentDone = true
            } else {
                send(link, counters, SyncMessage.Events(groupId, batch.batchNo, batch.events.map { it.bytes }))
                p.sent += batch.events.size
                outstanding = batch
                nextBatchNo++
            }
        }

        while (!(sentDone && peerDone)) {
            when (val msg = receive(link, counters)) {
                is SyncMessage.Summary -> {
                    requireGroup(msg.groupId, groupId)
                    if (peerHeads != null) throw ProtocolException("Second Summary")
                    // Same author and seq but a different event means one of the two
                    // histories is forked. Neither side can extend the other's chain
                    // for that author, so both stop sending it and report it.
                    val forked = store.transaction {
                        msg.heads.filter { (author, head) ->
                            eventIdAt(groupId, author, head.seq).let { it != null && it != head.eventId }
                        }.keys
                    }
                    p.divergent += forked
                    p.stuck += forked
                    peerHeads = msg.heads.seqs().toMutableMap()
                    sendNextOrDone()
                }
                is SyncMessage.Events -> {
                    requireGroup(msg.groupId, groupId)
                    if (peerDone) throw ProtocolException("Events after Done")
                    val report = EventIngestor.ingest(store, groupId, msg.events)
                    p.received += report.accepted.size
                    p.duplicates += report.duplicates
                    p.rejected += report.rejected
                    for (event in report.accepted) observe(event.hlc, counters)
                    send(link, counters, SyncMessage.Ack(groupId, msg.batchNo, store.transaction { heads(groupId) }.seqs()))
                }
                is SyncMessage.Ack -> {
                    requireGroup(msg.groupId, groupId)
                    val batch = outstanding ?: throw ProtocolException("Ack without outstanding batch")
                    if (msg.batchNo != batch.batchNo) throw ProtocolException("Ack for batch ${msg.batchNo}, expected ${batch.batchNo}")
                    val known = peerHeads!!
                    for ((author, lastSent) in batch.lastSeqByAuthor) {
                        // If the peer didn't take what we sent, it rejected it.
                        // Stop sending that author instead of looping forever.
                        if ((msg.heads[author] ?: 0L) < lastSent) p.stuck += author
                    }
                    msg.heads.forEach { (author, seq) -> known[author] = maxOf(known[author] ?: 0L, seq) }
                    outstanding = null
                    sendNextOrDone()
                }
                is SyncMessage.Done -> {
                    requireGroup(msg.groupId, groupId)
                    peerDone = true
                }
                else -> throw ProtocolException("Unexpected ${msg::class.simpleName} while syncing a group")
            }
        }

        p.completed = true
        status.recordPeerSync(groupId, peer, wallClock(), peerHeads!!.toMap())
    }

    private class OutgoingBatch(val batchNo: Int, val events: List<StoredEvent>) {
        val lastSeqByAuthor: Map<DeviceId, Long> = events.groupBy { it.author }.mapValues { (_, e) -> e.maxOf { it.seq } }
    }

    /**
     * The next batch of events the peer lacks, or null if there are none.
     *
     * A k-way merge across authors, each list in seq order, that always takes
     * the head with the lowest (HLC, author, seq). Per-author order is kept,
     * which the receiver's gapless-prefix check needs. Across authors, causes
     * tend to arrive before their effects; Phase 4 relies on this so that
     * membership events come before events by new members.
     */
    private suspend fun nextBatch(
        groupId: GroupId,
        peerHeads: Map<DeviceId, Long>,
        stuck: Set<DeviceId>,
        batchNo: Int,
        linkLimit: Int,
    ): OutgoingBatch? {
        val byteBudget = minOf(config.maxBatchBytes, linkLimit - MESSAGE_OVERHEAD_BYTES)
        val queues: List<ArrayDeque<StoredEvent>> = store.transaction {
            heads(groupId).mapNotNull { (author, head) ->
                val known = peerHeads[author] ?: 0L
                if (author in stuck || head.seq <= known) null
                else ArrayDeque(eventsAfter(groupId, author, known, config.maxBatchEvents))
            }
        }.filter { it.isNotEmpty() }
        if (queues.isEmpty()) return null

        val order = compareBy<ArrayDeque<StoredEvent>>({ it.first().hlc }, { it.first().author }, { it.first().seq })
        val heap = PriorityQueue(order).apply { addAll(queues) }
        val picked = mutableListOf<StoredEvent>()
        var bytes = 0
        while (heap.isNotEmpty() && picked.size < config.maxBatchEvents) {
            val queue = heap.poll()
            val next = queue.first()
            val size = next.bytes.size + PER_EVENT_OVERHEAD_BYTES
            if (picked.isNotEmpty() && bytes + size > byteBudget) break
            picked += queue.removeFirst()
            bytes += size
            if (queue.isNotEmpty()) heap.add(queue)
        }
        return OutgoingBatch(batchNo, picked)
    }

    private fun observe(hlc: Hlc, counters: Counters) {
        clock.observe(hlc)
        counters.maxAheadMs = maxOf(counters.maxAheadMs, hlc.wallMs - wallClock())
    }

    private suspend fun awaitBye(link: Link, counters: Counters) {
        try {
            withTimeout(config.byeTimeoutMs) {
                while (receive(link, counters) != SyncMessage.Bye) {
                    // Nothing else is valid here; ignore stray messages until Bye.
                }
            }
        } catch (e: TimeoutCancellationException) {
            // All data is stored already; a missing Bye only means the peer closed early.
        } catch (e: LinkClosedException) {
            // The same: the peer closed after its own Bye.
        }
    }

    private fun requireGroup(actual: GroupId, expected: GroupId) {
        if (actual != expected) throw ProtocolException("Message for group $actual while syncing $expected")
    }

    private suspend fun send(link: Link, counters: Counters, message: SyncMessage) {
        val bytes = MessageCodec.encode(message)
        link.send(bytes)
        counters.messagesSent++
        counters.bytesSent += bytes.size
    }

    private suspend fun trySend(link: Link, counters: Counters, message: SyncMessage) {
        try {
            send(link, counters, message)
        } catch (e: LinkClosedException) {
            // Best effort only: we're already failing.
        }
    }

    private suspend fun receive(link: Link, counters: Counters): SyncMessage {
        val bytes = withTimeout(config.receiveTimeoutMs) { link.receive() }
        counters.messagesReceived++
        counters.bytesReceived += bytes.size
        val message = MessageCodec.decode(bytes)
        if (message is SyncMessage.Abort) throw PeerAbortedException(message.reason)
        return message
    }

    private companion object {
        /** Envelope, group ID and batch number, with margin. */
        const val MESSAGE_OVERHEAD_BYTES = 64

        /** Protobuf tag and length prefix per event. */
        const val PER_EVENT_OVERHEAD_BYTES = 4
    }
}
