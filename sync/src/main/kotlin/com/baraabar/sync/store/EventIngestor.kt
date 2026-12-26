package com.baraabar.sync.store

import com.baraabar.domain.event.DecodeResult
import com.baraabar.domain.event.Event
import com.baraabar.domain.event.EventCodec
import com.baraabar.domain.event.EventPayload
import com.baraabar.domain.event.EventType
import com.baraabar.domain.id.DeviceId
import com.baraabar.domain.id.GroupId
import com.baraabar.domain.id.KeyIds
import com.baraabar.domain.projection.GroupProjector
import com.baraabar.domain.projection.GroupState

/** Why a received event wasn't stored. */
enum class IngestRejection {
    /** Didn't decode, or used an unknown format version or event type. */
    MALFORMED,

    /** Belongs to a different group than the batch. */
    WRONG_GROUP,

    /** No event we hold introduces the author's public key, so it isn't a group device. */
    UNKNOWN_AUTHOR,

    /** The signature doesn't verify with the author's key: forged or altered. */
    BAD_SIGNATURE,

    /**
     * A `GroupCreated` whose author or group ID isn't derived from the key it
     * carries, or that isn't seq 1. Only the real creator can write one.
     */
    BAD_GENESIS,

    /** An event introducing a device whose ID isn't derived from the key it gives. */
    BAD_DEVICE_KEY,

    /** Skips a sequence number; we'd have a gap. The sender resends from our head. */
    GAP,

    /** `prev` doesn't match the event we hold at seq − 1: forged or corrupted history. */
    BROKEN_CHAIN,

    /**
     * Same author and seq as an event we hold, both validly signed, but with
     * different content. An honest device never does this, so it's evidence
     * of a cloned or misbehaving device. The pair is kept as proof.
     */
    EQUIVOCATION,
}

data class RejectedEvent(val reason: IngestRejection, val author: DeviceId?, val seq: Long?)

data class IngestReport(
    val accepted: List<Event>,
    val duplicates: Int,
    val rejected: List<RejectedEvent>,
    /** Proofs newly stored by this ingest. */
    val newProofs: Int = 0,
)

/**
 * Validates events from a peer and stores the valid ones, in one transaction.
 *
 * Checks for each event, in order:
 *  1. it decodes; its ID is the SHA-256 of its signed body (by construction);
 *  2. it belongs to the group being synced;
 *  3. its signature verifies with the author's public key, which must have
 *     been introduced by an event we hold (`GroupCreated`, `MemberAdded`,
 *     `DeviceLinked`), possibly earlier in the same batch. A `GroupCreated`
 *     verifies with the key it carries, which must also derive the group ID;
 *  4. if we already hold that (author, seq), it must be the same event: an
 *     identical one is a harmless **duplicate** (so ingest is idempotent), and
 *     a different one is **equivocation**, stored as proof;
 *  5. otherwise it must be exactly the next seq, with `prev` pointing at our
 *     current head for that author. This keeps the gapless-prefix invariant.
 *
 * Whether the author was still an *active* member when it wrote the event is
 * decided by the projection, which sees removals and cutoffs. Ingest only
 * guarantees that every stored event really comes from a device some member
 * introduced, so nothing can be forged and the log can't be filled by strangers.
 */
object EventIngestor {

    private val KEY_TYPES = EventType.entries.filter { it.introducesKey }.map { it.code }.toSet()

    suspend fun ingest(store: EventStore, groupId: GroupId, incoming: List<ByteArray>): IngestReport =
        store.transaction {
            val heads = heads(groupId).toMutableMap()
            val keys = KeyDirectory.load(this, groupId)
            val accepted = mutableListOf<Event>()
            val rejected = mutableListOf<RejectedEvent>()
            var duplicates = 0
            var proofs = 0
            // Events accepted in this batch, by (author, seq), for equivocation within one batch.
            val acceptedBytes = HashMap<Pair<DeviceId, Long>, ByteArray>()

            for (bytes in incoming) {
                val decoded = EventCodec.decode(bytes) as? DecodeResult.Ok
                if (decoded == null) {
                    rejected += RejectedEvent(IngestRejection.MALFORMED, null, null)
                    continue
                }
                val event = decoded.event
                fun reject(reason: IngestRejection) {
                    rejected += RejectedEvent(reason, event.author, event.seq)
                }
                if (event.groupId != groupId) {
                    reject(IngestRejection.WRONG_GROUP)
                    continue
                }
                val signatureProblem = keys.check(decoded)
                if (signatureProblem != null) {
                    reject(signatureProblem)
                    continue
                }
                val head = heads[event.author]
                val headSeq = head?.seq ?: 0L
                when {
                    event.seq <= headSeq -> {
                        val held = eventIdAt(groupId, event.author, event.seq)
                        if (held == event.id) {
                            duplicates++
                        } else {
                            reject(IngestRejection.EQUIVOCATION)
                            val ours = acceptedBytes[event.author to event.seq]
                                ?: eventsAfter(groupId, event.author, event.seq - 1, 1).firstOrNull()?.bytes
                            if (ours != null) {
                                insertProof(EquivocationProof(groupId, event.author, event.seq, ours, bytes))
                                proofs++
                            }
                        }
                    }
                    event.seq > headSeq + 1 -> reject(IngestRejection.GAP)
                    event.body.prev != head?.eventId -> reject(IngestRejection.BROKEN_CHAIN)
                    else -> {
                        insert(StoredEvent(event.id, event.groupId, event.author, event.seq, event.hlc, event.payload.type.code, bytes))
                        heads[event.author] = Head(event.seq, event.id)
                        acceptedBytes[event.author to event.seq] = bytes
                        keys.learn(event)
                        accepted += event
                    }
                }
            }
            IngestReport(accepted, duplicates, rejected, proofs)
        }

