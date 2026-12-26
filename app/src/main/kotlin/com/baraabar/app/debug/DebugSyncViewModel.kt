package com.baraabar.app.debug

import android.app.Application
import android.os.SystemClock
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.baraabar.app.AppContainer
import com.baraabar.ble.BleEnvironment
import com.baraabar.ble.BleReadiness
import com.baraabar.ble.BleTransportStatus
import com.baraabar.data.repository.CommandError
import com.baraabar.data.repository.CommandResult
import com.baraabar.data.repository.InviteTicket
import com.baraabar.data.repository.GroupSummary
import com.baraabar.data.repository.GroupSyncStatus
import com.baraabar.domain.expense.Category
import com.baraabar.domain.expense.ExpenseDetails
import com.baraabar.domain.id.GroupId
import com.baraabar.domain.id.MemberId
import com.baraabar.domain.id.DeviceId
import com.baraabar.domain.money.AmountFormatter
import com.baraabar.domain.projection.DeviceRecord
import com.baraabar.domain.projection.Member
import com.baraabar.domain.split.SplitSpec
import com.baraabar.sync.coordinator.CoordinatorState
import com.baraabar.sync.keys.PendingJoin
import com.baraabar.sync.log.deviceId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.time.LocalDate
import kotlin.random.Random

data class GroupDebug(
    val summary: GroupSummary,
    val members: List<Member>,
    val devices: List<DeviceRecord>,
    val myMemberId: MemberId?,
    val sync: GroupSyncStatus,
    /** Devices proven to have forked their history; their later events are ignored. */
    val equivocators: Set<DeviceId>,
    val secretEpoch: Int,
)

/** A command that needs a second "yes", such as removing someone who still owes money. */
data class Confirmation(val question: String, val confirmLabel: String, val action: () -> Unit)

data class DebugUiState(
    val readiness: BleReadiness,
    /** What the user switched on; the engine runs only while Bluetooth is also ready. */
    val engineWanted: Boolean = false,
    val deviceId: String = "",
    val coordinator: CoordinatorState = CoordinatorState(),
    val radio: BleTransportStatus = BleTransportStatus(),
    val groups: List<GroupDebug> = emptyList(),
    /** Invites scanned on this phone, waiting for a sync with the inviter. */
    val pendingJoins: List<PendingJoin> = emptyList(),
    /** The invite currently shown as a QR code. */
    val invite: InviteTicket? = null,
    val confirmation: Confirmation? = null,
    /** Label of the command in progress, if any. */
    val busy: String? = null,
    val message: String? = null,
)

