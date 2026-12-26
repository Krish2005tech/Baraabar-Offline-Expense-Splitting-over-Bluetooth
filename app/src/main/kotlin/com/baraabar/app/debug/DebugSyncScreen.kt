package com.baraabar.app.debug

import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.baraabar.ble.BleEnvironment
import com.baraabar.domain.money.AmountFormatter
import com.baraabar.sync.coordinator.Direction
import com.baraabar.sync.coordinator.SessionLogEntry
import com.baraabar.sync.session.SyncOutcome
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Developer screen for checking BLE sync and QR joining on real phones
 * (Phases 3–4). The real screens replace it in Phase 5; its numbers feed the
 * Phase 6 measurements.
 */
@Composable
fun DebugSyncScreen(vm: DebugSyncViewModel) {
    val state by vm.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val snackbar = remember { SnackbarHostState() }

    LifecycleResumeEffect(Unit) {
        vm.refreshReadiness()
        onPauseOrDispose { }
    }
    LaunchedEffect(state.message) {
        state.message?.let {
            snackbar.showSnackbar(it)
            vm.dismissMessage()
        }
    }
    val askPermissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { vm.refreshReadiness() }
    val returnAndRecheck = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { vm.refreshReadiness() }

    Scaffold(snackbarHost = { SnackbarHost(snackbar) }) { padding ->
        LazyColumn(
            contentPadding = PaddingValues(
                start = 16.dp,
                end = 16.dp,
                top = padding.calculateTopPadding() + 16.dp,
                bottom = padding.calculateBottomPadding() + 16.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                Text("Baraabar · sync test", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.semantics { heading() })
                Text(
                    "Developer screen for checking Bluetooth sync between phones. Works with no internet connection.",
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            item {
                ReadinessCard(
                    state = state,
                    onAskPermissions = { askPermissions.launch(BleEnvironment.requiredPermissions().toTypedArray()) },
                    onOpenAppSettings = {
                        returnAndRecheck.launch(
                            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null)),
                        )
                    },
                    onEnableBluetooth = { returnAndRecheck.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)) },
                    onOpenLocationSettings = { returnAndRecheck.launch(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)) },
                )
            }
            item { EngineCard(state, vm) }
            item { CreateGroupCard(enabled = state.busy == null, onCreate = vm::createGroup) }
            item { JoinCard(state, vm) }
            items(state.groups, key = { it.summary.groupId.hex }) { group -> GroupCard(group, state.busy == null, vm) }
            item { NearbyCard(state) }
            item { LogCard(state) }
        }
    }

    state.invite?.let { ticket ->
        val clipboard = LocalClipboardManager.current
        AlertDialog(
            onDismissRequest = vm::hideInvite,
            title = { Text(if (ticket.invite.member == null) "Invite a new member" else "Invite this member's phone") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    QrImage(ticket.text, "Invite QR code. Scan it with the joining phone.")
                    Text("Scan with the joining phone, then keep both phones close with sync on. Works once, until ${clock(ticket.expiresAtMs)}.")
                    Text(
                        "Anyone who sees this code can join, so show it only to the person joining.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    SelectionContainer { Text(ticket.text, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace) }
                }
            },
            confirmButton = { TextButton(onClick = vm::hideInvite) { Text("Done") } },
            dismissButton = { TextButton(onClick = { clipboard.setText(AnnotatedString(ticket.text)) }) { Text("Copy text") } },
        )
    }
    state.confirmation?.let { c ->
        AlertDialog(
            onDismissRequest = vm::dismissConfirmation,
            text = { Text(c.question) },
            confirmButton = {
                TextButton(onClick = {
                    vm.dismissConfirmation()
                    c.action()
                }) { Text(c.confirmLabel) }
            },
            dismissButton = { TextButton(onClick = vm::dismissConfirmation) { Text("Cancel") } },
        )
    }
}

@Composable
private fun Section(title: String, content: @Composable () -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
            content()
        }
    }
}

