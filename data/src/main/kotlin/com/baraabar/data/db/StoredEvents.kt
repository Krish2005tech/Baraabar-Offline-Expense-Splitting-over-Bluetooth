package com.baraabar.data.db

import com.baraabar.domain.event.DecodeResult
import com.baraabar.domain.event.EncodedEvent
import com.baraabar.domain.event.Event
import com.baraabar.domain.event.EventCodec

/** The events read back from storage, and how many rows failed the integrity check. */
data class DecodedEvents(val events: List<Event>, val corruptRows: Int)

/** Converts between [EncodedEvent] and [EventEntity], checking integrity on the way back. */
object StoredEvents {

    fun toEntity(encoded: EncodedEvent, storedAtMs: Long): EventEntity {
        val e = encoded.event
        return EventEntity(
            eventId = e.id.hex,
            groupId = e.groupId.hex,
            author = e.author.hex,
            seq = e.seq,
            hlcWallMs = e.hlc.wallMs,
            hlcCounter = e.hlc.counter,
            type = e.payload.type.code,
            body = encoded.bytes,
            storedAtMs = storedAtMs,
        )
    }

    /**
     * Decodes stored rows. A row is used only if its body decodes, hashes to
     * its event ID, and agrees with its indexed columns. Otherwise it's left
     * out and counted, never trusted: storage corruption or tampering then
     * shows up instead of silently changing balances.
     */
    fun decode(rows: List<EventEntity>): DecodedEvents {
        val events = ArrayList<Event>(rows.size)
        var corrupt = 0
        for (row in rows) {
            val event = (EventCodec.decode(row.body) as? DecodeResult.Ok)?.event
            if (event != null && matches(row, event)) events += event else corrupt++
        }
        return DecodedEvents(events, corrupt)
    }

    private fun matches(row: EventEntity, event: Event): Boolean =
        event.id.hex == row.eventId &&
            event.groupId.hex == row.groupId &&
            event.author.hex == row.author &&
            event.seq == row.seq &&
            event.hlc.wallMs == row.hlcWallMs &&
            event.hlc.counter == row.hlcCounter &&
            event.payload.type.code == row.type
}
