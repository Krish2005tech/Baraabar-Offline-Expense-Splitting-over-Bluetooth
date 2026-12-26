package com.baraabar.domain.projection

import com.baraabar.domain.balance.Balances
import com.baraabar.domain.balance.DebtSimplifier
import com.baraabar.domain.balance.ExpenseEffect
import com.baraabar.domain.event.Event
import com.baraabar.domain.event.EventPayload
import com.baraabar.domain.expense.ExpenseDetails
import com.baraabar.domain.expense.ExpenseValidation
import com.baraabar.domain.expense.ExpenseValidator
import com.baraabar.domain.expense.SettlementValidator
import com.baraabar.domain.id.EventId
import com.baraabar.domain.id.ExpenseId
import com.baraabar.domain.id.MemberId
import com.baraabar.domain.id.SettlementId
import com.baraabar.domain.policy.NameRules
import com.baraabar.domain.time.Hlc

/**
 * Derives [GroupState] from a group's events. It's a pure function, so:
 *
 *  - **Idempotent:** duplicate events (same [EventId]) are dropped first.
 *  - **Independent of arrival order:** events are sorted by [EVENT_ORDER], a
 *    total order every phone computes the same way, before anything is applied.
 *
 * So two phones that hold the same *set* of events always compute the same
 * state, whatever order the events arrived in.
 *
 * Phase 1 rules. Phase 2 adds conflict detection, and the rule that a delete
 * beats a concurrent edit, on top of the same ordering.
 *  - The first `GroupCreated` in order is the genesis; any later ones are rejected.
 *  - Members: the creator, plus every valid `MemberAdded`. Expenses are checked
 *    against this final member set (assumption A11), so validity doesn't depend on order.
 *  - Edits: the later event in [EVENT_ORDER] wins (assumption A5); every
 *    version is kept. Editing a deleted expense adds a version, but the expense
 *    stays deleted until it's explicitly restored.
 *  - Invalid events are kept and shown in history as [Change.Rejected]; they
 *    never affect balances.
 */
object GroupProjector {

    /** Total order: HLC, then author device, then seq, then event ID as a final tie-break. */
    val EVENT_ORDER: Comparator<Event> = compareBy<Event> { it.hlc }
        .thenBy { it.author }
        .thenBy { it.seq }
        .thenBy { it.id }

