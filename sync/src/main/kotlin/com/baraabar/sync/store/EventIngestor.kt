package com.baraabar.sync.store

import com.baraabar.domain.event.DecodeResult
import com.baraabar.domain.event.Event
import com.baraabar.domain.event.EventCodec
import com.baraabar.domain.id.DeviceId
import com.baraabar.domain.id.GroupId

/** Why a received event wasn't stored. */
enum class IngestRejection {
    /** Didn't decode, or used an unknown format version or event type. */
    MALFORMED,

    /** Belongs to a different group than the batch. */
    WRONG_GROUP,

    /** Skips a sequence number; we'd have a gap. The sender resends from our head. */
    GAP,

    /** `prev` doesn't match the event we hold at seq − 1: forged or corrupted history. */
    BROKEN_CHAIN,

    /**
     * Same author and seq as an event we hold, but different content. An
     * honest device never does this, so it's evidence of tampering or of a
     * cloned device. Phase 4 keeps such pairs as proof and relays them.
     */
    EQUIVOCATION,
}

data class RejectedEvent(val reason: IngestRejection, val author: DeviceId?, val seq: Long?)

data class IngestReport(
    val accepted: List<Event>,
    val duplicates: Int,
    val rejected: List<RejectedEvent>,
)

/**
 * Validates events from a peer and stores the valid ones, in one transaction.
 *
 * Checks for each event, in order:
 *  1. it decodes, and its ID is the SHA-256 of its bytes (by construction);
 *  2. it belongs to the group being synced;
 *  3. if we already hold that (author, seq), it must be the same event: an
 *     identical one is a harmless **duplicate** (so ingest is idempotent), and
 *     a different one is **equivocation**;
 *  4. otherwise it must be exactly the next seq, with `prev` pointing at our
 *     current head for that author. This keeps the gapless-prefix invariant.
 *
 * Events in a batch may build on earlier events in the same batch.
 * Membership and signature checks are added in Phase 4.
 */
object EventIngestor {

    suspend fun ingest(store: EventStore, groupId: GroupId, incoming: List<ByteArray>): IngestReport =
        store.transaction {
            val heads = heads(groupId).toMutableMap()
            val accepted = mutableListOf<Event>()
            val rejected = mutableListOf<RejectedEvent>()
            var duplicates = 0

            for (bytes in incoming) {
                val event = (EventCodec.decode(bytes) as? DecodeResult.Ok)?.event
                if (event == null) {
                    rejected += RejectedEvent(IngestRejection.MALFORMED, null, null)
                    continue
                }
                if (event.groupId != groupId) {
                    rejected += RejectedEvent(IngestRejection.WRONG_GROUP, event.author, event.seq)
                    continue
                }
                val head = heads[event.author]
                val headSeq = head?.seq ?: 0L
                when {
                    event.seq <= headSeq -> {
                        if (eventIdAt(groupId, event.author, event.seq) == event.id) {
                            duplicates++
                        } else {
                            rejected += RejectedEvent(IngestRejection.EQUIVOCATION, event.author, event.seq)
                        }
                    }
                    event.seq > headSeq + 1 -> rejected += RejectedEvent(IngestRejection.GAP, event.author, event.seq)
                    event.body.prev != head?.eventId -> rejected += RejectedEvent(IngestRejection.BROKEN_CHAIN, event.author, event.seq)
                    else -> {
                        insert(StoredEvent(event.id, event.groupId, event.author, event.seq, event.hlc, event.payload.type.code, bytes))
                        heads[event.author] = Head(event.seq, event.id)
                        accepted += event
                    }
                }
            }
            IngestReport(accepted, duplicates, rejected)
        }
}

/** Events read back from storage, and how many rows failed the integrity check. */
data class DecodedEvents(val events: List<Event>, val corruptRows: Int)

/**
 * Decodes stored events. A row is used only if its bytes decode, hash to its
 * ID, and agree with its indexed fields. Corrupt or tampered rows are counted
 * and left out, never trusted.
 */
object StoredEventDecoder {
    fun decode(rows: List<StoredEvent>): DecodedEvents {
        val events = ArrayList<Event>(rows.size)
        var corrupt = 0
        for (row in rows) {
            val event = (EventCodec.decode(row.bytes) as? DecodeResult.Ok)?.event
            if (event != null && matches(row, event)) events += event else corrupt++
        }
        return DecodedEvents(events, corrupt)
    }

    private fun matches(row: StoredEvent, event: Event): Boolean =
        event.id == row.id &&
            event.groupId == row.groupId &&
            event.author == row.author &&
            event.seq == row.seq &&
            event.hlc == row.hlc &&
            event.payload.type.code == row.type
}

/** Reduces heads to sequence numbers, which is what peers exchange. */
fun Map<DeviceId, Head>.seqs(): Map<DeviceId, Long> = mapValues { it.value.seq }
