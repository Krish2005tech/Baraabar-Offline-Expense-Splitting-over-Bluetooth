package com.baraabar.sync.session

import com.baraabar.crypto.GroupKeys
import com.baraabar.crypto.Handshake
import com.baraabar.crypto.HandshakeException
import com.baraabar.crypto.Hashes
import com.baraabar.crypto.SessionKeys
import com.baraabar.domain.event.EventPayload
import com.baraabar.domain.id.Blob
import com.baraabar.domain.id.DeviceId
import com.baraabar.domain.id.GroupId
import com.baraabar.domain.id.IdGenerator
import com.baraabar.domain.id.KeyIds
import com.baraabar.domain.policy.NameRules
import com.baraabar.domain.projection.GroupState
import com.baraabar.domain.time.Hlc
import com.baraabar.domain.time.HlcClock
import com.baraabar.sync.keys.GroupKeyring
import com.baraabar.sync.keys.Invite
import com.baraabar.sync.keys.PendingJoin
import com.baraabar.sync.log.Decision
import com.baraabar.sync.log.LocalEventWriter
import com.baraabar.sync.log.LocalIdentity
import com.baraabar.sync.protocol.AbortReason
import com.baraabar.sync.protocol.MessageCodec
import com.baraabar.sync.protocol.ProtocolException
import com.baraabar.sync.protocol.SyncMessage
import com.baraabar.sync.store.projectGroup
import com.baraabar.sync.store.EventIngestor
import com.baraabar.sync.store.EventStore
import com.baraabar.sync.store.RejectedEvent
import com.baraabar.sync.store.StoredEvent
import com.baraabar.sync.store.seqs
import com.baraabar.sync.transport.Link
import com.baraabar.sync.transport.LinkClosedException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import java.security.SecureRandom
import java.util.PriorityQueue

