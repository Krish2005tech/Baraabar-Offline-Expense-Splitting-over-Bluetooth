package com.baraabar.domain.event

import com.baraabar.domain.expense.ExpenseDetails
import com.baraabar.domain.expense.Settlement
import com.baraabar.domain.id.DeviceId
import com.baraabar.domain.id.EventId
import com.baraabar.domain.id.ExpenseId
import com.baraabar.domain.id.GroupId
import com.baraabar.domain.id.MemberId
import com.baraabar.domain.id.SettlementId
import com.baraabar.domain.money.CurrencySpec
import com.baraabar.domain.time.Hlc

/**
 * The signed part of an event: everything except the signature. A signature
 * envelope wraps it in Phase 4.
 *
 * @property seq this device's sequence number in this group: 1, 2, 3 and so on,
 *   with no gaps (assumption A12)
 * @property prev the [EventId] of this device's event `seq − 1` in this group,
 *   or `null` for `seq == 1`. This makes each device's events a hash chain.
 */
data class EventBody(
    val groupId: GroupId,
    val author: DeviceId,
    val seq: Long,
    val prev: EventId?,
    val hlc: Hlc,
    val payload: EventPayload,
) {
    init {
        require(seq >= 1) { "seq starts at 1" }
        require((seq == 1L) == (prev == null)) { "prev must be null exactly when seq == 1" }
    }
}

/** An event body together with its content address `SHA-256(encoded body)`. */
data class Event(val id: EventId, val body: EventBody) {
    val groupId: GroupId get() = body.groupId
    val author: DeviceId get() = body.author
    val seq: Long get() = body.seq
    val hlc: Hlc get() = body.hlc
    val payload: EventPayload get() = body.payload
}

/**
 * What changed. Every payload is immutable. An edit is a new event pointing at
 * the version it replaces ([base]), never a change to an old event.
 */
sealed interface EventPayload {
    val type: EventType

    data class GroupCreated(
        val name: String,
        val currency: CurrencySpec,
        val creator: MemberId,
        val creatorName: String,
    ) : EventPayload {
        override val type get() = EventType.GROUP_CREATED
    }

    data class GroupRenamed(val name: String) : EventPayload {
        override val type get() = EventType.GROUP_RENAMED
    }

    data class MemberAdded(val member: MemberId, val displayName: String) : EventPayload {
        override val type get() = EventType.MEMBER_ADDED
    }

    data class ExpenseCreated(val expenseId: ExpenseId, val details: ExpenseDetails) : EventPayload {
        override val type get() = EventType.EXPENSE_CREATED
    }

    /** [base] is the event whose version this edit replaces; it's used to detect concurrent edits. */
    data class ExpenseEdited(val expenseId: ExpenseId, val base: EventId, val details: ExpenseDetails) : EventPayload {
        override val type get() = EventType.EXPENSE_EDITED
    }

    /** [base] is the version that was current when the user deleted the expense. */
    data class ExpenseDeleted(val expenseId: ExpenseId, val base: EventId) : EventPayload {
        override val type get() = EventType.EXPENSE_DELETED
    }

    /** [base] is the delete event this restore undoes. */
    data class ExpenseRestored(val expenseId: ExpenseId, val base: EventId) : EventPayload {
        override val type get() = EventType.EXPENSE_RESTORED
    }

    data class SettlementRecorded(val settlementId: SettlementId, val settlement: Settlement) : EventPayload {
        override val type get() = EventType.SETTLEMENT_RECORDED
    }

    /** [base] is the event that recorded the settlement. */
    data class SettlementDeleted(val settlementId: SettlementId, val base: EventId) : EventPayload {
        override val type get() = EventType.SETTLEMENT_DELETED
    }
}

/**
 * Event type codes on the wire. These numbers are permanent: never reuse or
 * renumber them, because old events must stay readable.
 */
enum class EventType(val code: Int) {
    GROUP_CREATED(1),
    GROUP_RENAMED(2),
    MEMBER_ADDED(3),
    EXPENSE_CREATED(10),
    EXPENSE_EDITED(11),
    EXPENSE_DELETED(12),
    EXPENSE_RESTORED(13),
    SETTLEMENT_RECORDED(20),
    SETTLEMENT_DELETED(21),
    ;

    companion object {
        private val byCode = entries.associateBy { it.code }
        fun fromCode(code: Int): EventType? = byCode[code]
    }
}
