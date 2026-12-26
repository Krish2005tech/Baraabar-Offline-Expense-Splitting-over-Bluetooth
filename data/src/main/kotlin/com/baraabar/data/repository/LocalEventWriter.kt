package com.baraabar.data.repository

import androidx.room.withTransaction
import com.baraabar.data.db.BaraabarDatabase
import com.baraabar.data.db.StoredEvents
import com.baraabar.data.identity.DeviceIdentity
import com.baraabar.domain.event.Event
import com.baraabar.domain.event.EventBody
import com.baraabar.domain.event.EventCodec
import com.baraabar.domain.id.EventId
import com.baraabar.domain.id.GroupId
import com.baraabar.domain.projection.GroupProjector
import com.baraabar.domain.projection.GroupState
import com.baraabar.domain.time.Hlc
import com.baraabar.domain.time.HlcClock
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The only code path that creates events on this phone.
 *
 * Each [append] does one atomic step, serialised by a mutex and wrapped in a
 * Room transaction:
 *  1. Rebuild the group's current state from its events.
 *  2. Let the command decide what to write, or reject it.
 *  3. Write the event with the next per-device seq, `prev` set to the
 *     previous event's ID, and a fresh HLC tick.
 *
 * Because the check and the write happen together, two quick taps can't both
 * pass validation against the same stale state, and this device's seq numbers
 * stay gapless and unique.
 */
class LocalEventWriter(
    private val db: BaraabarDatabase,
    private val identity: DeviceIdentity,
    private val clock: HlcClock,
    private val wallClock: () -> Long,
) {
    private val mutex = Mutex()
    private var clockSeeded = false

    suspend fun <T> append(
        groupId: GroupId,
        afterAppend: suspend (Event) -> Unit = {},
        decide: (GroupState?) -> Decision<T>,
    ): CommandResult<T> = mutex.withLock {
        val author = identity.deviceId()
        db.withTransaction {
            seedClockOnce()
            val rows = db.events().forGroup(groupId.hex)
            val state = GroupProjector.project(StoredEvents.decode(rows).events)

            when (val decision = decide(state)) {
                is Decision.Reject -> CommandResult.Rejected(decision.error)
                is Decision.Append -> {
                    val latest = db.events().latestBy(groupId.hex, author.hex)
                    val body = EventBody(
                        groupId = groupId,
                        author = author,
                        seq = (latest?.seq ?: 0L) + 1,
                        prev = latest?.let { EventId(it.eventId) },
                        hlc = clock.tick(),
                        payload = decision.payload,
                    )
                    val encoded = EventCodec.encode(body)
                    db.events().insert(StoredEvents.toEntity(encoded, storedAtMs = wallClock()))
                    afterAppend(encoded.event)
                    CommandResult.Ok(decision.result)
                }
            }
        }
    }

    /**
     * After a restart the clock must continue from the newest timestamp
     * already stored. A clock that started from zero could issue a timestamp
     * lower than one this phone already used, breaking the HLC guarantee.
     */
    private suspend fun seedClockOnce() {
        if (clockSeeded) return
        db.events().maxHlc()?.let { clock.observe(Hlc(it.wallMs, it.counter)) }
        clockSeeded = true
    }
}
