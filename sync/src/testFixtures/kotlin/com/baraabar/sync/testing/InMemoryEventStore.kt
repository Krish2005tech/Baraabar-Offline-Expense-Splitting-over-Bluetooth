package com.baraabar.sync.testing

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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.TreeMap

/**
 * An in-memory [EventStore] with the same guarantees as the Room one:
 * transactions are serialised and roll back on exceptions, and both the event
 * ID and (group, author, seq) are unique. `EventStoreContract` runs against
 * both to prove they behave alike.
 */
class InMemoryEventStore : EventStore {
    private val mutex = Mutex()
    private val logs = HashMap<GroupId, HashMap<DeviceId, TreeMap<Long, StoredEvent>>>()
    private val ids = HashSet<EventId>()
    private val proofs = LinkedHashMap<Triple<GroupId, DeviceId, Long>, EquivocationProof>()

    override suspend fun <T> transaction(block: suspend EventLog.() -> T): T = mutex.withLock {
        val txn = Txn()
        try {
            txn.block()
        } catch (e: Throwable) {
            txn.rollback()
            throw e
        }
    }

    /** Number of stored events in a group, for test assertions. */
    suspend fun count(groupId: GroupId): Int = transaction { allEvents(groupId).size }

    private inner class Txn : EventLog {
        private val inserted = mutableListOf<StoredEvent>()
        private val insertedProofs = mutableListOf<Triple<GroupId, DeviceId, Long>>()

        override suspend fun groupIds(): Set<GroupId> = logs.keys.toSet()

        override suspend fun heads(groupId: GroupId): Map<DeviceId, Head> =
            logs[groupId].orEmpty().mapValues { (_, log) -> log.lastEntry().value.let { Head(it.seq, it.id) } }

        override suspend fun eventIdAt(groupId: GroupId, author: DeviceId, seq: Long): EventId? =
            logs[groupId]?.get(author)?.get(seq)?.id

        override suspend fun eventsAfter(groupId: GroupId, author: DeviceId, afterSeq: Long, limit: Int): List<StoredEvent> =
            logs[groupId]?.get(author)?.tailMap(afterSeq, false)?.values?.take(limit).orEmpty()

        override suspend fun allEvents(groupId: GroupId): List<StoredEvent> =
            logs[groupId].orEmpty().values.flatMap { it.values }

        override suspend fun eventsOfTypes(groupId: GroupId, types: Set<Int>): List<StoredEvent> =
            allEvents(groupId).filter { it.type in types }

        override suspend fun insertProof(proof: EquivocationProof) {
            val key = Triple(proof.groupId, proof.author, proof.seq)
            if (key !in proofs) {
                proofs[key] = proof
                insertedProofs += key
            }
        }

        override suspend fun proofs(groupId: GroupId): List<EquivocationProof> = proofs.values.filter { it.groupId == groupId }

        override suspend fun maxHlc(): Hlc? =
            logs.values.flatMap { g -> g.values.flatMap { it.values } }.maxOfOrNull { it.hlc }

        override suspend fun insert(event: StoredEvent) {
            val log = logs.getOrPut(event.groupId) { HashMap() }.getOrPut(event.author) { TreeMap() }
            check(event.id !in ids) { "UNIQUE constraint failed: event_id ${event.id}" }
            check(event.seq !in log) { "UNIQUE constraint failed: (group, author, seq) ${event.author}/${event.seq}" }
            log[event.seq] = event
            ids += event.id
            inserted += event
        }

        fun rollback() {
            insertedProofs.forEach(proofs::remove)
            for (e in inserted.asReversed()) {
                val group = logs.getValue(e.groupId)
                val log = group.getValue(e.author)
                log.remove(e.seq)
                if (log.isEmpty()) group.remove(e.author)
                if (group.isEmpty()) logs.remove(e.groupId)
                ids -= e.id
            }
        }
    }
}

class InMemorySyncStatusStore : SyncStatusStore {
    data class Entry(val syncedAtMs: Long, val peerHeads: Map<DeviceId, Long>)

    private val mutex = Mutex()
    private val entries = HashMap<Pair<GroupId, DeviceId>, Entry>()

    override suspend fun recordPeerSync(groupId: GroupId, peer: DeviceId, syncedAtMs: Long, peerHeads: Map<DeviceId, Long>) {
        mutex.withLock { entries[groupId to peer] = Entry(syncedAtMs, peerHeads) }
    }

    suspend fun entry(groupId: GroupId, peer: DeviceId): Entry? = mutex.withLock { entries[groupId to peer] }
}
