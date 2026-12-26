package com.baraabar.sync.session

import com.baraabar.domain.id.DeviceId
import com.baraabar.domain.id.GroupId
import com.baraabar.sync.store.RejectedEvent

data class SyncConfig(
    /** Give up if the peer sends nothing for this long. */
    val receiveTimeoutMs: Long = 10_000,
    /** Target size of one Events message, before transport framing. */
    val maxBatchBytes: Int = 6 * 1024,
    val maxBatchEvents: Int = 64,
    /** How long to wait for the peer's Bye once everything is done. */
    val byeTimeoutMs: Long = 2_000,
    /** Peer timestamps further ahead than this raise a clock warning (assumption A6). */
    val clockSkewWarningMs: Long = com.baraabar.domain.policy.Policy.clockSkewWarningMs,
    /**
     * Debug joining (assumption A28): sync every group this phone holds with
     * any peer, so a new phone can receive a group before QR join exists
     * (Phase 4). Only the debug screen can turn it on.
     */
    val offerAllGroups: Boolean = false,
)

enum class FailureReason {
    TIMEOUT,
    DISCONNECTED,
    PROTOCOL_ERROR,
    PEER_ABORTED,
    UNSUPPORTED_VERSION,
    SELF_CONNECTION,
}

sealed interface SyncOutcome {
    data object Completed : SyncOutcome
    data class Failed(val reason: FailureReason, val detail: String) : SyncOutcome
}

data class GroupSyncStats(
    val groupId: GroupId,
    val eventsSent: Int,
    val eventsReceived: Int,
    val duplicatesReceived: Int,
    val rejected: List<RejectedEvent>,
    /** Authors we stopped sending because the peer wouldn't accept their events. */
    val stuckAuthors: Set<DeviceId>,
    /**
     * Authors whose history differs between the two phones at the same seq:
     * evidence of tampering or of a cloned device (equivocation). Phase 4 keeps
     * the conflicting events as proof.
     */
    val divergentAuthors: Set<DeviceId>,
    /** Both sides finished this group. If false, the next session resumes it. */
    val completed: Boolean,
)

/**
 * What one session achieved. Everything acknowledged before a failure is
 * already stored, so a failed session still counts its partial progress.
 */
data class SyncResult(
    val peer: DeviceId?,
    val outcome: SyncOutcome,
    val groups: List<GroupSyncStats>,
    /** Largest amount by which a received event's wall time was ahead of ours. */
    val maxPeerClockAheadMs: Long,
    val messagesSent: Int,
    val messagesReceived: Int,
    val bytesSent: Long,
    val bytesReceived: Long,
    val durationMs: Long,
) {
    val isSuccess: Boolean get() = outcome == SyncOutcome.Completed
    val eventsReceived: Int get() = groups.sumOf { it.eventsReceived }
    val eventsSent: Int get() = groups.sumOf { it.eventsSent }
    fun clockSkewWarning(config: SyncConfig = SyncConfig()): Boolean = maxPeerClockAheadMs > config.clockSkewWarningMs
}

/** Remembers what each peer holds, for the "not yet shared" and "last synced" displays. */
interface SyncStatusStore {
    suspend fun recordPeerSync(groupId: GroupId, peer: DeviceId, syncedAtMs: Long, peerHeads: Map<DeviceId, Long>)
}
