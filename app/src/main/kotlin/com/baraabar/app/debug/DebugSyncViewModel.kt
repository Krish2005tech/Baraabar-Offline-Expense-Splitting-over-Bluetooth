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
import com.baraabar.data.repository.CommandResult
import com.baraabar.data.repository.GroupSummary
import com.baraabar.data.repository.GroupSyncStatus
import com.baraabar.domain.expense.Category
import com.baraabar.domain.expense.ExpenseDetails
import com.baraabar.domain.id.GroupId
import com.baraabar.domain.id.MemberId
import com.baraabar.domain.projection.Member
import com.baraabar.domain.split.SplitSpec
import com.baraabar.sync.coordinator.CoordinatorState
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
    val myMemberId: MemberId?,
    val sync: GroupSyncStatus,
)

data class DebugUiState(
    val readiness: BleReadiness,
    /** What the user switched on; the engine runs only while Bluetooth is also ready. */
    val engineWanted: Boolean = false,
    val offerAllGroups: Boolean = false,
    val deviceId: String = "",
    val coordinator: CoordinatorState = CoordinatorState(),
    val radio: BleTransportStatus = BleTransportStatus(),
    val groups: List<GroupDebug> = emptyList(),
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

    private val groups = c.repository.observeGroups().flatMapLatest { list ->
        if (list.isEmpty()) {
            flowOf(emptyList())
        } else {
            combine(
                list.map { summary ->
                    combine(c.repository.observeGroup(summary.groupId), c.repository.observeSyncStatus(summary.groupId)) { snapshot, sync ->
                        GroupDebug(summary, snapshot?.state?.members.orEmpty(), snapshot?.myMemberId, sync)
                    }
                },
            ) { it.toList() }
        }
    }

    private data class RadioPart(
        val readiness: BleReadiness,
        val wanted: Boolean,
        val offer: Boolean,
        val coordinator: CoordinatorState,
        val radio: BleTransportStatus,
    )

    private data class LocalPart(val groups: List<GroupDebug>, val deviceId: String, val busy: String?, val message: String?)

    val state: StateFlow<DebugUiState> = combine(
        combine(readiness, engineWanted, c.coordinator.offerAllGroups, c.coordinator.state, c.ble.status, ::RadioPart),
        combine(groups, deviceId, busy, message, ::LocalPart),
    ) { r, l ->
        DebugUiState(r.readiness, r.wanted, r.offer, l.deviceId, r.coordinator, r.radio, l.groups, l.busy, l.message)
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

    fun setOfferAllGroups(on: Boolean) {
        c.coordinator.offerAllGroups.value = on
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

    fun setMe(groupId: GroupId, memberId: MemberId) = command("Saving") {
        c.repository.setMyMember(groupId, memberId).describe("Saved")
    }

    /** Random expenses paid by me and split equally: test data for the sync speed target. */
    fun addTestExpenses(group: GroupDebug, count: Int) = command("Adding $count test expenses") {
        val payer = group.myMemberId ?: group.members.first().id
        val everyone = group.members.map { it.id }.toSet()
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