/**
 * One sync conversation over a [Link] (design §6).
 *
 * ```
 * handshake (initiator = the phone that connected):  HS1 → ← HS2  HS3 →
 *   mutual authentication with device keys; from here on every message is
 *   encrypted and authenticated by SecureLink
 * both:   Hello{group tokens, join request?}
 * both:   Accept{groups this side will sync with this peer}  →  shared = intersection
 * per shared group, both directions at once:
 *         Summary{author → head}
 *         Evidence{conflicting signed events}          (only if there are any)
 *         Events{batch} ─────────────→  ingest (verify and store atomically)
 *                       ←───────────── Ack{batch, heads after storing}
 *         … one unacknowledged batch per direction, continuing from the Ack's heads …
 *         Secret{newest epoch}                          (only if the peer lacks it)
 *         Done
 * both:   Bye
 * ```
 *
 * Who may sync a group: a peer whose token proves it holds a secret of the
 * group *and* whose device is active in our projection. A joiner is accepted
 * instead by its invite proof, by the inviting device only.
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
    private val identity: LocalIdentity,
    private val store: EventStore,
    private val keyring: GroupKeyring,
    private val writer: LocalEventWriter,
    private val clock: HlcClock,
    private val wallClock: () -> Long,
    private val status: SyncStatusStore,
    private val config: SyncConfig = SyncConfig(),
    private val random: SecureRandom = SecureRandom(),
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
        var proofs = 0
        var secretsReceived = 0
        val rejected = mutableListOf<RejectedEvent>()
        val stuck = mutableSetOf<DeviceId>()
        val divergent = mutableSetOf<DeviceId>()
        var completed = false

        fun toStats() = GroupSyncStats(
            groupId, sent, received, duplicates, rejected.toList(), stuck.toSet(), divergent.toSet(), completed,
            proofsReceived = proofs, secretsReceived = secretsReceived,
        )
    }

    /** Everything decided after Hello: per group, the peer's newest matched epoch. */
    private class Context(
        val peer: DeviceId,
        val transcriptHash: ByteArray,
        val mySecrets: Map<GroupId, Map<Int, Blob>>,
        val peerEpochs: Map<GroupId, Int>,
    )

    /**
     * @param initiator true on the phone that opened the connection. The two
     *   sides of one link must pass different values.
     */
    suspend fun run(raw: Link, initiator: Boolean): SyncResult {
        val started = wallClock()
        val counters = Counters()
        val progress = mutableListOf<GroupProgress>()
        var peer: DeviceId? = null
        var joined: GroupId? = null
        var joinRejected = false
        var link: Link = raw

        val outcome: SyncOutcome = try {
            val signer = identity.signer()
            val local = KeyIds.deviceId(signer.publicKey)
            val keys = handshake(raw, counters, initiator, signer)
            val peerDevice = KeyIds.deviceId(keys.peerPublicKey)
            peer = peerDevice
            link = SecureLink(raw, keys)
            if (peerDevice == local) {
                trySend(link, counters, SyncMessage.Abort(AbortReason.SELF_CONNECTION))
                throw SelfConnection()
            }
            val myRole = if (initiator) 0 else 1
            val peerRole = 1 - myRole
            val th = keys.transcriptHash

            // ---- Hello: prove which groups we hold, without naming them ----
            val mySecrets = keyring.secrets()
            val tokens = mySecrets.flatMap { (_, epochs) ->
                epochs.map { (epoch, secret) -> GroupKeys.groupToken(secret.toBytes(), epoch, th, myRole) }
            }
            val myJoin: PendingJoin? = keyring.pendingJoins().firstOrNull { it.invite.inviter == peerDevice }
            val joinRequest = myJoin?.let {
                val inviteId = it.invite.inviteId.toBytes()
                SyncMessage.JoinRequest(inviteId, GroupKeys.joinMac(it.invite.secret.toBytes(), th, inviteId, myRole), it.displayName)
            }
            send(link, counters, SyncMessage.Hello(SyncMessage.PROTOCOL_VERSION, tokens, joinRequest))
            val hello = receive(link, counters) as? SyncMessage.Hello ?: throw ProtocolException("Expected Hello")
            if (hello.protocolVersion != SyncMessage.PROTOCOL_VERSION) {
                trySend(link, counters, SyncMessage.Abort(AbortReason.UNSUPPORTED_VERSION))
                throw VersionMismatch(hello.protocolVersion)
            }

            // ---- Which groups the peer proved it holds, and at which epoch ----
            val peerTokens = hello.groupTokens.map { Blob.of(it) }.toHashSet()
            val peerEpochs = HashMap<GroupId, Int>()
            for ((groupId, epochs) in mySecrets) {
                val matched = epochs.filter { (epoch, secret) ->
                    Blob.of(GroupKeys.groupToken(secret.toBytes(), epoch, th, peerRole)) in peerTokens
                }.keys
                if (matched.isNotEmpty()) peerEpochs[groupId] = matched.max()
            }
            hello.join?.let { request ->
                val invite = acceptJoin(request, peerDevice, keys, th, peerRole)
                if (invite != null) peerEpochs[invite.groupId] = maxOf(peerEpochs[invite.groupId] ?: -1, invite.epoch)
            }

            // ---- Accept: groups where the peer is an active member device ----
            val myAccept = peerEpochs.keys.filter { state(it)?.isActiveDevice(peerDevice) == true }.toMutableSet()
            myJoin?.let { myAccept += it.invite.groupId }
            send(link, counters, SyncMessage.Accept(myAccept.sorted()))
            val theirAccept = receive(link, counters) as? SyncMessage.Accept ?: throw ProtocolException("Expected Accept")
            val shared = myAccept.intersect(theirAccept.groups.toSet()).sorted()
            if (myJoin != null && myJoin.invite.groupId !in shared) joinRejected = true

            val context = Context(peerDevice, th, mySecrets, peerEpochs)
            for (groupId in shared) {
                val p = GroupProgress(groupId).also { progress += it }
                syncGroup(link, counters, context, p)
            }
            if (myJoin != null && myJoin.invite.groupId in shared) {
                if (completeJoin(myJoin, local)) joined = myJoin.invite.groupId else joinRejected = true
            }
            send(link, counters, SyncMessage.Bye)
            awaitBye(link, counters)
            SyncOutcome.Completed
        } catch (e: HandshakeException) {
            SyncOutcome.Failed(FailureReason.HANDSHAKE_FAILED, e.message ?: "handshake failed")
        } catch (e: SelfConnection) {
            SyncOutcome.Failed(FailureReason.SELF_CONNECTION, "connected to ourselves")
        } catch (e: VersionMismatch) {
            SyncOutcome.Failed(FailureReason.UNSUPPORTED_VERSION, "peer speaks version ${e.version}")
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
            raw.close()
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
            joinedGroup = joined,
            joinRejected = joinRejected,
        )
    }

    private class SelfConnection : Exception()
    private class VersionMismatch(val version: Int) : Exception()

    private suspend fun handshake(raw: Link, counters: Counters, initiator: Boolean, signer: com.baraabar.crypto.DeviceSigner): SessionKeys =
        if (initiator) {
            val hs = Handshake.Initiator(signer, random)
            sendRaw(raw, counters, hs.hello())
            sendRaw(raw, counters, hs.respond(receiveRaw(raw, counters)))
            hs.result()
        } else {
            val hs = Handshake.Responder(signer, random)
            sendRaw(raw, counters, hs.respond(receiveRaw(raw, counters)))
            hs.finish(receiveRaw(raw, counters))
        }

    /**
     * The inviter's side of a join. The request must name an open invite of
     * ours and prove its secret in this session; the invite is then used up,
     * and the joiner's device is added (or linked to the invite's member).
     * Returns the invite if the joiner is now an active device of its group.
     */
    private suspend fun acceptJoin(
        request: SyncMessage.JoinRequest,
        peer: DeviceId,
        keys: SessionKeys,
        th: ByteArray,
        peerRole: Int,
    ): Invite? {
        val invite = keyring.useInvite(Blob.of(request.inviteId), wallClock()) ?: return null
        val expected = GroupKeys.joinMac(invite.secret.toBytes(), th, request.inviteId, peerRole)
        if (!Hashes.constantTimeEquals(expected, request.mac)) return null
        val name = request.displayName.trim()
        val key = Blob.of(keys.peerPublicKey)
        val added = writer.append(invite.groupId) { state ->
            val existing = state?.device(peer)
            when {
                state == null -> Decision.NoWrite(false)
                existing != null -> Decision.NoWrite(existing.isActive)
                invite.member != null -> {
                    val member = state.member(invite.member)
                    if (member == null || !member.isActive) Decision.NoWrite(false)
                    else Decision.Append(EventPayload.DeviceLinked(invite.member, peer, key), true)
                }
                !NameRules.isValidDisplayName(name) -> Decision.NoWrite(false)
                else -> Decision.Append(EventPayload.MemberAdded(IdGenerator().memberId(), name, peer, key), true)
            }
        }
        return invite.takeIf { added }
    }

    /**
     * The joiner's side, after syncing the group: the projection must now show
     * our device as active, and the invite's secret must match the group's
     * commitment for its epoch. Only then is the group (and its secret) ours.
     */
    private suspend fun completeJoin(join: PendingJoin, local: DeviceId): Boolean {
        val invite = join.invite
        val state = state(invite.groupId) ?: return false
        if (!state.isActiveDevice(local)) return false
        if (state.secretCommitments[invite.epoch] != Blob.of(GroupKeys.commitment(invite.secret.toBytes()))) return false
        keyring.addSecret(invite.groupId, invite.epoch, invite.secret)
        keyring.removePendingJoin(invite.groupId)
        return true
    }

    private suspend fun state(groupId: GroupId): GroupState? =
        store.transaction { projectGroup(groupId) }

    private suspend fun syncGroup(link: Link, counters: Counters, context: Context, p: GroupProgress) {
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
                sendSecretIfNeeded(link, counters, context, groupId)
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
                    // for that author, so both stop sending it, report it, and send
                    // their version so the other side holds a verifiable proof.
                    val (forked, evidence) = store.transaction {
                        val forked = msg.heads.filter { (author, head) ->
                            eventIdAt(groupId, author, head.seq).let { it != null && it != head.eventId }
                        }
                        val ours = forked.mapNotNull { (author, head) -> eventsAfter(groupId, author, head.seq - 1, 1).firstOrNull()?.bytes }
                        val proofs = proofs(groupId).flatMap { listOf(it.first, it.second) }
                        forked.keys to (ours + proofs)
                    }
                    p.divergent += forked
                    p.stuck += forked
                    if (evidence.isNotEmpty()) send(link, counters, SyncMessage.Evidence(groupId, evidence))
                    peerHeads = msg.heads.seqs().toMutableMap()
                    sendNextOrDone()
                }
                is SyncMessage.Evidence -> {
                    requireGroup(msg.groupId, groupId)
                    p.proofs += EventIngestor.ingestEvidence(store, groupId, msg.events)
                }
                is SyncMessage.Events -> {
                    requireGroup(msg.groupId, groupId)
                    if (peerDone) throw ProtocolException("Events after Done")
                    val report = EventIngestor.ingest(store, groupId, msg.events)
                    p.received += report.accepted.size
                    p.duplicates += report.duplicates
                    p.rejected += report.rejected
                    p.proofs += report.newProofs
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
                is SyncMessage.Secret -> {
                    requireGroup(msg.groupId, groupId)
                    if (receiveSecret(msg)) p.secretsReceived++
                }
                is SyncMessage.Done -> {
                    requireGroup(msg.groupId, groupId)
                    peerDone = true
                }
                else -> throw ProtocolException("Unexpected ${msg::class.simpleName} while syncing a group")
            }
        }

        p.completed = true
        status.recordPeerSync(groupId, context.peer, wallClock(), peerHeads!!.toMap())
    }

    /**
     * Sends our newest secret for the group if the peer proved only an older
     * epoch, and only if the peer is still an active device in our view, which
     * by now includes everything the peer sent. A removed member never gets
     * the rotated secret.
     */
    private suspend fun sendSecretIfNeeded(link: Link, counters: Counters, context: Context, groupId: GroupId) {
        val mine = context.mySecrets[groupId] ?: return
        val (epoch, secret) = mine.maxByOrNull { it.key } ?: return
        if (epoch <= (context.peerEpochs[groupId] ?: -1)) return
        if (state(groupId)?.isActiveDevice(context.peer) != true) return
        send(link, counters, SyncMessage.Secret(groupId, epoch, secret.toBytes()))
    }

    /** Keeps a received secret only if the group's log commits to exactly that secret. */
    private suspend fun receiveSecret(msg: SyncMessage.Secret): Boolean {
        val commitment = state(msg.groupId)?.secretCommitments?.get(msg.epoch) ?: return false
        if (commitment != Blob.of(GroupKeys.commitment(msg.secret))) return false
        keyring.addSecret(msg.groupId, msg.epoch, Blob.of(msg.secret))
        return true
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
     * arrive before their effects: an event introducing a device always has a
     * lower HLC than that device's own events, so the receiver knows each key
     * before it needs it.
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

    private suspend fun sendRaw(link: Link, counters: Counters, bytes: ByteArray) {
        link.send(bytes)
        counters.messagesSent++
        counters.bytesSent += bytes.size
    }

    private suspend fun receiveRaw(link: Link, counters: Counters): ByteArray {
        val bytes = withTimeout(config.receiveTimeoutMs) { link.receive() }
        counters.messagesReceived++
        counters.bytesReceived += bytes.size
        return bytes
    }

    private suspend fun send(link: Link, counters: Counters, message: SyncMessage) =
        sendRaw(link, counters, MessageCodec.encode(message))

    private suspend fun trySend(link: Link, counters: Counters, message: SyncMessage) {
        try {
            send(link, counters, message)
        } catch (e: LinkClosedException) {
            // Best effort only: we're already failing.
        }
    }

    private suspend fun receive(link: Link, counters: Counters): SyncMessage {
        val message = MessageCodec.decode(receiveRaw(link, counters))
        if (message is SyncMessage.Abort) throw PeerAbortedException(message.reason)
        return message
    }

    private companion object {
        /** Envelope, group ID, batch number and the AEAD tag, with margin. */
        const val MESSAGE_OVERHEAD_BYTES = 64

        /** Protobuf tag and length prefix per event. */
        const val PER_EVENT_OVERHEAD_BYTES = 4
    }
}
