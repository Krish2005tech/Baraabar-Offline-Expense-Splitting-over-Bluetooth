package com.baraabar.data.repository

import com.baraabar.crypto.GroupKeys
import com.baraabar.data.db.BaraabarDatabase
import com.baraabar.data.db.EventEntity
import com.baraabar.data.db.StoredEvents
import com.baraabar.domain.event.EventPayload
import com.baraabar.domain.expense.ExpenseDetails
import com.baraabar.domain.expense.ExpenseValidation
import com.baraabar.domain.expense.ExpenseValidator
import com.baraabar.domain.expense.Settlement
import com.baraabar.domain.expense.SettlementValidator
import com.baraabar.domain.id.Blob
import com.baraabar.domain.id.DeviceId
import com.baraabar.domain.id.ExpenseId
import com.baraabar.domain.id.GroupId
import com.baraabar.domain.id.IdGenerator
import com.baraabar.domain.id.KeyIds
import com.baraabar.domain.id.MemberId
import com.baraabar.domain.id.SHORT_ID_BYTES
import com.baraabar.domain.id.SettlementId
import com.baraabar.domain.money.CurrencySpec
import com.baraabar.domain.policy.NameRules
import com.baraabar.domain.policy.Policy
import com.baraabar.domain.projection.GroupProjector
import com.baraabar.domain.projection.GroupState
import com.baraabar.domain.time.Hlc
import com.baraabar.sync.keys.GroupKeyring
import com.baraabar.sync.keys.Invite
import com.baraabar.sync.keys.InviteCodec
import com.baraabar.sync.keys.IssuedInvite
import com.baraabar.sync.keys.PendingJoin
import com.baraabar.sync.log.Decision
import com.baraabar.sync.log.LocalEventWriter
import com.baraabar.sync.log.LocalIdentity
import com.baraabar.sync.log.deviceId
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
import kotlinx.coroutines.flow.map
import java.security.SecureRandom

/** One row of the groups list. */
data class GroupSummary(
    val groupId: GroupId,
    val name: String,
    val currency: CurrencySpec,
    val memberCount: Int,
    /** The member who uses this phone: the one this device belongs to, if it's an active device. */
    val myMemberId: MemberId?,
    /** That member's net balance; positive means the group owes them. */
    val myBalanceMinor: Long?,
    val activeExpenseCount: Int,
    /** Events in this group's log, from every device. */
    val eventCount: Int,
    val latestActivity: Hlc,
)

/**
 * A group's projected state, plus how many stored rows failed the integrity check.
 *
 * @property myMemberId the member this device belongs to, or null if this
 *   device was removed or never joined. Devices proven to have forked their
 *   history are in [GroupState.forks].
 */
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

/** An invite to show as a QR code, and until when it can be used. */
data class InviteTicket(val invite: Invite, val text: String, val expiresAtMs: Long)

/**
 * The app's entry point to groups, membership, expenses and settlements.
 *
 * Reads are Flows of state **projected from the event log**, so the screens
 * update by themselves after a local change or a sync: both write the same
 * `events` table that Room observes. Writes are commands: each is checked
 * against the current state, then appended as one immutable, signed event
 * through the shared [LocalEventWriter].
 */
