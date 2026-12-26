package com.baraabar.sync.coordinator

import com.baraabar.domain.id.DeviceId
import com.baraabar.domain.id.GroupId
import com.baraabar.sync.advert.Advert
import com.baraabar.sync.advert.AdvertSchedule
import com.baraabar.sync.advert.AdvertTags
import com.baraabar.sync.session.FailureReason
import com.baraabar.sync.session.SyncOutcome
import com.baraabar.sync.session.SyncResult
import com.baraabar.sync.session.SyncSession
import com.baraabar.sync.transport.Link
import com.baraabar.sync.transport.LinkClosedException
import com.baraabar.sync.transport.PeerHandle
import com.baraabar.sync.transport.Transport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.random.Random

data class CoordinatorConfig(
    /** How often the engine re-checks adverts and peers when nothing wakes it. */
    val tickMs: Long = 1_000,
    /** How long the phone that isn't the expected central waits before connecting anyway. */
    val fallbackConnectMs: Long = 3_000,
    /** Random extra added to the fallback, per peer. */
    val fallbackJitterMs: Long = 1_000,
    /** After a successful sync, don't sync automatically with the same peer for this long. "Sync now" skips it. */
    val resyncAfterMs: Long = 60_000,
    /** After "Sync now", peers that appear within this long are also synced at once. */
    val syncNowWindowMs: Long = 10_000,
    val maxConcurrentSessions: Int = 3,
    /** Connect plus GATT setup (design §6: 10 s connect, 5 s discovery). */
    val connectTimeoutMs: Long = 15_000,
    /** Forget peers not seen for this long. */
    val forgetPeerAfterMs: Long = 30 * 60_000L,
    val logSize: Int = 50,
)

enum class Direction { OUTGOING, INCOMING }

/** A peer the transport currently reports, as the debug screen shows it. */
data class NearbyPeer(
    val handleId: String,
    val advert: Advert,
    /** Which of our groups the advert's tag belongs to, if any. */
    val matchedGroup: GroupId?,
    /** True if the engine would sync with it: a shared group, or debug offering (A28) on either side. */
    val relevant: Boolean,
    /** The device behind this handle, once a session has told us. */
    val device: DeviceId?,
    val consecutiveFailures: Int,
    /** Monotonic time before which the engine won't connect to it on its own. */
    val nextAttemptAtMs: Long,
)

data class ActiveSession(val id: Long, val direction: Direction, val handleId: String?)

/** One finished attempt: a session result, or why the connection never formed. */
data class SessionLogEntry(
    val id: Long,
    val direction: Direction,
    val handleId: String?,
    val startedAtWallMs: Long,
    val linkDescription: String,
    val result: SyncResult?,
    val connectError: String?,
) {
    val succeeded: Boolean get() = result?.isSuccess == true
}

data class CoordinatorState(
    val running: Boolean = false,
    val myAdvert: Advert? = null,
    val advertiseError: String? = null,
    val nearby: List<NearbyPeer> = emptyList(),
    val active: List<ActiveSession> = emptyList(),
    /** Newest first. */
    val log: List<SessionLogEntry> = emptyList(),
)

/**
 * Runs sync in the background: advertises, watches nearby peers, decides
 * whom to connect to and when, runs a [SyncSession] on every link, and backs
 * off from peers that keep failing.
 *
 * It sees only the [Transport] interface, so the same engine runs over BLE in
 * the app and over `InMemoryNetwork` in the simulations.
 *
 * Rules (design §6):
 *  - A peer is relevant if its advert tag matches one of our groups, or if
 *    either side offers all groups (debug joining, A28).
 *  - The expected central connects at once; the other phone waits
 *    [CoordinatorConfig.fallbackConnectMs] plus jitter, then connects anyway.
 *  - After a success, a peer is left alone for [CoordinatorConfig.resyncAfterMs].
 *    That holds even if it was the one that connected, as long as the
 *    transport can tell which nearby peer an incoming link came from.
 *  - After a failure, it waits per [Backoff].
 *  - [syncNow] skips all of that for one immediate sync with each relevant
 *    peer, including peers that appear shortly afterwards.
 */