    fun project(events: Collection<Event>): GroupState? {
        val ordered = events.distinctBy { it.id }.sortedWith(EVENT_ORDER)
        val genesisEvent = ordered.firstOrNull { it.payload is EventPayload.GroupCreated } ?: return null
        val genesis = genesisEvent.payload as EventPayload.GroupCreated
        val groupEvents = ordered.filter { it.groupId == genesisEvent.groupId }

        val acceptedMemberAdds = acceptedMemberAdds(genesisEvent, genesis, groupEvents)
        val memberIds: Set<MemberId> = acceptedMemberAdds.values.map { it.id }.toSet()

        val initialName = if (NameRules.isValidGroupName(genesis.name)) genesis.name else "Untitled group"
        val builder = Builder(initialName, memberIds)
        for (event in groupEvents) {
            if (event.id == genesisEvent.id) {
                builder.record(event, Change.GroupCreated(initialName, genesis.creator))
                continue
            }
            when (val p = event.payload) {
                is EventPayload.GroupCreated -> builder.reject(event, RejectionReason.DUPLICATE_GROUP_CREATED)
                is EventPayload.GroupRenamed -> builder.rename(event, p)
                is EventPayload.MemberAdded -> {
                    val member = acceptedMemberAdds[event.id]
                    if (member != null) {
                        builder.record(event, Change.MemberAdded(member.id, member.displayName))
                    } else if (!NameRules.isValidDisplayName(p.displayName)) {
                        builder.reject(event, RejectionReason.INVALID_NAME)
                    } else {
                        builder.reject(event, RejectionReason.DUPLICATE_MEMBER)
                    }
                }
                is EventPayload.ExpenseCreated -> builder.createExpense(event, p)
                is EventPayload.ExpenseEdited -> builder.editExpense(event, p)
                is EventPayload.ExpenseDeleted -> builder.deleteExpense(event, p)
                is EventPayload.ExpenseRestored -> builder.restoreExpense(event, p)
                is EventPayload.SettlementRecorded -> builder.recordSettlement(event, p)
                is EventPayload.SettlementDeleted -> builder.deleteSettlement(event, p)
            }
        }

        val members = acceptedMemberAdds.values.sortedBy { it.id }
        val expenses = builder.expenses.values.map { it.toRecord() }.sortedWith(
            compareByDescending<ExpenseRecord> { it.current.date }
                .thenByDescending { it.createdAt }
                .thenBy { it.id },
        )
        val settlements = builder.settlements.values.sortedWith(
            compareByDescending<SettlementRecord> { it.settlement.date }
                .thenByDescending { it.recordedAt }
                .thenBy { it.id },
        )

        val effects = expenses.filterNot { it.isDeleted }.map { ExpenseEffect(it.current.payers, it.owed) }
        val activeSettlements = settlements.filterNot { it.isDeleted }.map { it.settlement }
        val net = Balances.net(memberIds, effects, activeSettlements)

        return GroupState(
            groupId = genesisEvent.groupId,
            name = builder.name,
            currency = genesis.currency,
            createdBy = genesis.creator,
            members = members,
            expenses = expenses,
            settlements = settlements,
            history = builder.history.asReversed().toList(),
            netBalances = net,
            pairwiseDebts = Balances.pairwise(effects, activeSettlements),
            simplifiedDebts = DebtSimplifier.simplify(net),
            eventCount = groupEvents.size,
            latestHlc = groupEvents.lastOrNull()?.hlc ?: Hlc.ZERO,
        )
    }

    /**
     * Returns the accepted `MemberAdded` events by event ID. The genesis
     * counts as adding the creator. For each member ID, only the first valid
     * add in order counts.
     */
    private fun acceptedMemberAdds(
        genesisEvent: Event,
        genesis: EventPayload.GroupCreated,
        groupEvents: List<Event>,
    ): Map<EventId, Member> {
        val result = LinkedHashMap<EventId, Member>()
        val seen = HashSet<MemberId>()
        if (NameRules.isValidDisplayName(genesis.creatorName)) {
            result[genesisEvent.id] = Member(genesis.creator, genesis.creatorName, genesisEvent.author, genesisEvent.hlc)
        } else {
            // A genesis with an invalid creator name still names the creator;
            // fall back to a neutral label so the group stays usable.
            result[genesisEvent.id] = Member(genesis.creator, "Member", genesisEvent.author, genesisEvent.hlc)
        }
        seen += genesis.creator
        for (event in groupEvents) {
            val p = event.payload as? EventPayload.MemberAdded ?: continue
            if (!NameRules.isValidDisplayName(p.displayName)) continue
            if (!seen.add(p.member)) continue
            result[event.id] = Member(p.member, p.displayName, event.author, event.hlc)
        }
        return result
    }

    private class ExpenseBuilder(
        val id: ExpenseId,
        var current: ExpenseDetails,
        var owed: Map<MemberId, Long>,
        var head: EventId,
        val versions: MutableList<ExpenseVersion>,
    ) {
        var deleteEventId: EventId? = null

        fun toRecord() = ExpenseRecord(
            id = id,
            current = current,
            owed = owed,
            isDeleted = deleteEventId != null,
            headEventId = head,
            deleteEventId = deleteEventId,
            versions = versions.toList(),
        )
    }

    private class Builder(var name: String, private val members: Set<MemberId>) {
        val expenses = LinkedHashMap<ExpenseId, ExpenseBuilder>()
        val settlements = LinkedHashMap<SettlementId, SettlementRecord>()
        val history = mutableListOf<HistoryEntry>()

        fun record(event: Event, change: Change) {
            history += HistoryEntry(event.id, event.author, event.hlc, change)
        }

