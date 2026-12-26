package com.baraabar.data.repository

import com.baraabar.data.db.BaraabarDatabase
import com.baraabar.data.db.LocalMembershipEntity
import com.baraabar.data.db.StoredEvents
import com.baraabar.domain.event.EventPayload
import com.baraabar.domain.expense.ExpenseDetails
import com.baraabar.domain.expense.ExpenseValidation
import com.baraabar.domain.expense.ExpenseValidator
import com.baraabar.domain.expense.Settlement
import com.baraabar.domain.expense.SettlementValidator
import com.baraabar.domain.id.ExpenseId
import com.baraabar.domain.id.GroupId
import com.baraabar.domain.id.IdGenerator
import com.baraabar.domain.id.MemberId
import com.baraabar.domain.id.SettlementId
import com.baraabar.domain.money.CurrencySpec
import com.baraabar.domain.policy.NameRules
import com.baraabar.domain.policy.Policy
import com.baraabar.domain.projection.GroupProjector
import com.baraabar.domain.projection.GroupState
import com.baraabar.domain.time.Hlc
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map

/** One row of the groups list. */
data class GroupSummary(
    val groupId: GroupId,
    val name: String,
    val currency: CurrencySpec,
    val memberCount: Int,
    /** The member who uses this phone, or null if unknown. */
    val myMemberId: MemberId?,
    /** That member's net balance; positive means the group owes them. */
    val myBalanceMinor: Long?,
    val activeExpenseCount: Int,
    val latestActivity: Hlc,
)

/** A group's projected state, plus how many stored rows failed the integrity check. */
data class GroupSnapshot(val state: GroupState, val myMemberId: MemberId?, val corruptRows: Int)

/**
 * The app's entry point to groups, expenses and settlements.
 *
 * Reads are Flows of state **projected from the event log**, so the screens
 * update by themselves after a local change, and in Phase 2 after a sync. Writes
 * are commands: each is checked against the current state, then appended as
 * one immutable event through [LocalEventWriter].
 */
