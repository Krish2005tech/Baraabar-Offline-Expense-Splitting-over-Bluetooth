package com.baraabar.domain.projection

import com.baraabar.domain.balance.Debt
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
 * A group's state, derived from its events by [GroupProjector]. Nothing here
 * is stored; it can always be rebuilt from the event log.
 */
data class GroupState(
    val groupId: GroupId,
    val name: String,
    val currency: CurrencySpec,
    val createdBy: MemberId,
    /** Sorted by member ID. */
    val members: List<Member>,
    /** Includes deleted expenses (flagged), so they can be shown and restored. */
    val expenses: List<ExpenseRecord>,
    val settlements: List<SettlementRecord>,
    /** Newest first. */
    val history: List<HistoryEntry>,
    /** Positive means the group owes this member. The values add up to zero. */
    val netBalances: Map<MemberId, Long>,
    /** Who owes whom, without simplification. */
    val pairwiseDebts: List<Debt>,
    /** Greedy simplified payments, at most n − 1 of them. */
    val simplifiedDebts: List<Debt>,
    val eventCount: Int,
    /** The newest HLC among the group's events. */
    val latestHlc: Hlc,
) {
    fun member(id: MemberId): Member? = members.firstOrNull { it.id == id }
    fun expense(id: ExpenseId): ExpenseRecord? = expenses.firstOrNull { it.id == id }
    fun settlement(id: SettlementId): SettlementRecord? = settlements.firstOrNull { it.id == id }
    val activeExpenses: List<ExpenseRecord> get() = expenses.filterNot { it.isDeleted }
    val activeSettlements: List<SettlementRecord> get() = settlements.filterNot { it.isDeleted }
}

data class Member(
    val id: MemberId,
    val displayName: String,
    val addedBy: DeviceId,
    val addedAt: Hlc,
)

/** One version of an expense: the original or an edit. */
data class ExpenseVersion(
    val eventId: EventId,
    val author: DeviceId,
    val hlc: Hlc,
    val details: ExpenseDetails,
)

data class ExpenseRecord(
    val id: ExpenseId,
    val current: ExpenseDetails,
    /** Each participant's share of [current]. */
    val owed: Map<MemberId, Long>,
    val isDeleted: Boolean,
    /** The version event an edit or delete should name as its base. */
    val headEventId: EventId,
    /** The delete event that a restore must name as its base, while deleted. */
    val deleteEventId: EventId?,
    /** Oldest first. */
    val versions: List<ExpenseVersion>,
) {
    val createdBy: DeviceId get() = versions.first().author
    val createdAt: Hlc get() = versions.first().hlc
}

data class SettlementRecord(
    val id: SettlementId,
    val settlement: Settlement,
    val recordEventId: EventId,
    val recordedBy: DeviceId,
    val recordedAt: Hlc,
    val isDeleted: Boolean,
)

/** One line of the group's visible history. */
data class HistoryEntry(
    val eventId: EventId,
    val author: DeviceId,
    val hlc: Hlc,
    val change: Change,
)

sealed interface Change {
    data class GroupCreated(val name: String, val creator: MemberId) : Change
    data class GroupRenamed(val from: String, val to: String) : Change
    data class MemberAdded(val member: MemberId, val displayName: String) : Change
    data class ExpenseAdded(val expenseId: ExpenseId, val details: ExpenseDetails) : Change
    data class ExpenseEdited(val expenseId: ExpenseId, val before: ExpenseDetails, val after: ExpenseDetails) : Change
    data class ExpenseDeleted(val expenseId: ExpenseId, val details: ExpenseDetails) : Change
    data class ExpenseRestored(val expenseId: ExpenseId, val details: ExpenseDetails) : Change
    data class SettlementRecorded(val settlementId: SettlementId, val settlement: Settlement) : Change
    data class SettlementDeleted(val settlementId: SettlementId, val settlement: Settlement) : Change

    /**
     * An event that was received and kept but had no effect. It's shown
     * openly instead of being silently dropped.
     */
    data class Rejected(val reason: RejectionReason) : Change
}

enum class RejectionReason {
    DUPLICATE_GROUP_CREATED,
    INVALID_NAME,
    DUPLICATE_MEMBER,
    DUPLICATE_EXPENSE,
    UNKNOWN_EXPENSE,
    INVALID_EXPENSE,
    ALREADY_DELETED,
    NOT_DELETED,
    STALE_BASE,
    DUPLICATE_SETTLEMENT,
    UNKNOWN_SETTLEMENT,
    INVALID_SETTLEMENT,
}