@Composable
private fun SwitchRow(label: String, detail: String, checked: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .toggleable(value = checked, enabled = enabled, role = Role.Switch, onValueChange = onChange)
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.bodyLarge)
            Text(detail, style = MaterialTheme.typography.bodySmall)
        }
        Spacer(Modifier.width(12.dp))
        Switch(checked = checked, onCheckedChange = null, enabled = enabled)
    }
}

@Composable
private fun ReadinessCard(
    state: DebugUiState,
    onAskPermissions: () -> Unit,
    onOpenAppSettings: () -> Unit,
    onEnableBluetooth: () -> Unit,
    onOpenLocationSettings: () -> Unit,
) = Section("Bluetooth") {
    val r = state.readiness
    when {
        !r.hasBle -> Text("This phone has no Bluetooth Low Energy, so Baraabar can't sync on it.")
        r.missingPermissions.isNotEmpty() -> {
            Text(
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    "Baraabar needs the \"Nearby devices\" permission to find your group members' phones and swap " +
                        "expenses with them over Bluetooth. It never uses the internet, and it doesn't use this permission to find your location."
                } else {
                    "On this Android version, Bluetooth scanning requires the Location permission. Baraabar doesn't read, " +
                        "store or share your location; it only looks for nearby phones running Baraabar."
                },
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = onAskPermissions) { Text("Allow") }
                OutlinedButton(onClick = onOpenAppSettings) { Text("App settings") }
            }
        }
        !r.bluetoothOn -> {
            Text("Bluetooth is off.")
            Button(onClick = onEnableBluetooth) { Text("Turn on Bluetooth") }
        }
        r.locationServicesOff -> {
            Text("Location services are off. On Android 8 to 11, Bluetooth scanning finds nothing while they're off.")
            Button(onClick = onOpenLocationSettings) { Text("Open location settings") }
        }
        else -> Text("Ready.")
    }
    if (r.bluetoothOn && !r.canAdvertise) {
        Text("This phone can't advertise over Bluetooth LE. It can still find and connect to other phones, but they can't find it.")
    }
}

@Composable
private fun EngineCard(state: DebugUiState, vm: DebugSyncViewModel) = Section("Sync engine") {
    Text("This phone: ${state.deviceId.take(12)}…", fontFamily = FontFamily.Monospace)
    SwitchRow(
        label = "Sync with nearby phones",
        detail = if (state.readiness.ready) "Advertises, scans, and syncs groups shared with nearby phones" else "Waiting for Bluetooth (see above)",
        checked = state.engineWanted,
        enabled = true,
        onChange = vm::setEngine,
    )
    Button(onClick = vm::syncNow, enabled = state.coordinator.running) { Text("Sync now") }
    val radio = state.radio
    Text(
        listOf(
            "Engine: " + if (state.coordinator.running) "running" else "stopped",
            "Advertising: " + (if (radio.advertising) "on" else "off") + (radio.advertiseError?.let { " — $it" } ?: ""),
            "Scanning: " + (if (radio.scanning) "on" else "off") + " (${radio.scanResults} results)" + (radio.scanError?.let { " — $it" } ?: ""),
            "GATT server: " + (if (radio.serverOpen) "open, ${radio.serverConnections} connected" else "closed") + (radio.serverError?.let { " — $it" } ?: ""),
            "My advert: " + (state.coordinator.myAdvert?.toBytes()?.joinToString("") { "%02x".format(it) } ?: "none"),
        ).joinToString("\n"),
        style = MaterialTheme.typography.bodySmall,
        fontFamily = FontFamily.Monospace,
    )
}