class SyncCoordinator(
    private val transport: Transport,
    private val sessions: suspend (offerAllGroups: Boolean) -> SyncSession,
    private val groups: suspend () -> Collection<GroupId>,
    private val monotonicMs: () -> Long,
    private val wallMs: () -> Long,
    private val random: Random = Random.Default,
    private val config: CoordinatorConfig = CoordinatorConfig(),
) {
    private val _state = MutableStateFlow(CoordinatorState())
    val state: StateFlow<CoordinatorState> = _state.asStateFlow()

    /** Debug joining (A28): offer every group we hold to any peer. */
    val offerAllGroups = MutableStateFlow(false)

    private val schedule = AdvertSchedule(random)
    private val backoff = Backoff(random = random)
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val lock = Mutex()

    private class PeerInfo(var handle: PeerHandle, var firstSeenMs: Long, val fallbackMs: Long) {
        var inRange = true
        var lastSeenMs = firstSeenMs
        var device: DeviceId? = null
        var failures = 0
        var nextAttemptMs = Long.MIN_VALUE
        var lastSuccessMs: Long? = null
        var isSelf = false

        /** Set by "Sync now": connect once, now, ignoring role, cooldown and backoff. */
        var urgent = false
    }

    // Guarded by [lock].
    private val peers = LinkedHashMap<String, PeerInfo>()
    private val lastSyncByDevice = HashMap<DeviceId, Long>()
    private val active = LinkedHashMap<Long, ActiveSession>()
    private val log = ArrayDeque<SessionLogEntry>()
    private var myGroups: List<GroupId> = emptyList()
    private var myAdvert: Advert? = null
    private var advertiseError: String? = null
    private var syncNowUntil = Long.MIN_VALUE
    private var syncNowPending = false
    private var nextId = 1L

    /** Runs until cancelled. Stops advertising on the way out. */
    suspend fun run() {
        _state.update { it.copy(running = true) }
        try {
            coroutineScope {
                launch { transport.incoming.collect { link -> launch { runIncoming(link) } } }
                launch { transport.nearby.collect { onNearby(it) } }
                while (isActive) {
                    tick(this)
                    withTimeoutOrNull(config.tickMs) { wake.receive() }
                }
            }
        } finally {
            withContext(NonCancellable) {
                runCatching { transport.advertise(null) }
                lock.withLock {
                    myAdvert = null
                    active.clear()
                    peers.values.forEach { it.inRange = false }
                }
                publish(running = false)
            }
        }
    }

    /** Syncs once, right away, with every relevant nearby peer, ignoring roles, cooldowns and backoff. */
    fun syncNow() {
        syncNowPending = true
        wake.trySend(Unit)
    }

    private suspend fun onNearby(handles: Set<PeerHandle>) {
        val now = monotonicMs()
        lock.withLock {
            val ids = handles.associateBy { it.id }
            for (p in peers.values) if (p.id() !in ids) p.inRange = false
            for ((id, handle) in ids) {
                val p = peers[id]
                if (p == null) {
                    peers[id] = PeerInfo(handle, now, config.fallbackConnectMs + random.nextLong(config.fallbackJitterMs + 1))
                        .also { it.urgent = now < syncNowUntil }
                } else {
                    if (!p.inRange) {
                        p.firstSeenMs = now
                        if (now < syncNowUntil) p.urgent = true
                    }
                    p.handle = handle
                    p.inRange = true
                    p.lastSeenMs = now
                }
            }
            peers.values.removeAll { !it.inRange && now - it.lastSeenMs > config.forgetPeerAfterMs }
        }
        wake.trySend(Unit)
        publish()
    }

    private fun PeerInfo.id() = handle.id

    private suspend fun tick(scope: CoroutineScope) {
        val now = monotonicMs()
        val groupList = groups().sorted()
        val open = offerAllGroups.value
        val advert = schedule.advertAt(now, groupList, open)
        if (advert != myAdvert) {
            val error = try {
                transport.advertise(advert)
                null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                e.message ?: e.javaClass.simpleName
            }
            lock.withLock {
                myAdvert = if (error == null) advert else null
                advertiseError = error
            }
        }

        val toStart = lock.withLock {
            myGroups = groupList
            if (syncNowPending) {
                syncNowPending = false
                syncNowUntil = now + config.syncNowWindowMs
                for (p in peers.values) if (p.inRange) p.urgent = true
            }
            val busy = active.values.mapNotNull { it.handleId }.toSet()
            val free = config.maxConcurrentSessions - active.size
            if (free <= 0) {
                emptyList()
            } else {
                peers.values.filter { it.inRange && it.id() !in busy && shouldConnect(it, now, open) }
                    .take(free)
                    .map { p ->
                        p.urgent = false
                        p.handle to register(Direction.OUTGOING, p.id())
                    }
            }
        }
        for ((handle, id) in toStart) scope.launch { runOutgoing(handle, id) }
        publish()
    }

    /** Must hold [lock]. */
    private fun shouldConnect(p: PeerInfo, now: Long, open: Boolean): Boolean {
        if (p.isSelf || !isRelevant(p.handle.advert, open)) return false
        if (p.urgent) return true
        if (now < p.nextAttemptMs) return false
        val lastSuccess = listOfNotNull(p.lastSuccessMs, p.device?.let { lastSyncByDevice[it] }).maxOrNull()
        if (lastSuccess != null && now - lastSuccess < config.resyncAfterMs) return false
        val wait = if (ConnectionPolicy.isExpectedCentral(myAdvert, p.handle.advert)) 0 else p.fallbackMs
        return now >= p.firstSeenMs + wait
    }

    /** Must hold [lock]. */
    private fun isRelevant(advert: Advert, open: Boolean): Boolean =
        AdvertTags.isCompatible(advert) && (open || advert.isOpen || AdvertTags.matchingGroup(advert, myGroups) != null)

    /** Must hold [lock]. */
    private fun register(direction: Direction, handleId: String?): Long {
        val id = nextId++
        active[id] = ActiveSession(id, direction, handleId)
        return id
    }

    private suspend fun runOutgoing(handle: PeerHandle, id: Long) {
        val started = wallMs()
        var description = ""
        var connectError: String? = null
        var result: SyncResult? = null
        try {
            val link = try {
                withTimeout(config.connectTimeoutMs) { transport.connect(handle) }
            } catch (e: TimeoutCancellationException) {
                throw LinkClosedException("connect timed out after ${config.connectTimeoutMs} ms")
            }
            description = link.description
            result = sessions(offerAllGroups.value).run(link)
        } catch (e: LinkClosedException) {
            connectError = e.message ?: "connect failed"
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // A bug in one session must not stop the engine; it shows in the log instead.
            connectError = "internal error: ${e.javaClass.simpleName}: ${e.message}"
        } finally {
            withContext(NonCancellable) {
                finish(SessionLogEntry(id, Direction.OUTGOING, handle.id, started, description, result, connectError))
            }
        }
    }

    private suspend fun runIncoming(link: Link) {
        val handleId = link.remoteHandleId
        val id = lock.withLock { register(Direction.INCOMING, handleId) }
        publish()
        val started = wallMs()
        var result: SyncResult? = null
        var error: String? = null
        try {
            result = sessions(offerAllGroups.value).run(link)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            link.close()
            error = "internal error: ${e.javaClass.simpleName}: ${e.message}"
        } finally {
            withContext(NonCancellable) {
                finish(SessionLogEntry(id, Direction.INCOMING, handleId, started, link.description, result, error))
            }
        }
    }

    private suspend fun finish(entry: SessionLogEntry) {
        val now = monotonicMs()
        lock.withLock {
            active.remove(entry.id)
            log.addFirst(entry)
            while (log.size > config.logSize) log.removeLast()
            val peer = entry.handleId?.let { peers[it] }
            val result = entry.result
            result?.peer?.let { device -> peer?.device = device }
            when {
                result != null && result.isSuccess -> {
                    result.peer?.let { lastSyncByDevice[it] = now }
                    peer?.apply {
                        failures = 0
                        nextAttemptMs = Long.MIN_VALUE
                        lastSuccessMs = now
                    }
                }
                (result?.outcome as? SyncOutcome.Failed)?.reason == FailureReason.SELF_CONNECTION -> peer?.isSelf = true
                peer != null && entry.direction == Direction.OUTGOING -> {
                    peer.failures++
                    peer.nextAttemptMs = now + backoff.delayMs(peer.failures)
                }
            }
        }
        wake.trySend(Unit)
        publish()
    }

    private suspend fun publish(running: Boolean = true) {
        val snapshot = lock.withLock {
            val open = offerAllGroups.value
            CoordinatorState(
                running = running,
                myAdvert = myAdvert,
                advertiseError = advertiseError,
                nearby = peers.values.filter { it.inRange }.map { p ->
                    NearbyPeer(
                        handleId = p.id(),
                        advert = p.handle.advert,
                        matchedGroup = AdvertTags.matchingGroup(p.handle.advert, myGroups),
                        relevant = !p.isSelf && isRelevant(p.handle.advert, open),
                        device = p.device,
                        consecutiveFailures = p.failures,
                        nextAttemptAtMs = p.nextAttemptMs,
                    )
                },
                active = active.values.toList(),
                log = log.toList(),
            )
        }
        _state.value = snapshot
    }
}