class GroupRepository(
    private val db: BaraabarDatabase,
    private val writer: LocalEventWriter,
    private val ids: IdGenerator,
    private val projectionDispatcher: CoroutineDispatcher = Dispatchers.Default,
) {

    // ---- Reads -----------------------------------------------------------------

    fun observeGroup(groupId: GroupId): Flow<GroupSnapshot?> =
        combine(db.events().observeGroup(groupId.hex), db.local().observeMemberships()) { rows, memberships ->
            val decoded = StoredEvents.decode(rows)
            GroupProjector.project(decoded.events)?.let { state ->
                val me = memberships.firstOrNull { it.groupId == groupId.hex }?.let { MemberId(it.memberId) }
                GroupSnapshot(state, me, decoded.corruptRows)
            }
        }.distinctUntilChanged().flowOn(projectionDispatcher)

    /** Every group, most recently active first. */
    fun observeGroups(): Flow<List<GroupSummary>> =
        combine(db.events().observeAll(), db.local().observeMemberships()) { rows, memberships ->
            val mine = memberships.associate { it.groupId to MemberId(it.memberId) }
            rows.groupBy { it.groupId }.values.mapNotNull { groupRows ->
                val state = GroupProjector.project(StoredEvents.decode(groupRows).events) ?: return@mapNotNull null
                val me = mine[state.groupId.hex]
                GroupSummary(
                    groupId = state.groupId,
                    name = state.name,
                    currency = state.currency,
                    memberCount = state.members.size,
                    myMemberId = me,
                    myBalanceMinor = me?.let { state.netBalances[it] },
                    activeExpenseCount = state.activeExpenses.size,
                    latestActivity = state.latestHlc,
                )
            }.sortedWith(compareByDescending<GroupSummary> { it.latestActivity }.thenBy { it.groupId })
        }.distinctUntilChanged().flowOn(projectionDispatcher)

    // ---- Commands -------------------------------------------------------------

    /** Creates a group with the phone's user as its first member. */
    suspend fun createGroup(
        name: String,
        myDisplayName: String,
        currency: CurrencySpec = Policy.defaultCurrency,
    ): CommandResult<GroupId> {
        val groupName = name.trim()
        val displayName = myDisplayName.trim()
        if (!NameRules.isValidGroupName(groupName) || !NameRules.isValidDisplayName(displayName)) {
            return CommandResult.Rejected(CommandError.InvalidName)
        }
        val groupId = ids.groupId()
        val me = ids.memberId()
        return writer.append(
            groupId,
            afterAppend = { db.local().upsertMembership(LocalMembershipEntity(groupId.hex, me.hex)) },
        ) { state ->
            if (state != null) {
                Decision.Reject(CommandError.GroupAlreadyExists)
            } else {
                Decision.Append(EventPayload.GroupCreated(groupName, currency, me, displayName), groupId)
            }
        }
    }

    suspend fun renameGroup(groupId: GroupId, newName: String): CommandResult<Unit> {
        val name = newName.trim()
        return writer.append(groupId) { state ->
            when {
                state == null -> Decision.Reject(CommandError.GroupNotFound)
                !NameRules.isValidGroupName(name) -> Decision.Reject(CommandError.InvalidName)
                else -> Decision.Append(EventPayload.GroupRenamed(name), Unit)
            }
        }
    }

    /**
     * Adds a member by name. In Phase 4 members join in person with a QR code
     * instead, and this event also carries their device key.
     */
    suspend fun addMember(groupId: GroupId, displayName: String): CommandResult<MemberId> {
        val name = displayName.trim()
        val member = ids.memberId()
        return writer.append(groupId) { state ->
            when {
                state == null -> Decision.Reject(CommandError.GroupNotFound)
                !NameRules.isValidDisplayName(name) -> Decision.Reject(CommandError.InvalidName)
                else -> Decision.Append(EventPayload.MemberAdded(member, name), member)
            }
        }
    }

    suspend fun addExpense(groupId: GroupId, details: ExpenseDetails): CommandResult<ExpenseId> {
        val expenseId = ids.expenseId()
        val clean = details.trimmed()
        return writer.append(groupId) { state ->
            if (state == null) return@append Decision.Reject(CommandError.GroupNotFound)
            validationError(state, expenseId, clean)
                ?: Decision.Append(EventPayload.ExpenseCreated(expenseId, clean), expenseId)
        }
    }

    suspend fun editExpense(groupId: GroupId, expenseId: ExpenseId, details: ExpenseDetails): CommandResult<Unit> {
        val clean = details.trimmed()
        return writer.append(groupId) { state ->
            if (state == null) return@append Decision.Reject(CommandError.GroupNotFound)
            val expense = state.expense(expenseId) ?: return@append Decision.Reject(CommandError.ExpenseNotFound)
            if (expense.isDeleted) return@append Decision.Reject(CommandError.ExpenseIsDeleted)
            validationError(state, expenseId, clean)
                ?: Decision.Append(EventPayload.ExpenseEdited(expenseId, expense.headEventId, clean), Unit)
        }
    }

    suspend fun deleteExpense(groupId: GroupId, expenseId: ExpenseId): CommandResult<Unit> =
        writer.append(groupId) { state ->
            if (state == null) return@append Decision.Reject(CommandError.GroupNotFound)
            val expense = state.expense(expenseId) ?: return@append Decision.Reject(CommandError.ExpenseNotFound)
            if (expense.isDeleted) return@append Decision.Reject(CommandError.AlreadyDeleted)
            Decision.Append(EventPayload.ExpenseDeleted(expenseId, expense.headEventId), Unit)
        }

    suspend fun restoreExpense(groupId: GroupId, expenseId: ExpenseId): CommandResult<Unit> =
        writer.append(groupId) { state ->
            if (state == null) return@append Decision.Reject(CommandError.GroupNotFound)
            val expense = state.expense(expenseId) ?: return@append Decision.Reject(CommandError.ExpenseNotFound)
            val deleteEvent = expense.deleteEventId ?: return@append Decision.Reject(CommandError.NotDeleted)
            Decision.Append(EventPayload.ExpenseRestored(expenseId, deleteEvent), Unit)
        }

    /** Records a full or partial payment made outside the app. */
    suspend fun recordSettlement(groupId: GroupId, settlement: Settlement): CommandResult<SettlementId> {
        val settlementId = ids.settlementId()
        val clean = settlement.copy(note = settlement.note.trim())
        return writer.append(groupId) { state ->
            if (state == null) return@append Decision.Reject(CommandError.GroupNotFound)
            val errors = SettlementValidator.validate(clean, state.members.map { it.id }.toSet())
            if (errors.isNotEmpty()) {
                Decision.Reject(CommandError.InvalidSettlement(errors))
            } else {
                Decision.Append(EventPayload.SettlementRecorded(settlementId, clean), settlementId)
            }
        }
    }

    suspend fun deleteSettlement(groupId: GroupId, settlementId: SettlementId): CommandResult<Unit> =
        writer.append(groupId) { state ->
            if (state == null) return@append Decision.Reject(CommandError.GroupNotFound)
            val record = state.settlement(settlementId) ?: return@append Decision.Reject(CommandError.SettlementNotFound)
            if (record.isDeleted) return@append Decision.Reject(CommandError.AlreadyDeleted)
            Decision.Append(EventPayload.SettlementDeleted(settlementId, record.recordEventId), Unit)
        }

    private fun validationError(state: GroupState, id: ExpenseId, details: ExpenseDetails): Decision.Reject? {
        val members = state.members.map { it.id }.toSet()
        return when (val v = ExpenseValidator.validate(id, details, members)) {
            is ExpenseValidation.Valid -> null
            is ExpenseValidation.Invalid -> Decision.Reject(CommandError.InvalidExpense(v.errors))
        }
    }

    private fun ExpenseDetails.trimmed() = copy(description = description.trim(), note = note.trim())
}
