package com.baraabar.data.db

import com.baraabar.domain.id.DeviceId
import com.baraabar.domain.id.EventId
import com.baraabar.domain.id.GroupId
import com.baraabar.domain.time.Hlc
import com.baraabar.sync.store.StoredEvent

/** Maps between Room rows and the sync layer's [StoredEvent]. */
object StoredEvents {

    fun toEntity(event: StoredEvent, storedAtMs: Long) = EventEntity(
        eventId = event.id.hex,
        groupId = event.groupId.hex,
        author = event.author.hex,
        seq = event.seq,
        hlcWallMs = event.hlc.wallMs,
        hlcCounter = event.hlc.counter,
        type = event.type,
        body = event.bytes,
        storedAtMs = storedAtMs,
    )

    /**
     * Converts a row back. It throws only if the row's ID columns aren't valid
     * hex; the bytes themselves are checked later by `StoredEventDecoder`.
     */
    fun fromEntity(row: EventEntity) = StoredEvent(
        id = EventId(row.eventId),
        groupId = GroupId(row.groupId),
        author = DeviceId(row.author),
        seq = row.seq,
        hlc = Hlc(row.hlcWallMs, row.hlcCounter),
        type = row.type,
        bytes = row.body,
    )

    /** Rows whose ID columns are themselves corrupt are dropped here and counted by the caller. */
    fun fromEntities(rows: List<EventEntity>): List<StoredEvent> =
        rows.mapNotNull { runCatching { fromEntity(it) }.getOrNull() }
}
