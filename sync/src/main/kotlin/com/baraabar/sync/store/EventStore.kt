package com.baraabar.sync.store

import com.baraabar.domain.event.EncodedEvent
import com.baraabar.domain.id.DeviceId
import com.baraabar.domain.id.EventId
import com.baraabar.domain.id.GroupId
import com.baraabar.domain.time.Hlc

/**
 * An event exactly as stored and sent: the raw bytes, plus the indexed fields
 * copied out of them. Sync forwards [bytes] untouched and never re-encodes them.
 */
class StoredEvent(
    val id: EventId,
    val groupId: GroupId,
    val author: DeviceId,
    val seq: Long,
    val hlc: Hlc,
    val type: Int,
    val bytes: ByteArray,
) {
    companion object {
        fun of(encoded: EncodedEvent): StoredEvent {
            val e = encoded.event
            return StoredEvent(e.id, e.groupId, e.author, e.seq, e.hlc, e.payload.type.code, encoded.bytes)
        }
    }
}

/** The newest event held from one author in one group. */
data class Head(val seq: Long, val eventId: EventId)

/**
 * The event log, implemented by Room in the app and in memory in tests.
 *
 * **Invariant (gapless prefix):** for each (group, author), the store holds
 * exactly the events with seq 1..n, each with `prev` equal to the ID of the
 * one before. Only [EventIngestor] and `LocalEventWriter` insert, and both
 * enforce this. That's why a [Head] per author is a complete summary of what
 * a phone holds, and why sync can send only what's missing.
 */
interface EventStore {
    /**
     * Runs [block] atomically: the reads see one consistent state, and the
     * inserts are committed together or not at all (on an exception).
     * Concurrent transactions are serialised.
     */
    suspend fun <T> transaction(block: suspend EventLog.() -> T): T
}

/** Operations available inside [EventStore.transaction]. */
interface EventLog {
    suspend fun groupIds(): Set<GroupId>
    suspend fun heads(groupId: GroupId): Map<DeviceId, Head>
    suspend fun eventIdAt(groupId: GroupId, author: DeviceId, seq: Long): EventId?

    /** Events by [author] with `seq > afterSeq`, in seq order, at most [limit]. */
    suspend fun eventsAfter(groupId: GroupId, author: DeviceId, afterSeq: Long, limit: Int): List<StoredEvent>
    suspend fun allEvents(groupId: GroupId): List<StoredEvent>
    suspend fun maxHlc(): Hlc?
    suspend fun insert(event: StoredEvent)
}