        fun reject(event: Event, reason: RejectionReason) = record(event, Change.Rejected(reason))

        fun rename(event: Event, p: EventPayload.GroupRenamed) {
            if (!NameRules.isValidGroupName(p.name)) return reject(event, RejectionReason.INVALID_NAME)
            record(event, Change.GroupRenamed(from = name, to = p.name))
            name = p.name
        }

        fun createExpense(event: Event, p: EventPayload.ExpenseCreated) {
            if (p.expenseId in expenses) return reject(event, RejectionReason.DUPLICATE_EXPENSE)
            val valid = ExpenseValidator.validate(p.expenseId, p.details, members) as? ExpenseValidation.Valid
                ?: return reject(event, RejectionReason.INVALID_EXPENSE)
            expenses[p.expenseId] = ExpenseBuilder(
                id = p.expenseId,
                current = p.details,
                owed = valid.owed,
                head = event.id,
                versions = mutableListOf(ExpenseVersion(event.id, event.author, event.hlc, p.details)),
            )
            record(event, Change.ExpenseAdded(p.expenseId, p.details))
        }

        fun editExpense(event: Event, p: EventPayload.ExpenseEdited) {
            val expense = expenses[p.expenseId] ?: return reject(event, RejectionReason.UNKNOWN_EXPENSE)
            val valid = ExpenseValidator.validate(p.expenseId, p.details, members) as? ExpenseValidation.Valid
                ?: return reject(event, RejectionReason.INVALID_EXPENSE)
            val before = expense.current
            expense.current = p.details
            expense.owed = valid.owed
            expense.head = event.id
            expense.versions += ExpenseVersion(event.id, event.author, event.hlc, p.details)
            record(event, Change.ExpenseEdited(p.expenseId, before, p.details))
        }

        fun deleteExpense(event: Event, p: EventPayload.ExpenseDeleted) {
            val expense = expenses[p.expenseId] ?: return reject(event, RejectionReason.UNKNOWN_EXPENSE)
            if (expense.deleteEventId != null) return reject(event, RejectionReason.ALREADY_DELETED)
            expense.deleteEventId = event.id
            record(event, Change.ExpenseDeleted(p.expenseId, expense.current))
        }

        fun restoreExpense(event: Event, p: EventPayload.ExpenseRestored) {
            val expense = expenses[p.expenseId] ?: return reject(event, RejectionReason.UNKNOWN_EXPENSE)
            val activeDelete = expense.deleteEventId ?: return reject(event, RejectionReason.NOT_DELETED)
            if (p.base != activeDelete) return reject(event, RejectionReason.STALE_BASE)
            expense.deleteEventId = null
            record(event, Change.ExpenseRestored(p.expenseId, expense.current))
        }

        fun recordSettlement(event: Event, p: EventPayload.SettlementRecorded) {
            if (p.settlementId in settlements) return reject(event, RejectionReason.DUPLICATE_SETTLEMENT)
            if (SettlementValidator.validate(p.settlement, members).isNotEmpty()) {
                return reject(event, RejectionReason.INVALID_SETTLEMENT)
            }
            settlements[p.settlementId] = SettlementRecord(
                id = p.settlementId,
                settlement = p.settlement,
                recordEventId = event.id,
                recordedBy = event.author,
                recordedAt = event.hlc,
                isDeleted = false,
            )
            record(event, Change.SettlementRecorded(p.settlementId, p.settlement))
        }

        fun deleteSettlement(event: Event, p: EventPayload.SettlementDeleted) {
            val s = settlements[p.settlementId] ?: return reject(event, RejectionReason.UNKNOWN_SETTLEMENT)
            if (s.isDeleted) return reject(event, RejectionReason.ALREADY_DELETED)
            if (p.base != s.recordEventId) return reject(event, RejectionReason.STALE_BASE)
            settlements[p.settlementId] = s.copy(isDeleted = true)
            record(event, Change.SettlementDeleted(p.settlementId, s.settlement))
        }
    }
}