class GroupRepository(
    private val db: BaraabarDatabase,
    private val writer: LocalEventWriter,
    private val identity: LocalIdentity,
    private val keyring: GroupKeyring,
    private val ids: IdGenerator,
    private val wallClock: () -> Long,
    private val projectionDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val random: SecureRandom = SecureRandom(),
) {

    // ---- Reads -----------------------------------------------------------------

    fun observeGroup(groupId: GroupId): Flow<GroupSnapshot?> = flow {
        val me = identity.deviceId()
        emitAll(
            combine(db.events().observeGroup(groupId.hex), db.events().observeProofs(groupId.hex)) { rows, proofs ->
                val decoded = decode(rows)
                val forks = proofs.groupBy { DeviceId(it.author) }.mapValues { (_, p) -> p.minOf { it.seq } }
                GroupProjector.project(decoded.events, forks)?.let { state ->
                    GroupSnapshot(state, myMember(state, me), decoded.corruptRows)
                }
            },
        )
    }.distinctUntilChanged().flowOn(projectionDispatcher)

    /** Every group, most recently active first. */
    fun observeGroups(): Flow<List<GroupSummary>> = flow {
        val me = identity.deviceId()
        emitAll(
            combine(db.events().observeAll(), db.events().observeForks()) { rows, forkRows ->
                val forks = forkRows.groupBy({ it.groupId }, { DeviceId(it.author) to it.seq }).mapValues { it.value.toMap() }
                rows.groupBy { it.groupId }.values.mapNotNull { groupRows ->
                    val state = GroupProjector.project(decode(groupRows).events, forks[groupRows.first().groupId].orEmpty())
                        ?: return@mapNotNull null
                    val mine = myMember(state, me)
                    GroupSummary(
                        groupId = state.groupId,
                        name = state.name,
                        currency = state.currency,
                        memberCount = state.activeMembers.size,
                        myMemberId = mine,
                        myBalanceMinor = mine?.let { state.netBalances[it] },
                        activeExpenseCount = state.activeExpenses.size,
                        eventCount = state.eventCount,
                        latestActivity = state.latestHlc,
                    )
                }.sortedWith(compareByDescending<GroupSummary> { it.latestActivity }.thenBy { it.groupId })
            },
        )
    }.distinctUntilChanged().flowOn(projectionDispatcher)

    fun observeSyncStatus(groupId: GroupId): Flow<GroupSyncStatus> = flow {
        val me = identity.deviceId()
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

    /** Invites this phone has scanned that haven't completed yet. */
    suspend fun pendingJoins(): List<PendingJoin> = keyring.pendingJoins()

    // ---- Groups and membership --------------------------------------------------

    /**
     * Creates a group with the phone's user as its first member. The group ID
     * is derived from this device's key and a random nonce, and a fresh
     * epoch-0 secret is kept in the keyring; only its commitment is logged.
     */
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
        val key = identity.signer().publicKey
        val nonce = ByteArray(SHORT_ID_BYTES).also(random::nextBytes)
        val groupId = KeyIds.groupId(key, nonce)
        val secret = Blob.of(GroupKeys.newSecret(random))
        val me = ids.memberId()
        val genesis = EventPayload.GroupCreated(
            groupName, currency, me, displayName, Blob.of(key), Blob.of(nonce), Blob.of(GroupKeys.commitment(secret.toBytes())),
        )
        return writer.append(groupId, afterAppend = { keyring.addSecret(groupId, 0, secret) }) { state ->
            if (state != null) reject(CommandError.GroupAlreadyExists) else write(genesis, groupId)
        }
    }

    suspend fun renameGroup(groupId: GroupId, newName: String): CommandResult<Unit> {
        val name = newName.trim()
        val me = identity.deviceId()
        return writer.append(groupId) { state ->
            when {
                state == null -> reject(CommandError.GroupNotFound)
                !state.isActiveDevice(me) -> reject(CommandError.NotAMember)
                !NameRules.isValidGroupName(name) -> reject(CommandError.InvalidName)
                else -> write(EventPayload.GroupRenamed(name), Unit)
            }
        }
    }

    /**
     * Adds someone by name, without a phone: they can take part in expenses
     * right away, and later join with their own phone as this member by an
     * invite made with [createInvite] (assumption A31).
     */
    suspend fun addMember(groupId: GroupId, displayName: String): CommandResult<MemberId> {
        val name = displayName.trim()
        val member = ids.memberId()
        val me = identity.deviceId()
        return writer.append(groupId) { state ->
            when {
                state == null -> reject(CommandError.GroupNotFound)
                !state.isActiveDevice(me) -> reject(CommandError.NotAMember)
                !NameRules.isValidDisplayName(name) -> reject(CommandError.InvalidName)
                else -> write(EventPayload.MemberAdded(member, name), member)
            }
        }
    }

    /**
     * Makes a single-use invite, valid for [INVITE_VALID_MS] (assumption A35).
     * With [forMember], the joining phone becomes that existing member's
     * device: someone added by name, a second phone, or a restored phone.
     * Otherwise the joiner becomes a new member under the name they enter.
     */
    suspend fun createInvite(groupId: GroupId, forMember: MemberId? = null): CommandResult<InviteTicket> {
        val me = identity.deviceId()
        val state = projectGroup(groupId) ?: return CommandResult.Rejected(CommandError.GroupNotFound)
        if (!state.isActiveDevice(me)) return CommandResult.Rejected(CommandError.NotAMember)
        if (forMember != null && state.member(forMember)?.isActive != true) return CommandResult.Rejected(CommandError.MemberNotFound)
        val (epoch, secret) = keyring.secrets()[groupId]?.maxByOrNull { it.key }
            ?: return CommandResult.Rejected(CommandError.NotAMember)
        val invite = Invite(groupId, secret, epoch, me, Blob.of(ByteArray(Invite.INVITE_ID_BYTES).also(random::nextBytes)), forMember)
        val expires = wallClock() + INVITE_VALID_MS
        keyring.issue(IssuedInvite(invite, expires))
        return CommandResult.Ok(InviteTicket(invite, InviteCodec.encode(invite), expires))
    }

    /**
     * Accepts scanned or pasted invite text. Nothing is written yet: the join
     * completes in the next sync with the inviting phone, which adds this
     * device to the group.
     */
    suspend fun acceptInvite(text: String, myDisplayName: String): CommandResult<Invite> {
        val invite = when (val parsed = InviteCodec.decode(text)) {
            is InviteCodec.Result.Invalid -> return CommandResult.Rejected(CommandError.InvalidInvite(parsed.reason))
            is InviteCodec.Result.Ok -> parsed.invite
        }
        val name = myDisplayName.trim()
        if (invite.member == null && !NameRules.isValidDisplayName(name)) return CommandResult.Rejected(CommandError.InvalidName)
        val me = identity.deviceId()
        if (invite.inviter == me) return CommandResult.Rejected(CommandError.InvalidInvite("This is your own invite"))
        if (projectGroup(invite.groupId)?.isActiveDevice(me) == true) return CommandResult.Rejected(CommandError.AlreadyMember)
        keyring.addPendingJoin(PendingJoin(invite, name))
        return CommandResult.Ok(invite)
    }

    suspend fun cancelJoin(groupId: GroupId) = keyring.removePendingJoin(groupId)

    /**
     * Leaves the group. The balance stays in the group; with a non-zero
     * balance the call is refused unless [evenIfUnsettled], so the screen can
     * warn first. Other members see "left" in the history.
     */
    suspend fun leaveGroup(groupId: GroupId, evenIfUnsettled: Boolean = false): CommandResult<Unit> {
        val me = identity.deviceId()
        return writer.appendSeeing(groupId) { state, heads ->
            if (state == null) return@appendSeeing reject(CommandError.GroupNotFound)
            val member = myMember(state, me) ?: return@appendSeeing reject(CommandError.NotAMember)
            unsettled(state, member, evenIfUnsettled) ?: write(removal(state, member, heads), Unit)
        }
    }

    /**
     * Removes another member and then rotates the group secret, so the removed
     * person's phone can no longer find or sync with the group. Their balance
     * stays; with a non-zero balance the call is refused unless [evenIfUnsettled].
     */
    suspend fun removeMember(groupId: GroupId, member: MemberId, evenIfUnsettled: Boolean = false): CommandResult<Unit> {
        val me = identity.deviceId()
        val removed: CommandResult<Unit> = writer.appendSeeing(groupId) { state, heads ->
            when {
                state == null -> reject(CommandError.GroupNotFound)
                !state.isActiveDevice(me) -> reject(CommandError.NotAMember)
                state.member(member)?.isActive != true -> reject(CommandError.MemberNotFound)
                myMember(state, me) == member -> reject(CommandError.UseLeaveInstead)
                else -> unsettled(state, member, evenIfUnsettled) ?: write(removal(state, member, heads), Unit)
            }
        }
        if (removed is CommandResult.Rejected) return removed
        return when (val rotated = rotateSecret(groupId)) {
            is CommandResult.Ok -> CommandResult.Ok(Unit)
            is CommandResult.Rejected -> rotated
        }
    }

    /** Starts a new secret epoch. Active members receive the secret when they next sync with any member who has it. */
    suspend fun rotateSecret(groupId: GroupId): CommandResult<Int> {
        val me = identity.deviceId()
        val secret = Blob.of(GroupKeys.newSecret(random))
        var epoch = -1
        return writer.append(groupId, afterAppend = { keyring.addSecret(groupId, epoch, secret) }) { state ->
            when {
                state == null -> reject(CommandError.GroupNotFound)
                !state.isActiveDevice(me) -> reject(CommandError.NotAMember)
                else -> {
                    epoch = state.secretEpoch + 1
                    write(EventPayload.SecretRotated(epoch, Blob.of(GroupKeys.commitment(secret.toBytes()))), epoch)
                }
            }
        }
    }

    // ---- Expenses and settlements ----------------------------------------------

    suspend fun addExpense(groupId: GroupId, details: ExpenseDetails): CommandResult<ExpenseId> {
        val expenseId = ids.expenseId()
        val clean = details.trimmed()
        val me = identity.deviceId()
        return writer.append(groupId) { state ->
            if (state == null) return@append reject(CommandError.GroupNotFound)
            if (!state.isActiveDevice(me)) return@append reject(CommandError.NotAMember)
            validationError(state, expenseId, clean)
                ?: write(EventPayload.ExpenseCreated(expenseId, clean), expenseId)
        }
    }

    suspend fun editExpense(groupId: GroupId, expenseId: ExpenseId, details: ExpenseDetails): CommandResult<Unit> {
        val clean = details.trimmed()
        val me = identity.deviceId()
        return writer.append(groupId) { state ->
            if (state == null) return@append reject(CommandError.GroupNotFound)
            if (!state.isActiveDevice(me)) return@append reject(CommandError.NotAMember)
            val expense = state.expense(expenseId) ?: return@append reject(CommandError.ExpenseNotFound)
            if (expense.isDeleted) return@append reject(CommandError.ExpenseIsDeleted)
            validationError(state, expenseId, clean)
                ?: write(EventPayload.ExpenseEdited(expenseId, expense.headEventId, clean), Unit)
        }
    }

    suspend fun deleteExpense(groupId: GroupId, expenseId: ExpenseId): CommandResult<Unit> {
        val me = identity.deviceId()
        return writer.append(groupId) { state ->
            if (state == null) return@append reject(CommandError.GroupNotFound)
            if (!state.isActiveDevice(me)) return@append reject(CommandError.NotAMember)
            val expense = state.expense(expenseId) ?: return@append reject(CommandError.ExpenseNotFound)
            if (expense.isDeleted) return@append reject(CommandError.AlreadyDeleted)
            write(EventPayload.ExpenseDeleted(expenseId, expense.headEventId), Unit)
        }
    }

    /** Undoes the latest active delete. A concurrent second delete may still need restoring (A22). */
    suspend fun restoreExpense(groupId: GroupId, expenseId: ExpenseId): CommandResult<Unit> {
        val me = identity.deviceId()
        return writer.append(groupId) { state ->
            if (state == null) return@append reject(CommandError.GroupNotFound)
            if (!state.isActiveDevice(me)) return@append reject(CommandError.NotAMember)
            val expense = state.expense(expenseId) ?: return@append reject(CommandError.ExpenseNotFound)
            val deleteEvent = expense.deleteEventId ?: return@append reject(CommandError.NotDeleted)
            write(EventPayload.ExpenseRestored(expenseId, deleteEvent), Unit)
        }
    }

    /** Records a full or partial payment made outside the app. */
    suspend fun recordSettlement(groupId: GroupId, settlement: Settlement): CommandResult<SettlementId> {
        val settlementId = ids.settlementId()
        val clean = settlement.copy(note = settlement.note.trim())
        val me = identity.deviceId()
        return writer.append(groupId) { state ->
            if (state == null) return@append reject(CommandError.GroupNotFound)
            if (!state.isActiveDevice(me)) return@append reject(CommandError.NotAMember)
            val errors = SettlementValidator.validate(clean, state.members.map { it.id }.toSet())
            if (errors.isNotEmpty()) reject(CommandError.InvalidSettlement(errors))
            else write(EventPayload.SettlementRecorded(settlementId, clean), settlementId)
        }
    }

    suspend fun deleteSettlement(groupId: GroupId, settlementId: SettlementId): CommandResult<Unit> {
        val me = identity.deviceId()
        return writer.append(groupId) { state ->
            if (state == null) return@append reject(CommandError.GroupNotFound)
            if (!state.isActiveDevice(me)) return@append reject(CommandError.NotAMember)
            val record = state.settlement(settlementId) ?: return@append reject(CommandError.SettlementNotFound)
            if (record.isDeleted) return@append reject(CommandError.AlreadyDeleted)
            write(EventPayload.SettlementDeleted(settlementId, record.recordEventId), Unit)
        }
    }

    // ---- Helpers ----------------------------------------------------------------

    private fun myMember(state: GroupState, me: DeviceId): MemberId? =
        state.device(me)?.takeIf { it.isActive }?.member

    private suspend fun projectGroup(groupId: GroupId): GroupState? {
        val forks = db.events().proofs(groupId.hex).groupBy { DeviceId(it.author) }.mapValues { (_, p) -> p.minOf { it.seq } }
        return GroupProjector.project(decode(db.events().forGroup(groupId.hex)).events, forks)
    }

    /** Cutoffs: for each of the member's active devices, what this phone holds from it. */
    private fun removal(state: GroupState, member: MemberId, heads: Map<DeviceId, Long>) = EventPayload.MemberRemoved(
        member,
        state.devicesOf(member).filter { it.isActive }.associate { it.id to (heads[it.id] ?: 0L) },
    )

    private fun unsettled(state: GroupState, member: MemberId, evenIfUnsettled: Boolean): Decision<CommandResult<Nothing>>? {
        val balance = state.netBalances[member] ?: 0L
        return if (balance != 0L && !evenIfUnsettled) reject(CommandError.BalanceNotSettled(balance)) else null
    }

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

    companion object {
        /** How long an invite can be used after it's shown (assumption A35). */
        const val INVITE_VALID_MS = 15 * 60_000L
    }
}