/** State and actions of the developer sync screen. */
@OptIn(ExperimentalCoroutinesApi::class)
class DebugSyncViewModel(
    private val app: Application,
    private val c: AppContainer,
) : ViewModel() {
    private val readiness = MutableStateFlow(BleEnvironment.check(app))
    private val engineWanted = MutableStateFlow(c.coordinator.state.value.running)
    private val deviceId = MutableStateFlow("")
    private val busy = MutableStateFlow<String?>(null)
    private val message = MutableStateFlow<String?>(null)
    private val invite = MutableStateFlow<InviteTicket?>(null)
    private val confirmation = MutableStateFlow<Confirmation?>(null)

    private val groups = c.repository.observeGroups().flatMapLatest { list ->
        if (list.isEmpty()) {
            flowOf(emptyList())
        } else {
            combine(
                list.map { summary ->
                    combine(c.repository.observeGroup(summary.groupId), c.repository.observeSyncStatus(summary.groupId)) { snapshot, sync ->
                        GroupDebug(
                            summary = summary,
                            members = snapshot?.state?.members.orEmpty(),
                            devices = snapshot?.state?.devices.orEmpty(),
                            myMemberId = snapshot?.myMemberId,
                            sync = sync,
                            equivocators = snapshot?.state?.forks?.keys.orEmpty(),
                            secretEpoch = snapshot?.state?.secretEpoch ?: 0,
                        )
                    }
                },
            ) { it.toList() }
        }
    }

    private data class RadioPart(
        val readiness: BleReadiness,
        val wanted: Boolean,
        val coordinator: CoordinatorState,
        val radio: BleTransportStatus,
    )

    private data class LocalPart(val groups: List<GroupDebug>, val deviceId: String, val busy: String?, val message: String?)

    private data class JoinPart(val pending: List<PendingJoin>, val invite: InviteTicket?, val confirmation: Confirmation?)

    val state: StateFlow<DebugUiState> = combine(
        combine(readiness, engineWanted, c.coordinator.state, c.ble.status, ::RadioPart),
        combine(groups, deviceId, busy, message, ::LocalPart),
        combine(c.keyring.observePendingJoins(), invite, confirmation, ::JoinPart),
    ) { r, l, j ->
        DebugUiState(
            readiness = r.readiness,
            engineWanted = r.wanted,
            deviceId = l.deviceId,
            coordinator = r.coordinator,
            radio = r.radio,
            groups = l.groups,
            pendingJoins = j.pending,
            invite = j.invite,
            confirmation = j.confirmation,
            busy = l.busy,
            message = l.message,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), DebugUiState(readiness.value))

    init {
        viewModelScope.launch { deviceId.value = c.identity.deviceId().hex }
    }

    /** Re-checks permissions and radio state, e.g. after returning from settings. */
    fun refreshReadiness() {
        readiness.value = BleEnvironment.check(app)
        applyEngine()
    }

    fun setEngine(on: Boolean) {
        engineWanted.value = on
        applyEngine()
    }

    private fun applyEngine() {
        if (engineWanted.value && readiness.value.ready) c.startSync() else c.stopSync()
    }

    fun syncNow() = c.coordinator.syncNow()

    fun dismissMessage() {
        message.value = null
    }

    fun createGroup(name: String, myName: String) = command("Creating group") {
        c.repository.createGroup(name, myName).describe("Group created")
    }

    fun addMember(groupId: GroupId, name: String) = command("Adding member") {
        c.repository.addMember(groupId, name).describe("Member added")
    }

    /** Shows a new single-use invite; with [forMember], the joining phone becomes that member's device. */
    fun showInvite(groupId: GroupId, forMember: MemberId?) = command("Making invite") {
        when (val r = c.repository.createInvite(groupId, forMember)) {
            is CommandResult.Ok -> {
                invite.value = r.value
                "Invite ready: valid for 15 minutes, for one phone"
            }
            is CommandResult.Rejected -> "Refused: ${r.error}"
        }
    }

    fun hideInvite() {
        invite.value = null
    }

    fun acceptInvite(text: String, myName: String) = command("Reading invite") {
        c.repository.acceptInvite(text, myName).describe("Invite accepted. Keep both phones near each other with sync on to finish joining.")
    }

    fun cancelJoin(groupId: GroupId) = command("Cancelling") {
        c.repository.cancelJoin(groupId)
        "Join cancelled"
    }

    fun removeMember(group: GroupDebug, member: Member) = command("Removing ${member.displayName}") {
        val g = group.summary.groupId
        when (val r = c.repository.removeMember(g, member.id)) {
            is CommandResult.Ok -> "${member.displayName} removed; the group secret was rotated"
            is CommandResult.Rejected -> {
                val e = r.error
                if (e is CommandError.BalanceNotSettled) {
                    confirmation.value = Confirmation(
                        "${member.displayName} has an unsettled balance of ${AmountFormatter.format(e.balanceMinor, group.summary.currency)}. " +
                            "It stays in the group after removal. Remove anyway?",
                        "Remove",
                    ) { command("Removing ${member.displayName}") { c.repository.removeMember(g, member.id, evenIfUnsettled = true).describe("${member.displayName} removed; the group secret was rotated") } }
                    "Needs confirmation"
                } else {
                    "Refused: $e"
                }
            }
        }
    }

    fun leaveGroup(group: GroupDebug) = command("Leaving") {
        val g = group.summary.groupId
        when (val r = c.repository.leaveGroup(g)) {
            is CommandResult.Ok -> "You left ${group.summary.name}"
            is CommandResult.Rejected -> {
                val e = r.error
                if (e is CommandError.BalanceNotSettled) {
                    confirmation.value = Confirmation(
                        "Your balance is ${AmountFormatter.format(e.balanceMinor, group.summary.currency)}. It stays in the group after you leave. Leave anyway?",
                        "Leave",
                    ) { command("Leaving") { c.repository.leaveGroup(g, evenIfUnsettled = true).describe("You left ${group.summary.name}") } }
                    "Needs confirmation"
                } else {
                    "Refused: $e"
                }
            }
        }
    }

    fun rotateSecret(groupId: GroupId) = command("Rotating secret") {
        c.repository.rotateSecret(groupId).describe("New group secret made; members get it at their next sync")
    }

    fun dismissConfirmation() {
        confirmation.value = null
    }

    /** Random expenses paid by me and split equally: test data for the sync speed target. */
    fun addTestExpenses(group: GroupDebug, count: Int) = command("Adding $count test expenses") {
        val payer = group.myMemberId ?: return@command "You aren't a member of this group"
        val everyone = group.members.filter { it.isActive }.map { it.id }.toSet()
        val started = SystemClock.elapsedRealtime()
        var added = 0
        repeat(count) { i ->
            val amount = Random.nextLong(100, 500_000)
            val details = ExpenseDetails(
                description = "Test ${i + 1} of $count",
                amountMinor = amount,
                payers = mapOf(payer to amount),
                split = SplitSpec.Equal(everyone),
                category = Category.OTHER,
                date = LocalDate.now(),
                note = "",
            )
            if (c.repository.addExpense(group.summary.groupId, details) is CommandResult.Ok) added++
        }
        "Added $added test expenses in ${SystemClock.elapsedRealtime() - started} ms"
    }

    private fun command(label: String, block: suspend () -> String) {
        if (busy.value != null) return
        busy.value = label
        viewModelScope.launch {
            message.value = try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                "Failed: ${e.message}"
            } finally {
                busy.value = null
            }
        }
    }

    private fun CommandResult<*>.describe(ok: String) = when (this) {
        is CommandResult.Ok -> ok
        is CommandResult.Rejected -> "Refused: $error"
    }

    companion object {
        fun factory(app: Application, container: AppContainer) = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T = DebugSyncViewModel(app, container) as T
        }
    }
}
