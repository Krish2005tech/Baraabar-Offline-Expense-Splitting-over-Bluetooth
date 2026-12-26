package com.baraabar.sync

import com.baraabar.sync.protocol.MessageCodec
import com.baraabar.sync.protocol.SyncMessage
import com.baraabar.sync.session.FailureReason
import com.baraabar.sync.session.SyncConfig
import com.baraabar.sync.session.SyncOutcome
import com.baraabar.sync.store.EventIngestor
import com.baraabar.sync.testing.EventFactory
import com.baraabar.sync.testing.InMemoryLinkPair
import com.baraabar.sync.testing.LinkFaults
import com.baraabar.sync.testing.SimIds
import com.baraabar.sync.testing.SimPhone
import com.baraabar.sync.testing.SimTime
import com.baraabar.sync.testing.syncPair
import com.baraabar.domain.event.EventPayload
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SyncSessionTest {
    private val time = SimTime()
    private val group = SimIds.group(1)
    private val alice = SimIds.member(1)
    private val bob = SimIds.member(2)

    private val phoneA = SimPhone("A", SimIds.device(1), time)
    private val phoneB = SimPhone("B", SimIds.device(2), time)

    /** A group that both phones already share. */
    private suspend fun sharedGroup() {
        phoneA.createGroup(group, alice)
        phoneA.addMember(group, bob)
        phoneB.joinFrom(phoneA, group)
        syncPair(phoneA, phoneB)
    }

    @Test
    fun `a new phone receives the whole group and both end identical`() = runTest {
        phoneA.createGroup(group, alice)
        phoneA.addMember(group, bob)
        phoneA.addExpense(group, SimIds.expense(1), 900, alice, setOf(alice, bob))
        phoneB.joinFrom(phoneA, group)

        val (ra, rb) = syncPair(phoneA, phoneB)
        assertTrue(ra.isSuccess && rb.isSuccess, "$ra / $rb")
        assertEquals(2, ra.eventsSent)
        assertEquals(2, rb.eventsReceived)
        assertEquals(phoneA.state(group), phoneB.state(group))
        assertEquals(phoneB.device, ra.peer)
    }

    @Test
    fun `changes flow both ways in one session`() = runTest {
        sharedGroup()
        phoneA.addExpense(group, SimIds.expense(1), 500, alice, setOf(alice, bob))
        phoneB.addExpense(group, SimIds.expense(2), 300, bob, setOf(alice, bob))

        val (ra, rb) = syncPair(phoneA, phoneB)
        assertEquals(1, ra.eventsSent)
        assertEquals(1, ra.eventsReceived)
        assertEquals(1, rb.eventsReceived)
        val state = phoneA.state(group)!!
        assertEquals(state, phoneB.state(group))
        assertEquals(2, state.activeExpenses.size)
        assertEquals(100L, state.netBalances[alice]) // paid 500, owes 250 + 150
    }

    @Test
    fun `syncing again sends nothing`() = runTest {
        sharedGroup()
        val (ra, rb) = syncPair(phoneA, phoneB)
        assertTrue(ra.isSuccess && rb.isSuccess)
        assertEquals(0, ra.eventsSent + rb.eventsSent)
    }

    @Test
    fun `phones with no group in common complete without exchanging events`() = runTest {
        phoneA.createGroup(group, alice)
        phoneB.createGroup(SimIds.group(2), bob)
        val (ra, rb) = syncPair(phoneA, phoneB)
        assertTrue(ra.isSuccess && rb.isSuccess)
        assertTrue(ra.groups.isEmpty())
        assertEquals(null, phoneB.state(group))
    }

    @Test
    fun `large backlogs are split into batches that respect the size limit`() = runTest {
        sharedGroup()
        repeat(300) { phoneA.addExpense(group, SimIds.expense(it), 100L + it, alice, setOf(alice, bob)) }
        val config = SyncConfig(maxBatchBytes = 2_000)
        val pair = InMemoryLinkPair(LinkFaults(maxMessageBytes = 2_200))
        val ra = async { phoneA.session(config).run(pair.a) }
        val rb = async { phoneB.session(config).run(pair.b) }
        val resultA = ra.await()
        assertTrue(resultA.isSuccess, "${resultA.outcome}")
        assertTrue(rb.await().isSuccess)
        assertEquals(300, resultA.eventsSent)
        assertTrue(resultA.messagesSent > 20, "expected many batches, got ${resultA.messagesSent} messages")
        assertEquals(phoneA.state(group), phoneB.state(group))
    }

    @Test
    fun `an interrupted transfer resumes without resending what was stored`() = runTest {
        sharedGroup()
        repeat(200) { phoneA.addExpense(group, SimIds.expense(it), 100L + it, alice, setOf(alice, bob)) }
        val config = SyncConfig(maxBatchEvents = 10)

        val (first, firstB) = syncPair(phoneA, phoneB, LinkFaults(dropAfterMessages = 12), config)
        assertEquals(FailureReason.DISCONNECTED, (first.outcome as SyncOutcome.Failed).reason)
        assertFalse(firstB.isSuccess)
        val storedAfterDrop = firstB.eventsReceived
        assertTrue(storedAfterDrop in 1 until 200, "partial progress expected, got $storedAfterDrop")
        assertFalse(firstB.groups.single().completed)

        val (second, secondB) = syncPair(phoneA, phoneB, config = config)
        assertTrue(second.isSuccess && secondB.isSuccess)
        assertEquals(200 - storedAfterDrop, secondB.eventsReceived, "only the remainder is sent")
        assertEquals(0, secondB.groups.single().duplicatesReceived)
        assertEquals(phoneA.state(group), phoneB.state(group))
    }

    @Test
    fun `a silent peer times out`() = runTest {
        phoneA.createGroup(group, alice)
        val pair = InMemoryLinkPair()
        val result = phoneA.session(SyncConfig(receiveTimeoutMs = 5_000)).run(pair.a)
        assertEquals(FailureReason.TIMEOUT, (result.outcome as SyncOutcome.Failed).reason)
    }

    @Test
    fun `a peer speaking a different protocol version is refused`() = runTest {
        phoneA.createGroup(group, alice)
        val pair = InMemoryLinkPair()
        val session = async { phoneA.session().run(pair.a) }
        pair.b.send(MessageCodec.encode(SyncMessage.Hello(99, SimIds.device(7), listOf(group))))
        val result = session.await()
        assertEquals(FailureReason.UNSUPPORTED_VERSION, (result.outcome as SyncOutcome.Failed).reason)
        MessageCodec.decode(pair.b.receive()) // our Hello
        assertEquals(SyncMessage.Abort(com.baraabar.sync.protocol.AbortReason.UNSUPPORTED_VERSION), MessageCodec.decode(pair.b.receive()))
    }

    @Test
    fun `a peer sending nonsense is a protocol error`() = runTest {
        phoneA.createGroup(group, alice)
        val pair = InMemoryLinkPair()
        val session = async { phoneA.session().run(pair.a) }
        pair.b.send(byteArrayOf(0x55, 0x55, 0x55))
        assertEquals(FailureReason.PROTOCOL_ERROR, (session.await().outcome as SyncOutcome.Failed).reason)
    }

    @Test
    fun `connecting to ourselves is detected`() = runTest {
        phoneA.createGroup(group, alice)
        val pair = InMemoryLinkPair()
        val (r1, r2) = com.baraabar.sync.testing.runBoth(phoneA.session(), pair.a, phoneA.session(), pair.b)
        assertEquals(FailureReason.SELF_CONNECTION, (r1.outcome as SyncOutcome.Failed).reason)
        assertFalse(r2.isSuccess)
    }

    @Test
    fun `a peer clock far ahead is reported and our clock moves past it`() = runTest {
        sharedGroup()
        phoneB.clockOffsetMs = 24 * 3_600_000L // B's clock is a day fast
        phoneB.addExpense(group, SimIds.expense(1), 100, bob, setOf(alice, bob))
        val (ra, _) = syncPair(phoneA, phoneB)
        assertTrue(ra.clockSkewWarning(), "skew was ${ra.maxPeerClockAheadMs} ms")

        // A's next edit must order after B's expense, even though A's own clock is a day behind.
        phoneA.editExpense(group, SimIds.expense(1), 200, alice, setOf(alice, bob))
        val record = phoneA.state(group)!!.expense(SimIds.expense(1))!!
        assertEquals(200L, record.current.amountMinor)
        assertFalse(record.hasConflict, "A had seen B's version, so this is a normal edit")
    }

    @Test
    fun `an equivocating author is marked stuck instead of looping`() = runTest {
        sharedGroup()
        // A rogue third device sends one history to A and a conflicting one to B.
        val rogue = SimIds.device(66)
        val toA = EventFactory(group, rogue).next(EventPayload.GroupRenamed("Version A"))
        val toB = EventFactory(group, rogue).next(EventPayload.GroupRenamed("Version B"))
        EventIngestor.ingest(phoneA.store, group, listOf(toA.bytes))
        EventIngestor.ingest(phoneB.store, group, listOf(toB.bytes))

        val (ra, rb) = syncPair(phoneA, phoneB)
        assertTrue(ra.isSuccess && rb.isSuccess)
        // Each phone notices from the other's Summary that the heads disagree at seq 1.
        assertEquals(setOf(rogue), ra.groups.single().divergentAuthors)
        assertEquals(setOf(rogue), rb.groups.single().divergentAuthors)
        assertEquals("Version A", phoneA.state(group)!!.name, "neither phone overwrote its history")
        assertEquals("Version B", phoneB.state(group)!!.name)
    }

    @Test
    fun `a forked chain that is longer is refused event by event`() = runTest {
        sharedGroup()
        val rogue = SimIds.device(66)
        val forkA = EventFactory(group, rogue).next(EventPayload.GroupRenamed("A1"))
        val forkB = EventFactory(group, rogue)
        val b1 = forkB.next(EventPayload.GroupRenamed("B1"))
        val b2 = forkB.next(EventPayload.GroupRenamed("B2"))
        EventIngestor.ingest(phoneA.store, group, listOf(forkA.bytes))
        EventIngestor.ingest(phoneB.store, group, listOf(b1.bytes, b2.bytes))

        val (ra, rb) = syncPair(phoneA, phoneB)
        assertTrue(ra.isSuccess && rb.isSuccess)
        // B holds seq 1 and 2, so it can compare A's seq-1 head with its own and
        // detects the fork. A can't: B's head is at seq 2, which A doesn't have.
        // B stops sending that author, so A never receives the forked events.
        // (Phase 4: B hands A the conflicting event as proof.)
        assertEquals(setOf(rogue), rb.groups.single().divergentAuthors)
        assertEquals(0, ra.groups.single().eventsReceived)
        assertEquals(1L, phoneA.heads(group)[rogue], "A kept its own history")
        assertEquals(2L, phoneB.heads(group)[rogue], "B kept its own history")
    }

    @Test
    fun `sync status records what the peer holds`() = runTest {
        sharedGroup()
        phoneA.addExpense(group, SimIds.expense(1), 100, alice, setOf(alice, bob))
        time.nowMs += 60_000
        syncPair(phoneA, phoneB)
        val entry = checkNotNull(phoneA.status.entry(group, phoneB.device))
        assertEquals(time.nowMs, entry.syncedAtMs)
        assertEquals(3L, entry.peerHeads[phoneA.device], "B now holds all three of A's events")
    }
}