@Composable
private fun CreateGroupCard(enabled: Boolean, onCreate: (String, String) -> Unit) = Section("New group") {
    var name by rememberSaveable { mutableStateOf("") }
    var me by rememberSaveable { mutableStateOf("") }
    OutlinedTextField(value = name, onValueChange = { name = it }, label = { Text("Group name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
    OutlinedTextField(value = me, onValueChange = { me = it }, label = { Text("Your name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
    Button(
        onClick = {
            onCreate(name, me)
            name = ""
        },
        enabled = enabled && name.isNotBlank() && me.isNotBlank(),
    ) { Text("Create group") }
}

@Composable
private fun JoinCard(state: DebugUiState, vm: DebugSyncViewModel) = Section("Join a group") {
    var name by rememberSaveable { mutableStateOf("") }
    var pasted by rememberSaveable { mutableStateOf("") }
    var scanning by rememberSaveable { mutableStateOf(false) }
    Text("Scan the invite on a member's phone. For a new member, enter your name first; an invite for an existing member ignores it.")
    OutlinedTextField(value = name, onValueChange = { name = it }, label = { Text("Your name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
    if (scanning) {
        QrScanner(onScanned = { text ->
            scanning = false
            vm.acceptInvite(text, name)
        })
        OutlinedButton(onClick = { scanning = false }) { Text("Stop camera") }
    } else {
        Button(onClick = { scanning = true }, enabled = state.busy == null) { Text("Scan invite QR") }
    }
    OutlinedTextField(value = pasted, onValueChange = { pasted = it }, label = { Text("Or paste invite text") }, modifier = Modifier.fillMaxWidth())
    OutlinedButton(
        onClick = {
            vm.acceptInvite(pasted, name)
            pasted = ""
        },
        enabled = state.busy == null && pasted.isNotBlank(),
    ) { Text("Use pasted invite") }
    state.pendingJoins.forEach { j ->
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "Joining group ${j.invite.groupId.hex.take(8)}… from device ${j.invite.inviter.hex.take(8)}: waiting for that phone",
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.bodySmall,
            )
            TextButton(onClick = { vm.cancelJoin(j.invite.groupId) }) { Text("Cancel") }
        }
    }
}

@Composable
private fun GroupCard(group: GroupDebug, enabled: Boolean, vm: DebugSyncViewModel) = Section(group.summary.name) {
    val s = group.summary
    Text("${s.memberCount} members · ${s.eventCount} events · ${s.activeExpenseCount} expenses · ${s.currency.code}")
    s.myBalanceMinor?.let { Text("My balance: ${AmountFormatter.format(it, s.currency)} (positive means the group owes you)") }
    Text(
        "Not yet shared: ${group.sync.unsharedChanges} of my changes · last synced: " +
            (group.sync.lastSyncedMs?.let(::clock) ?: "never"),
        style = MaterialTheme.typography.bodySmall,
    )

    Text("Group ${s.groupId.hex.take(8)}… · secret epoch ${group.secretEpoch}", style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
    if (group.myMemberId == null) Text("You're not a member of this group any more. Its history stays readable.")
    if (group.equivocators.isNotEmpty()) {
        Text(
            "Warning: device(s) ${group.equivocators.joinToString { it.hex.take(8) }} signed two different histories. Their later changes are ignored.",
            color = MaterialTheme.colorScheme.error,
        )
    }

    HorizontalDivider()
    Text("Members", style = MaterialTheme.typography.labelLarge)
    val isMember = group.myMemberId != null
    group.members.forEach { m ->
        val phones = group.devices.count { it.member == m.id && it.isActive }
        val status = buildList {
            if (m.id == group.myMemberId) add("you")
            if (!m.isActive) add("left") else add(if (phones == 0) "no phone yet" else "$phones phone(s)")
        }.joinToString(", ")
        Column(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
            Text("${m.displayName} ($status)")
            if (isMember && m.isActive) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { vm.showInvite(s.groupId, m.id) }, enabled = enabled) {
                        Text(if (phones == 0) "Invite their phone" else "Link another phone")
                    }
                    if (m.id != group.myMemberId) OutlinedButton(onClick = { vm.removeMember(group, m) }, enabled = enabled) { Text("Remove") }
                }
            }
        }
    }
    if (!isMember) return@Section

    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = { vm.showInvite(s.groupId, null) }, enabled = enabled) { Text("Invite new member") }
        OutlinedButton(onClick = { vm.leaveGroup(group) }, enabled = enabled) { Text("Leave") }
    }
    OutlinedButton(onClick = { vm.rotateSecret(s.groupId) }, enabled = enabled) { Text("Rotate group secret") }

    var newMember by rememberSaveable(s.groupId.hex) { mutableStateOf("") }
    Row(verticalAlignment = Alignment.CenterVertically) {
        OutlinedTextField(
            value = newMember,
            onValueChange = { newMember = it },
            label = { Text("New member's name") },
            singleLine = true,
            modifier = Modifier.weight(1f),
        )
        Spacer(Modifier.width(8.dp))
        Button(
            onClick = {
                vm.addMember(s.groupId, newMember)
                newMember = ""
            },
            enabled = enabled && newMember.isNotBlank(),
        ) { Text("Add") }
    }

    HorizontalDivider()
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick = { vm.addTestExpenses(group, 1) }, enabled = enabled) { Text("Add 1 test expense") }
        OutlinedButton(onClick = { vm.addTestExpenses(group, 100) }, enabled = enabled) { Text("Add 100") }
    }
}

@Composable
private fun NearbyCard(state: DebugUiState) = Section("Nearby phones") {
    val names = state.groups.associate { it.summary.groupId to it.summary.name }
    val peers = state.coordinator.nearby
    if (peers.isEmpty()) Text(if (state.coordinator.running) "None heard yet." else "Start the sync engine to look for phones.")
    val now = SystemClock.elapsedRealtime()
    peers.forEach { p ->
        val group = p.matchedGroup?.let { names[it] ?: "a group" }
        val why = when {
            group != null -> "shares \"$group\""
            else -> "no shared group"
        }
        val retry = if (p.consecutiveFailures > 0 && p.nextAttemptAtMs > now) " · ${p.consecutiveFailures} failures, retry in ${(p.nextAttemptAtMs - now + 999) / 1000} s" else ""
        Text("${p.handleId} · $why${p.device?.let { " · device ${it.hex.take(8)}" } ?: ""}$retry", style = MaterialTheme.typography.bodySmall)
    }
    if (state.coordinator.active.isNotEmpty()) Text("Syncing now: ${state.coordinator.active.size} session(s)")
}

@Composable
private fun LogCard(state: DebugUiState) = Section("Sync log") {
    val log = state.coordinator.log
    if (log.isEmpty()) Text("No sessions yet.")
    log.forEach { entry ->
        Text(describe(entry), style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
        HorizontalDivider()
    }
}

private val TIME = DateTimeFormatter.ofPattern("HH:mm:ss")

private fun clock(ms: Long): String = Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()).format(TIME)

private fun describe(e: SessionLogEntry): String = buildString {
    append(clock(e.startedAtWallMs))
    append(if (e.direction == Direction.OUTGOING) " → out" else " ← in")
    e.result?.peer?.let { append(" · device ${it.hex.take(8)}") }
    if (e.linkDescription.isNotEmpty()) append(" · ${e.linkDescription}")
    append('\n')
    val r = e.result
    if (r == null) {
        append("not connected: ${e.connectError}")
        return@buildString
    }
    when (val o = r.outcome) {
        SyncOutcome.Completed -> append("OK")
        is SyncOutcome.Failed -> append("FAILED ${o.reason}: ${o.detail}")
    }
    append(" · got ${r.eventsReceived} events, sent ${r.eventsSent}")
    append(" · ${r.durationMs} ms")
    val bytes = r.bytesSent + r.bytesReceived
    append(" · %.1f KB".format(bytes / 1024.0))
    if (r.durationMs > 0) append(" · %.1f KB/s".format(bytes / 1024.0 / (r.durationMs / 1000.0)))
    val rejected = r.groups.sumOf { it.rejected.size }
    if (rejected > 0) append(" · $rejected rejected")
    val divergent = r.groups.flatMap { it.divergentAuthors }
    if (divergent.isNotEmpty()) append(" · FORKED HISTORY from ${divergent.joinToString { it.hex.take(8) }}")
    if (r.clockSkewWarning()) append(" · peer clock is ${r.maxPeerClockAheadMs / 60_000} min ahead")
}