    /**
     * Checks relayed proofs: both events must decode, be for [groupId], share
     * author and seq, differ, and carry valid signatures by a known key. Valid
     * ones are stored. Returns how many were new and valid.
     */
    suspend fun ingestEvidence(store: EventStore, groupId: GroupId, events: List<ByteArray>): Int = store.transaction {
        val keys = KeyDirectory.load(this, groupId)
        val known = proofs(groupId).map { it.author to it.seq }.toMutableSet()
        val byPosition = LinkedHashMap<Pair<DeviceId, Long>, MutableList<Pair<Event, ByteArray>>>()
        for (bytes in events) {
            val decoded = EventCodec.decode(bytes) as? DecodeResult.Ok ?: continue
            val e = decoded.event
            if (e.groupId != groupId || keys.check(decoded) != null) continue
            byPosition.getOrPut(e.author to e.seq) { mutableListOf() } += e to bytes
        }
        var added = 0
        for ((position, candidates) in byPosition) {
            if (position in known) continue
            val (author, seq) = position
            val ours = eventsAfter(groupId, author, seq - 1, 1).firstOrNull()?.takeIf { it.seq == seq }
            val versions = buildList {
                if (ours != null) add(ours.id to ours.bytes)
                candidates.forEach { (e, b) -> add(e.id to b) }
            }.distinctBy { it.first }
            if (versions.size >= 2) {
                insertProof(EquivocationProof(groupId, author, seq, versions[0].second, versions[1].second))
                known += position
                added++
            }
        }
        added
    }

    /** Device keys of one group, from the events that introduce them. */
    private class KeyDirectory(private val keys: MutableMap<DeviceId, ByteArray>, private val groupId: GroupId) {

        fun check(decoded: DecodeResult.Ok): IngestRejection? {
            val event = decoded.event
            val payload = event.payload
            if (payload is EventPayload.GroupCreated) {
                val key = payload.creatorKey.toBytes()
                if (event.seq != 1L ||
                    KeyIds.deviceId(key) != event.author ||
                    KeyIds.groupId(key, payload.groupNonce.toBytes()) != groupId
                ) {
                    return IngestRejection.BAD_GENESIS
                }
                return if (EventCodec.verify(decoded, key)) null else IngestRejection.BAD_SIGNATURE
            }
            val key = keys[event.author] ?: return IngestRejection.UNKNOWN_AUTHOR
            if (!EventCodec.verify(decoded, key)) return IngestRejection.BAD_SIGNATURE
            introduced(payload)?.let { (device, newKey) ->
                if (KeyIds.deviceId(newKey) != device) return IngestRejection.BAD_DEVICE_KEY
            }
            return null
        }

        /** Records the key [event] introduces. Called only for verified, stored events. */
        fun learn(event: Event) {
            val payload = event.payload
            if (payload is EventPayload.GroupCreated) {
                keys[event.author] = payload.creatorKey.toBytes()
            } else {
                introduced(payload)?.let { (device, key) -> keys.putIfAbsent(device, key) }
            }
        }

        companion object {
            private fun introduced(payload: EventPayload): Pair<DeviceId, ByteArray>? = when (payload) {
                is EventPayload.MemberAdded -> payload.device?.let { it to payload.deviceKey!!.toBytes() }
                is EventPayload.DeviceLinked -> payload.device to payload.deviceKey.toBytes()
                else -> null
            }

            suspend fun load(log: EventLog, groupId: GroupId): KeyDirectory {
                val directory = KeyDirectory(HashMap(), groupId)
                // Stored events were verified when stored, so their keys are trusted. The
                // genesis comes first, so its key wins if a later event repeats a device.
                val events = StoredEventDecoder.decode(log.eventsOfTypes(groupId, KEY_TYPES)).events
                events.sortedBy { if (it.payload is EventPayload.GroupCreated) 0 else 1 }.forEach(directory::learn)
                return directory
            }
        }
    }
}

/** Events read back from storage, and how many rows failed the integrity check. */
data class DecodedEvents(val events: List<Event>, val corruptRows: Int)

/**
 * Decodes stored events. A row is used only if its bytes decode, hash to its
 * ID, and agree with its indexed fields. Corrupt or tampered rows are counted
 * and left out, never trusted. Signatures were checked when the row was
 * stored and aren't re-checked on every read (assumption A34).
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

/** For each device with an equivocation proof, the lowest seq at which it forked. */
fun forksOf(proofs: List<EquivocationProof>): Map<DeviceId, Long> =
    proofs.groupBy { it.author }.mapValues { (_, p) -> p.minOf { it.seq } }

/**
 * The group's state as every caller should see it: projected from all stored
 * events, leaving out what proven equivocators wrote from the fork on.
 */
suspend fun EventLog.projectGroup(groupId: GroupId): GroupState? =
    GroupProjector.project(StoredEventDecoder.decode(allEvents(groupId)).events, forksOf(proofs(groupId)))
