package com.baraabar.data.db

import androidx.room.withTransaction
import com.baraabar.domain.id.DeviceId
import com.baraabar.domain.id.EventId
import com.baraabar.domain.id.GroupId
import com.baraabar.domain.time.Hlc
import com.baraabar.sync.session.SyncStatusStore
import com.baraabar.sync.store.EquivocationProof
import com.baraabar.sync.store.EventLog
import com.baraabar.sync.store.EventStore
import com.baraabar.sync.store.Head
import com.baraabar.sync.store.StoredEvent

/**
 * The app's [EventStore]. A transaction is a Room transaction, so a batch
 * from a peer is stored completely or not at all. The shared
 * `EventStoreContract` tests check that it behaves exactly like the in-memory
 * store used in the simulations.
 */
class RoomEventStore(
    private val db: BaraabarDatabase,
    private val wallClock: () -> Long,
) : EventStore {
    private val dao = db.events()

    override suspend fun <T> transaction(block: suspend EventLog.() -> T): T =
        db.withTransaction { log.block() }

    private val log = object : EventLog {
        override suspend fun groupIds(): Set<GroupId> = dao.groupIds().map(::GroupId).toSet()

        override suspend fun heads(groupId: GroupId): Map<DeviceId, Head> =
            dao.heads(groupId.hex).associate { DeviceId(it.author) to Head(it.seq, EventId(it.eventId)) }

        override suspend fun eventIdAt(groupId: GroupId, author: DeviceId, seq: Long): EventId? =
            dao.eventIdAt(groupId.hex, author.hex, seq)?.let(::EventId)

        override suspend fun eventsAfter(groupId: GroupId, author: DeviceId, afterSeq: Long, limit: Int): List<StoredEvent> =
            StoredEvents.fromEntities(dao.eventsAfter(groupId.hex, author.hex, afterSeq, limit))

        override suspend fun allEvents(groupId: GroupId): List<StoredEvent> =
            StoredEvents.fromEntities(dao.forGroup(groupId.hex))

        override suspend fun maxHlc(): Hlc? = dao.maxHlc()?.let { Hlc(it.wallMs, it.counter) }

        override suspend fun eventsOfTypes(groupId: GroupId, types: Set<Int>): List<StoredEvent> =
            StoredEvents.fromEntities(dao.ofTypes(groupId.hex, types.toList()))

        override suspend fun insert(event: StoredEvent) = dao.insert(StoredEvents.toEntity(event, wallClock()))

        override suspend fun insertProof(proof: EquivocationProof) =
            dao.insertProof(ProofEntity(proof.groupId.hex, proof.author.hex, proof.seq, proof.first, proof.second))

        override suspend fun proofs(groupId: GroupId): List<EquivocationProof> =
            dao.proofs(groupId.hex).map { EquivocationProof(GroupId(it.groupId), DeviceId(it.author), it.seq, it.first, it.second) }
    }
}

/** Saves, after each completed group sync, when it happened and what the peer then held. */
class RoomSyncStatusStore(private val db: BaraabarDatabase) : SyncStatusStore {
    override suspend fun recordPeerSync(groupId: GroupId, peer: DeviceId, syncedAtMs: Long, peerHeads: Map<DeviceId, Long>) {
        val dao = db.syncStatus()
        db.withTransaction {
            dao.upsertPeer(PeerSyncEntity(groupId.hex, peer.hex, syncedAtMs))
            dao.clearPeerHeads(groupId.hex, peer.hex)
            dao.insertPeerHeads(peerHeads.map { (author, seq) -> PeerHeadEntity(groupId.hex, peer.hex, author.hex, seq) })
        }
    }
}
