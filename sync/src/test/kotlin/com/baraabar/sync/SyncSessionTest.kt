package com.baraabar.sync

import com.baraabar.crypto.Handshake
import com.baraabar.domain.event.EventPayload
import com.baraabar.domain.id.GroupId
import com.baraabar.sync.log.Decision
import com.baraabar.sync.protocol.AbortReason
import com.baraabar.sync.protocol.MessageCodec
import com.baraabar.sync.protocol.SyncMessage
import com.baraabar.sync.session.FailureReason
import com.baraabar.sync.session.SecureLink
import com.baraabar.sync.session.SyncConfig
import com.baraabar.sync.session.SyncOutcome
import com.baraabar.sync.store.EventIngestor
import com.baraabar.sync.testing.EventFactory
import com.baraabar.sync.testing.InMemoryLinkPair
import com.baraabar.sync.testing.LinkFaults
import com.baraabar.sync.testing.SimIds
import com.baraabar.sync.testing.SimPhone
import com.baraabar.sync.testing.SimTime
import com.baraabar.sync.testing.runBoth
import com.baraabar.sync.testing.syncPair
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SyncSessionTest {
    private val time = SimTime()
    private val alice = SimIds.member(1)
    private val bob = SimIds.member(2)

    private val phoneA = SimPhone("A", 1, time)
    private val phoneB = SimPhone("B", 2, time)
    private val group: GroupId = phoneA.groupId()

    /** A group that both phones already share: B joined by QR as Bob. */
    private suspend fun sharedGroup() {
        phoneA.createGroup(alice)
        phoneA.addMember(group, bob)
        phoneB.joinFrom(phoneA, group)
    }

    @Test
    fun `a new phone joins by invite, receives the whole group and both end identical`() = runTest {
        phoneA.createGroup(alice)
        phoneA.addMember(group, bob)
        phoneA.addExpense(group, SimIds.expense(1), 900, alice, setOf(alice, bob))
        phoneB.scan(phoneA.invite(group, asMember = bob))

        val (rb, ra) = syncPair(phoneB, phoneA)
        assertTrue(ra.isSuccess && rb.isSuccess, "$ra / $rb")
        assertEquals(group, rb.joinedGroup)
        // genesis, Bob, the expense, and the DeviceLinked the inviter wrote for B
        assertEquals(4, ra.eventsSent)
        assertEquals(4, rb.eventsReceived)
        assertEquals(phoneA.state(group), phoneB.state(group))
        assertEquals(phoneB.device, ra.peer, "identity comes from the handshake")
        assertEquals(phoneA.device, rb.peer)
        assertEquals(bob, phoneB.state(group)!!.memberOf(phoneB.device)!!.id)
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
        phoneA.createGroup(alice)
        phoneB.createGroup(bob)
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
        val (resultA, resultB) = runBoth(phoneA.session(config), pair.a, phoneB.session(config), pair.b)
        assertTrue(resultA.isSuccess, "${resultA.outcome}")
        assertTrue(resultB.isSuccess)
        assertEquals(300, resultA.eventsSent)
        assertTrue(resultA.messagesSent > 20, "expected many batches, got ${resultA.messagesSent} messages")
        assertEquals(phoneA.state(group), phoneB.state(group))
    }

    @Test
    fun `an interrupted transfer resumes without resending what was stored`() = runTest {
        sharedGroup()
        repeat(200) { phoneA.addExpense(group, SimIds.expense(it), 100L + it, alice, setOf(alice, bob)) }
        val config = SyncConfig(maxBatchEvents = 10)

        val (first, firstB) = syncPair(phoneA, phoneB, LinkFaults(dropAfterMessages = 16), config)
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
        phoneA.createGroup(alice)
        val pair = InMemoryLinkPair()
        val result = phoneA.session(SyncConfig(receiveTimeoutMs = 5_000)).run(pair.a, initiator = true)
        assertEquals(FailureReason.TIMEOUT, (result.outcome as SyncOutcome.Failed).reason)
    }

    @Test
    fun `a peer speaking a different protocol version is refused`() = runTest {
        phoneA.createGroup(alice)
        val pair = InMemoryLinkPair()
        val session = async { phoneA.session().run(pair.a, initiator = true) }
        // A correct handshake by another device, then a Hello with a future version.
        val hs = Handshake.Responder(phoneB.signer)
        pair.b.send(hs.respond(pair.b.receive()))
        val peer = SecureLink(pair.b, hs.finish(pair.b.receive()))
        peer.send(MessageCodec.encode(SyncMessage.Hello(99, emptyList())))
        val result = session.await()
        assertEquals(FailureReason.UNSUPPORTED_VERSION, (result.outcome as SyncOutcome.Failed).reason)
        MessageCodec.decode(peer.receive()) // A's Hello
        assertEquals(SyncMessage.Abort(AbortReason.UNSUPPORTED_VERSION), MessageCodec.decode(peer.receive()))
    }

    @Test
    fun `nonsense instead of a handshake fails the handshake`() = runTest {
        phoneA.createGroup(alice)
        val pair = InMemoryLinkPair()
        val session = async { phoneA.session().run(pair.a, initiator = false) }
        pair.b.send(byteArrayOf(0x55, 0x55, 0x55))
        assertEquals(FailureReason.HANDSHAKE_FAILED, (session.await().outcome as SyncOutcome.Failed).reason)
    }

    @Test
    fun `unencrypted messages after the handshake are a protocol error`() = runTest {
        phoneA.createGroup(alice)
        val pair = InMemoryLinkPair()
        val session = async { phoneA.session().run(pair.a, initiator = true) }
        val hs = Handshake.Responder(phoneB.signer)
        pair.b.send(hs.respond(pair.b.receive()))
        hs.finish(pair.b.receive())
        pair.b.send(MessageCodec.encode(SyncMessage.Hello(2, emptyList()))) // plaintext
        val outcome = session.await().outcome as SyncOutcome.Failed
        assertEquals(FailureReason.PROTOCOL_ERROR, outcome.reason)
        assertTrue(outcome.detail.contains("authentication"), outcome.detail)
    }

    @Test
    fun `connecting to ourselves is detected`() = runTest {
        phoneA.createGroup(alice)
        val pair = InMemoryLinkPair()
        val (r1, r2) = runBoth(phoneA.session(), pair.a, phoneA.session(), pair.b)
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

    /** A third member device whose key both phones know, for building forks. */
    private suspend fun rogueMember(): EventFactory {
        val rogue = EventFactory(group, seed = 66, wall = time.nowMs + 60_000)
        phoneA.writer.append(group) { Decision.Append(EventPayload.MemberAdded(SimIds.member(3), "Rogue", rogue.author, rogue.key), Unit) }
        syncPair(phoneA, phoneB)
        return rogue
    }

    @Test
    fun `an equivocating author is marked stuck, both phones keep proof, and their states agree`() = runTest {
        sharedGroup()
        val rogue = rogueMember()
        // The rogue device sends one history to A and a conflicting one to B.
        val toA = rogue.custom(1, null, EventPayload.GroupRenamed("Version A"))
        val toB = rogue.custom(1, null, EventPayload.GroupRenamed("Version B"))
        EventIngestor.ingest(phoneA.store, group, listOf(toA.bytes))
        EventIngestor.ingest(phoneB.store, group, listOf(toB.bytes))

        val (ra, rb) = syncPair(phoneA, phoneB)
        assertTrue(ra.isSuccess && rb.isSuccess)
        // Each phone notices from the other's Summary that the heads disagree at seq 1.
        assertEquals(setOf(rogue.author), ra.groups.single().divergentAuthors)
        assertEquals(setOf(rogue.author), rb.groups.single().divergentAuthors)
        // Neither phone overwrote its stored history.
        assertEquals(toA.event.id, phoneA.store.transaction { eventIdAt(group, rogue.author, 1) })
        assertEquals(toB.event.id, phoneB.store.transaction { eventIdAt(group, rogue.author, 1) })
        // Each sent its version, so each now holds a verifiable pair.
        assertEquals(1, ra.groups.single().proofsReceived)
        assertEquals(1, rb.groups.single().proofsReceived)
        assertEquals(rogue.author, phoneA.store.transaction { proofs(group) }.single().author)
        // With the proof, both leave out the rogue's events from the fork on, so they agree.
        val stateA = phoneA.state(group)!!
        assertEquals(stateA, phoneB.state(group))
        assertEquals("Trip", stateA.name)
        assertEquals(mapOf(rogue.author to 1L), stateA.forks)
    }

    @Test
    fun `a forked chain that is longer is refused, and the shorter side still gets proof`() = runTest {
        sharedGroup()
        val rogue = rogueMember()
        val forkA = rogue.custom(1, null, EventPayload.GroupRenamed("A1"))
        val b1 = rogue.custom(1, null, EventPayload.GroupRenamed("B1"))
        val b2 = rogue.custom(2, b1.event.id, EventPayload.GroupRenamed("B2"))
        EventIngestor.ingest(phoneA.store, group, listOf(forkA.bytes))
        EventIngestor.ingest(phoneB.store, group, listOf(b1.bytes, b2.bytes))

        val (ra, rb) = syncPair(phoneA, phoneB)
        assertTrue(ra.isSuccess && rb.isSuccess)
        // B holds seq 1 and 2, so it compares A's seq-1 head with its own and
        // detects the fork. A can't: B's head is at seq 2, which A doesn't
        // have. B stops sending that author but hands A its seq-1 version.
        assertEquals(setOf(rogue.author), rb.groups.single().divergentAuthors)
        assertEquals(0, ra.groups.single().eventsReceived)
        assertEquals(1, ra.groups.single().proofsReceived)
        assertEquals(1L, phoneA.heads(group)[rogue.author], "A kept its own history")
        assertEquals(2L, phoneB.heads(group)[rogue.author], "B kept its own history")

        // The next session relays A's proof back to B.
        val (_, rb2) = syncPair(phoneA, phoneB)
        assertEquals(1, rb2.groups.single().proofsReceived)
        assertEquals(phoneA.state(group), phoneB.state(group), "both now leave out the rogue's seq 1 and 2")
    }

    @Test
    fun `sync status records what the peer holds`() = runTest {
        sharedGroup()
        phoneA.addExpense(group, SimIds.expense(1), 100, alice, setOf(alice, bob))
        time.nowMs += 60_000
        syncPair(phoneA, phoneB)
        val entry = checkNotNull(phoneA.status.entry(group, phoneB.device))
        assertEquals(time.nowMs, entry.syncedAtMs)
        assertEquals(4L, entry.peerHeads[phoneA.device], "B holds all four of A's events: genesis, Bob, B's link, the expense")
    }
}
