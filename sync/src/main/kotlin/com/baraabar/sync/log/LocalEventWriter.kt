package com.baraabar.sync.log

import com.baraabar.domain.event.Event
import com.baraabar.domain.event.EventBody
import com.baraabar.domain.event.EventCodec
import com.baraabar.domain.event.EventPayload
import com.baraabar.domain.id.DeviceId
import com.baraabar.domain.id.GroupId
import com.baraabar.domain.projection.GroupProjector
import com.baraabar.domain.projection.GroupState
import com.baraabar.domain.time.HlcClock
import com.baraabar.sync.store.EventStore
import com.baraabar.sync.store.StoredEvent
import com.baraabar.sync.store.StoredEventDecoder
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** What a command decides after looking at the current state. */
sealed interface Decision<out R> {
    /** Write [payload] as a new event, then return [result]. */
    data class Append<R>(val payload: EventPayload, val result: R) : Decision<R>

    /** Write nothing and return [result], for example a rejection. */
    data class NoWrite<R>(val result: R) : Decision<R>
}

/** Supplies this phone's device ID. Phase 4 derives it from the Keystore public key. */
fun interface LocalDevice {
    suspend fun deviceId(): DeviceId
}

/**
 * The only code path that creates events on this phone. The app and the
 * simulated phones in tests both use it.
 *
 * Each [append] is one atomic step, serialised and run in a store transaction:
 *  1. Rebuild the group's current state from its events.
 *  2. Let the command decide what to write, or nothing.
 *  3. Write the event with the next per-device seq, `prev` set to the
 *     previous event's ID, and a fresh HLC tick.
 *
 * Because the check and the write happen together, two quick taps can't both
 * pass validation against the same stale state, and this device's seq numbers
 * stay gapless and unique.
 *
 * [clock] must be the same instance the sync session uses, so local events
 * order after everything received from peers.
 */
class LocalEventWriter(
    private val store: EventStore,
    private val device: LocalDevice,
    private val clock: HlcClock,
) {
    private val mutex = Mutex()
    private var clockSeeded = false

    suspend fun <R> append(
        groupId: GroupId,
        afterAppend: suspend (Event) -> Unit = {},
        decide: (GroupState?) -> Decision<R>,
    ): R = mutex.withLock {
        val author = device.deviceId()
        store.transaction {
            if (!clockSeeded) {
                // After a restart, continue from the newest stored timestamp, so
                // a new event can never get a timestamp lower than one already used.
                maxHlc()?.let(clock::observe)
                clockSeeded = true
            }
            val state = GroupProjector.project(StoredEventDecoder.decode(allEvents(groupId)).events)
            when (val decision = decide(state)) {
                is Decision.NoWrite -> decision.result
                is Decision.Append -> {
                    val head = heads(groupId)[author]
                    val encoded = EventCodec.encode(
                        EventBody(
                            groupId = groupId,
                            author = author,
                            seq = (head?.seq ?: 0L) + 1,
                            prev = head?.eventId,
                            hlc = clock.tick(),
                            payload = decision.payload,
                        ),
                    )
                    insert(StoredEvent.of(encoded))
                    afterAppend(encoded.event)
                    decision.result
                }
            }
        }
    }
}
