package com.baraabar.data.repository

import com.baraabar.data.db.BaraabarDatabase
import com.baraabar.data.db.EventEntity
import com.baraabar.data.db.LocalMembershipEntity
import com.baraabar.data.db.StoredEvents
import com.baraabar.domain.event.EventPayload
import com.baraabar.domain.expense.ExpenseDetails
import com.baraabar.domain.expense.ExpenseValidation
import com.baraabar.domain.expense.ExpenseValidator
import com.baraabar.domain.expense.Settlement
import com.baraabar.domain.expense.SettlementValidator
import com.baraabar.domain.id.DeviceId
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
import com.baraabar.sync.log.Decision
import com.baraabar.sync.log.LocalDevice
import com.baraabar.sync.log.LocalEventWriter
import com.baraabar.sync.store.DecodedEvents
import com.baraabar.sync.store.StoredEventDecoder
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn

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
    /** Events in this group's log, from every device. */
    val eventCount: Int,
    val latestActivity: Hlc,
)

/** A group's projected state, plus how many stored rows failed the integrity check. */
data class GroupSnapshot(val state: GroupState, val myMemberId: MemberId?, val corruptRows: Int)

/** When a peer device last finished syncing this group, and whether it holds all our changes. */
data class PeerSyncStatus(val peer: DeviceId, val lastSyncedMs: Long, val hasAllMyChanges: Boolean)

/**
 * Sync status for the "balances may be outdated" warning.
 *
 * @property unsharedChanges this phone's own changes that no peer is known to
 *   hold yet. Counted from what each peer held at its last sync, so it can
 *   only overestimate, never underestimate.
 */
data class GroupSyncStatus(
    val peers: List<PeerSyncStatus>,
    val unsharedChanges: Long,
) {
    val lastSyncedMs: Long? get() = peers.maxOfOrNull { it.lastSyncedMs }
}

/**
 * The app's entry point to groups, expenses and settlements.
 *
 * Reads are Flows of state **projected from the event log**, so the screens
 * update by themselves after a local change or a sync: both write the same
 * `events` table that Room observes. Writes are commands: each is checked
 * against the current state, then appended as one immutable event through the
 * shared [LocalEventWriter].
 */
