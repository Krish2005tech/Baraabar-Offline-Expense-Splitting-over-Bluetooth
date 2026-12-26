package com.baraabar.sync.testing

import com.baraabar.domain.event.EncodedEvent
import com.baraabar.domain.event.EventBody
import com.baraabar.domain.event.EventCodec
import com.baraabar.domain.event.EventPayload
import com.baraabar.domain.expense.Category
import com.baraabar.domain.expense.ExpenseDetails
import com.baraabar.domain.id.DeviceId
import com.baraabar.domain.id.EventId
import com.baraabar.domain.id.ExpenseId
import com.baraabar.domain.id.GroupId
import com.baraabar.domain.id.MemberId
import com.baraabar.domain.money.CurrencySpec
import com.baraabar.domain.projection.GroupProjector
import com.baraabar.domain.projection.GroupState
import com.baraabar.domain.split.SplitSpec
import com.baraabar.domain.time.Hlc
import com.baraabar.domain.time.HlcClock
import com.baraabar.sync.log.Decision
import com.baraabar.sync.log.LocalEventWriter
import com.baraabar.sync.session.SyncConfig
import com.baraabar.sync.session.SyncResult
import com.baraabar.sync.session.SyncSession
import com.baraabar.sync.store.StoredEventDecoder
import com.baraabar.sync.store.seqs
import com.baraabar.sync.transport.Link
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import java.time.LocalDate

/** Readable, ordered IDs for sync tests. */
object SimIds {
    fun device(n: Int) = DeviceId("%032x".format(n))
    fun member(n: Int) = MemberId("%032x".format(0x1000 + n))
    fun group(n: Int) = GroupId("%032x".format(0x2000 + n))
    fun expense(n: Int) = ExpenseId("%032x".format(0x3000 + n))
}

/** A shared, manually advanced "real time" that each phone sees through its own clock offset. */
class SimTime(var nowMs: Long = 1_766_700_000_000L)

/**
 * A simulated phone: the real [LocalEventWriter], [SyncSession], HLC and
 * projection, over an in-memory store. Only storage and radio are fake.
 */
class SimPhone(
    val name: String,
    val device: DeviceId,
    private val time: SimTime,
    /** How wrong this phone's wall clock is. */
    var clockOffsetMs: Long = 0,
) {
    val store = InMemoryEventStore()
    val status = InMemorySyncStatusStore()
    val wall: () -> Long = { time.nowMs + clockOffsetMs }
    val clock = HlcClock(wall)
    val writer = LocalEventWriter(store, { device }, clock)

    fun session(config: SyncConfig = SyncConfig()) = SyncSession(device, store, clock, wall, status, config)

    suspend fun state(groupId: GroupId): GroupState? =
        GroupProjector.project(StoredEventDecoder.decode(store.transaction { allEvents(groupId) }).events)

    suspend fun heads(groupId: GroupId): Map<DeviceId, Long> = store.transaction { heads(groupId) }.seqs()

    // ---- Commands, written through the real writer ----------------------------

    suspend fun createGroup(groupId: GroupId, me: MemberId, name: String = "Trip") =
        write(groupId, EventPayload.GroupCreated(name, CurrencySpec.INR, me, "Member ${me.hex.takeLast(2)}"))

    suspend fun addMember(groupId: GroupId, member: MemberId) =
        write(groupId, EventPayload.MemberAdded(member, "Member ${member.hex.takeLast(2)}"))

    suspend fun addExpense(groupId: GroupId, id: ExpenseId, amount: Long, payer: MemberId, participants: Set<MemberId>) =
        write(groupId, EventPayload.ExpenseCreated(id, expense(amount, payer, participants)))

    /** Edits on top of the version this phone currently sees, like the real repository. */
    suspend fun editExpense(groupId: GroupId, id: ExpenseId, amount: Long, payer: MemberId, participants: Set<MemberId>): Boolean =
        writer.append(groupId) { state ->
            val record = state?.expense(id)
            if (record == null || record.isDeleted) Decision.NoWrite(false)
            else Decision.Append(EventPayload.ExpenseEdited(id, record.headEventId, expense(amount, payer, participants)), true)
        }

    suspend fun deleteExpense(groupId: GroupId, id: ExpenseId): Boolean = writer.append(groupId) { state ->
        val record = state?.expense(id)
        if (record == null || record.isDeleted) Decision.NoWrite(false)
        else Decision.Append(EventPayload.ExpenseDeleted(id, record.headEventId), true)
    }

    suspend fun restoreExpense(groupId: GroupId, id: ExpenseId): Boolean = writer.append(groupId) { state ->
        val delete = state?.expense(id)?.deleteEventId
        if (delete == null) Decision.NoWrite(false) else Decision.Append(EventPayload.ExpenseRestored(id, delete), true)
    }

    /**
     * Stands in for joining by QR code (Phase 4): receive only the group's
     * genesis event from [inviter]. A phone takes part in a group's sync only
     * once it holds the genesis; the first sync then fills in the rest.
     */
    suspend fun joinFrom(inviter: SimPhone, groupId: GroupId) {
        val genesis = inviter.store.transaction {
            heads(groupId).keys.flatMap { eventsAfter(groupId, it, 0, 1) }
                .first { it.type == com.baraabar.domain.event.EventType.GROUP_CREATED.code }
        }
        com.baraabar.sync.store.EventIngestor.ingest(store, groupId, listOf(genesis.bytes))
    }

    private suspend fun write(groupId: GroupId, payload: EventPayload) =
        writer.append(groupId) { Decision.Append(payload, Unit) }

    override fun toString() = name

    companion object {
        fun expense(amount: Long, payer: MemberId, participants: Set<MemberId>) = ExpenseDetails(
            description = "Expense",
            amountMinor = amount,
            payers = mapOf(payer to amount),
            split = SplitSpec.Equal(participants),
            category = Category.OTHER,
            date = LocalDate.of(2026, 12, 1),
            note = "",
        )
    }
}

/** Runs one session between two phones over a fresh link pair, both sides concurrently. */
suspend fun syncPair(
    a: SimPhone,
    b: SimPhone,
    faults: LinkFaults = LinkFaults.NONE,
    config: SyncConfig = SyncConfig(),
): Pair<SyncResult, SyncResult> {
    val pair = InMemoryLinkPair(faults)
    return runBoth(a.session(config), pair.a, b.session(config), pair.b)
}

suspend fun runBoth(sa: SyncSession, la: Link, sb: SyncSession, lb: Link): Pair<SyncResult, SyncResult> = coroutineScope {
    val ra = async { sa.run(la) }
    val rb = async { sb.run(lb) }
    ra.await() to rb.await()
}

/**
 * Builds correctly chained events for one author without a store, for testing
 * ingest validation directly.
 */
class EventFactory(val group: GroupId, val author: DeviceId, private var wall: Long = 1_000) {
    private var seq = 0L
    private var prev: EventId? = null

    fun next(payload: EventPayload, hlc: Hlc? = null): EncodedEvent {
        seq += 1
        val stamp = hlc ?: Hlc(wall, 0).also { wall += 10 }
        val encoded = EventCodec.encode(EventBody(group, author, seq, prev, stamp, payload))
        prev = encoded.event.id
        return encoded
    }

    /** An event with a chosen seq and prev, for building invalid chains on purpose. */
    fun custom(seq: Long, prev: EventId?, payload: EventPayload, hlc: Hlc = Hlc(wall, 0)): EncodedEvent =
        EventCodec.encode(EventBody(group, author, seq, prev, hlc, payload))
}
