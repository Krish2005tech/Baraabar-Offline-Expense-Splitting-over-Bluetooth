package com.baraabar.domain.projection

import com.baraabar.domain.balance.Debt
import com.baraabar.domain.expense.ExpenseDetails
import com.baraabar.domain.expense.Settlement
import com.baraabar.domain.id.Blob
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
    /** Sorted by member ID. Includes members who left or were removed (flagged), since balances keep them. */
    val members: List<Member>,
    /** Every device that ever belonged to the group, sorted by device ID. */
    val devices: List<DeviceRecord>,
    /** The newest group-secret epoch (0 until the first rotation). */
    val secretEpoch: Int,
    /** Accepted commitments to each epoch's secret, which a received secret must match. */
    val secretCommitments: Map<Int, Blob>,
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
    /**
     * Devices proven to have signed two different events with one seq, and that
     * seq. Their events from it on are left out (see [GroupProjector.project]).
     */
    val forks: Map<DeviceId, Long> = emptyMap(),
) {
    fun member(id: MemberId): Member? = members.firstOrNull { it.id == id }
    fun device(id: DeviceId): DeviceRecord? = devices.firstOrNull { it.id == id }
    val activeMembers: List<Member> get() = members.filter { it.isActive }

    /** A device that may still write events and receive the group secret. */
    fun isActiveDevice(id: DeviceId): Boolean = device(id)?.isActive == true

    /** The member a device belongs to, if it's known. */
    fun memberOf(device: DeviceId): Member? = device(device)?.let { member(it.member) }
    fun devicesOf(member: MemberId): List<DeviceRecord> = devices.filter { it.member == member }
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
    /** False once the member left or was removed; they keep their balance. */
    val isActive: Boolean = true,
)

/**
 * A device and its public key, as introduced by `GroupCreated`,
 * `MemberAdded` or `DeviceLinked`.
 *
 * @property cutoff set when the device was revoked or its member removed:
 *   its events with a higher seq are ignored
 */
data class DeviceRecord(
    val id: DeviceId,
    val member: MemberId,
    val publicKey: Blob,
    val addedBy: DeviceId,
    val cutoff: Long? = null,
) {
    val isActive: Boolean get() = cutoff == null
}

/** One version of an expense: the original or an edit. */
data class ExpenseVersion(
    val eventId: EventId,
    val author: DeviceId,
    val hlc: Hlc,
    val details: ExpenseDetails,
)

data class ExpenseRecord(
    val id: ExpenseId,
    /** The winning version: the last one in the total order (assumption A5). */
    val current: ExpenseDetails,
    /** Each participant's share of [current]. */
    val owed: Map<MemberId, Long>,
    /** The version event an edit or delete should name as its base. */
    val headEventId: EventId,
    /**
     * Delete events not yet undone by a restore. The expense is deleted while
     * any remain. A concurrent edit can't clear them; only an explicit restore
     * naming one of them can (assumption A22).
     */
    val activeDeleteEventIds: List<EventId>,
    /** Oldest first, including versions that lost a conflict. */
    val versions: List<ExpenseVersion>,
    /** Concurrent edits, each with the version that won. */
    val conflicts: List<EditConflict>,
) {
    val isDeleted: Boolean get() = activeDeleteEventIds.isNotEmpty()

    /** The delete a restore command should name: the latest one that's still active. */
    val deleteEventId: EventId? get() = activeDeleteEventIds.lastOrNull()
    val hasConflict: Boolean get() = conflicts.isNotEmpty()
    val createdBy: DeviceId get() = versions.first().author
    val createdAt: Hlc get() = versions.first().hlc
}

/**
 * Two edits of the same version were made without either device seeing the
 * other. [winner] is later in the total order (HLC, then device ID). [loser]
 * stays in [ExpenseRecord.versions] and the history.
 */
data class EditConflict(val winner: EventId, val loser: EventId)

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
    /** @property rejoined the member had left or been removed before */
    data class MemberAdded(val member: MemberId, val displayName: String, val rejoined: Boolean = false) : Change

    /** @property left the member's own device wrote it */
    data class MemberRemoved(val member: MemberId, val displayName: String, val left: Boolean) : Change
    data class DeviceLinked(val member: MemberId, val device: DeviceId) : Change
    data class DeviceRevoked(val member: MemberId, val device: DeviceId) : Change
    data class SecretRotated(val epoch: Int) : Change
    data class ExpenseAdded(val expenseId: ExpenseId, val details: ExpenseDetails) : Change
    /**
     * @property replacedConcurrentEdit set when this edit beat a concurrent
     *   edit (shown as a conflict); holds the losing version's event
     * @property whileDeleted the edit was made concurrently with a delete. It's
     *   kept as a version, but the expense stays deleted until restored.
     */
    data class ExpenseEdited(
        val expenseId: ExpenseId,
        val before: ExpenseDetails,
        val after: ExpenseDetails,
        val replacedConcurrentEdit: EventId? = null,
        val whileDeleted: Boolean = false,
    ) : Change

    /** @property concurrentEdit the person deleting hadn't seen the latest edit. The delete still wins. */
    data class ExpenseDeleted(
        val expenseId: ExpenseId,
        val details: ExpenseDetails,
        val concurrentEdit: Boolean = false,
    ) : Change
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

    /** The author device was never introduced by a membership event. */
    UNKNOWN_AUTHOR,

    /** The author was removed or revoked, and this event is after its cutoff. */
    AUTHOR_REMOVED,
    UNKNOWN_MEMBER,

    /** Linking a device to, or removing, a member who already left. */
    MEMBER_INACTIVE,

    /** The device already belongs to the group. */
    DEVICE_IN_USE,
    UNKNOWN_DEVICE,

    /** A removal's cutoffs name devices that aren't the member's. */
    BAD_CUTOFFS,

    /** A rotation that isn't to the next epoch, for example a concurrent one that lost. */
    STALE_EPOCH,
}