class GroupRepository(
    private val db: BaraabarDatabase,
    private val writer: LocalEventWriter,
    private val device: LocalDevice,
    private val ids: IdGenerator,
    private val projectionDispatcher: CoroutineDispatcher = Dispatchers.Default,
) {

    // ---- Reads -----------------------------------------------------------------

    fun observeGroup(groupId: GroupId): Flow<GroupSnapshot?> =
        combine(db.events().observeGroup(groupId.hex), db.local().observeMemberships()) { rows, memberships ->
            val decoded = decode(rows)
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
                val state = GroupProjector.project(decode(groupRows).events) ?: return@mapNotNull null
                val me = mine[state.groupId.hex]
                GroupSummary(
                    groupId = state.groupId,
                    name = state.name,
                    currency = state.currency,
                    memberCount = state.members.size,
                    myMemberId = me,
                    myBalanceMinor = me?.let { state.netBalances[it] },
                    activeExpenseCount = state.activeExpenses.size,
                    eventCount = state.eventCount,
                    latestActivity = state.latestHlc,
                )
            }.sortedWith(compareByDescending<GroupSummary> { it.latestActivity }.thenBy { it.groupId })
        }.distinctUntilChanged().flowOn(projectionDispatcher)

    fun observeSyncStatus(groupId: GroupId): Flow<GroupSyncStatus> = flow {
        val me = device.deviceId()
        val status = db.syncStatus()
        emitAll(
            combine(
                db.events().observeHeadSeq(groupId.hex, me.hex),
                status.observePeers(groupId.hex),
                status.observePeerHeadsFor(groupId.hex, me.hex),
            ) { myHead, peers, peerHeadsOfMe ->
                val mine = myHead ?: 0L
                val heldBy = peerHeadsOfMe.associate { it.peerDevice to it.seq }
                val bestShared = heldBy.values.maxOrNull() ?: 0L
                GroupSyncStatus(
                    peers = peers
                        .map { PeerSyncStatus(DeviceId(it.peerDevice), it.lastSyncedMs, (heldBy[it.peerDevice] ?: 0L) >= mine) }
                        .sortedByDescending { it.lastSyncedMs },
                    unsharedChanges = (mine - bestShared).coerceAtLeast(0),
                )
            },
        )
    }.distinctUntilChanged()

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
            if (state != null) reject(CommandError.GroupAlreadyExists)
            else write(EventPayload.GroupCreated(groupName, currency, me, displayName), groupId)
        }
    }

    /**
     * Records which member is the person using this phone, for a group that
     * arrived by sync. Local only; nothing is written to the group's log.
     * Phase 4's QR join sets it automatically.
     */
    suspend fun setMyMember(groupId: GroupId, memberId: MemberId): CommandResult<Unit> {
        val state = GroupProjector.project(decode(db.events().forGroup(groupId.hex)).events)
            ?: return CommandResult.Rejected(CommandError.GroupNotFound)
        if (state.members.none { it.id == memberId }) return CommandResult.Rejected(CommandError.MemberNotFound)
        db.local().upsertMembership(LocalMembershipEntity(groupId.hex, memberId.hex))
        return CommandResult.Ok(Unit)
    }

    suspend fun renameGroup(groupId: GroupId, newName: String): CommandResult<Unit> {
        val name = newName.trim()
        return writer.append(groupId) { state ->
            when {
                state == null -> reject(CommandError.GroupNotFound)
                !NameRules.isValidGroupName(name) -> reject(CommandError.InvalidName)
                else -> write(EventPayload.GroupRenamed(name), Unit)
            }
        }
    }

    /** Adds a member by name. Phase 4 replaces this with joining in person by QR code (assumption A21). */
    suspend fun addMember(groupId: GroupId, displayName: String): CommandResult<MemberId> {
        val name = displayName.trim()
        val member = ids.memberId()
        return writer.append(groupId) { state ->
            when {
                state == null -> reject(CommandError.GroupNotFound)
                !NameRules.isValidDisplayName(name) -> reject(CommandError.InvalidName)
                else -> write(EventPayload.MemberAdded(member, name), member)
            }
        }
    }

    suspend fun addExpense(groupId: GroupId, details: ExpenseDetails): CommandResult<ExpenseId> {
        val expenseId = ids.expenseId()
        val clean = details.trimmed()
        return writer.append(groupId) { state ->
            if (state == null) return@append reject(CommandError.GroupNotFound)
            validationError(state, expenseId, clean)
                ?: write(EventPayload.ExpenseCreated(expenseId, clean), expenseId)
        }
    }

    suspend fun editExpense(groupId: GroupId, expenseId: ExpenseId, details: ExpenseDetails): CommandResult<Unit> {
        val clean = details.trimmed()
        return writer.append(groupId) { state ->
            if (state == null) return@append reject(CommandError.GroupNotFound)
            val expense = state.expense(expenseId) ?: return@append reject(CommandError.ExpenseNotFound)
            if (expense.isDeleted) return@append reject(CommandError.ExpenseIsDeleted)
            validationError(state, expenseId, clean)
                ?: write(EventPayload.ExpenseEdited(expenseId, expense.headEventId, clean), Unit)
        }
    }

    suspend fun deleteExpense(groupId: GroupId, expenseId: ExpenseId): CommandResult<Unit> =
        writer.append(groupId) { state ->
            if (state == null) return@append reject(CommandError.GroupNotFound)
            val expense = state.expense(expenseId) ?: return@append reject(CommandError.ExpenseNotFound)
            if (expense.isDeleted) return@append reject(CommandError.AlreadyDeleted)
            write(EventPayload.ExpenseDeleted(expenseId, expense.headEventId), Unit)
        }

    /** Undoes the latest active delete. A concurrent second delete may still need restoring (A22). */
    suspend fun restoreExpense(groupId: GroupId, expenseId: ExpenseId): CommandResult<Unit> =
        writer.append(groupId) { state ->
            if (state == null) return@append reject(CommandError.GroupNotFound)
            val expense = state.expense(expenseId) ?: return@append reject(CommandError.ExpenseNotFound)
            val deleteEvent = expense.deleteEventId ?: return@append reject(CommandError.NotDeleted)
            write(EventPayload.ExpenseRestored(expenseId, deleteEvent), Unit)
        }

    /** Records a full or partial payment made outside the app. */
    suspend fun recordSettlement(groupId: GroupId, settlement: Settlement): CommandResult<SettlementId> {
        val settlementId = ids.settlementId()
        val clean = settlement.copy(note = settlement.note.trim())
        return writer.append(groupId) { state ->
            if (state == null) return@append reject(CommandError.GroupNotFound)
            val errors = SettlementValidator.validate(clean, state.members.map { it.id }.toSet())
            if (errors.isNotEmpty()) reject(CommandError.InvalidSettlement(errors))
            else write(EventPayload.SettlementRecorded(settlementId, clean), settlementId)
        }
    }

    suspend fun deleteSettlement(groupId: GroupId, settlementId: SettlementId): CommandResult<Unit> =
        writer.append(groupId) { state ->
            if (state == null) return@append reject(CommandError.GroupNotFound)
            val record = state.settlement(settlementId) ?: return@append reject(CommandError.SettlementNotFound)
            if (record.isDeleted) return@append reject(CommandError.AlreadyDeleted)
            write(EventPayload.SettlementDeleted(settlementId, record.recordEventId), Unit)
        }

    // ---- Helpers ----------------------------------------------------------------

    private fun decode(rows: List<EventEntity>): DecodedEvents {
        val stored = StoredEvents.fromEntities(rows)
        val decoded = StoredEventDecoder.decode(stored)
        return decoded.copy(corruptRows = rows.size - decoded.events.size)
    }

    private fun <T> write(payload: EventPayload, value: T): Decision<CommandResult<T>> =
        Decision.Append(payload, CommandResult.Ok(value))

    private fun reject(error: CommandError): Decision<CommandResult<Nothing>> =
        Decision.NoWrite(CommandResult.Rejected(error))

    private fun validationError(state: GroupState, id: ExpenseId, details: ExpenseDetails): Decision<CommandResult<Nothing>>? {
        val members = state.members.map { it.id }.toSet()
        return when (val v = ExpenseValidator.validate(id, details, members)) {
            is ExpenseValidation.Valid -> null
            is ExpenseValidation.Invalid -> reject(CommandError.InvalidExpense(v.errors))
        }
    }

    private fun ExpenseDetails.trimmed() = copy(description = description.trim(), note = note.trim())
}
