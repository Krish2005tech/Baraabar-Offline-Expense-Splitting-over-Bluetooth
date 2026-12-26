package com.baraabar.data

import app.cash.turbine.test
import com.baraabar.domain.expense.Category
import com.baraabar.domain.expense.ExpenseDetails
import com.baraabar.domain.split.SplitSpec
import com.baraabar.data.repository.CommandError
import com.baraabar.data.repository.CommandResult
import com.baraabar.sync.session.SyncConfig
import com.baraabar.sync.store.EventIngestor
import com.baraabar.sync.testing.InMemoryLinkPair
import com.baraabar.sync.testing.LinkFaults
import com.baraabar.sync.testing.SimIds
import com.baraabar.sync.testing.SimPhone
import com.baraabar.sync.testing.SimTime
import com.baraabar.sync.testing.runBoth
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDate

/**
 * The real Room-backed data layer syncing with a simulated phone: checks that
 * the app's storage, the shared writer and the session work together, and
 * that the UI flows update after a sync.
 *
 * These tests use runBlocking, not runTest: Room runs queries on real threads,
 * and under runTest's virtual time a session's receive timeout would fire
 * the moment a coroutine waits for Room.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RoomSyncTest {
    private val data = TestData.inMemory()
    private val peer = SimPhone("peer", SimIds.device(200), SimTime(data.wall.now))

    @After
    fun close() = data.db.close()

    private fun expense(amount: Long, payer: com.baraabar.domain.id.MemberId, everyone: Set<com.baraabar.domain.id.MemberId>) =
        ExpenseDetails("Taxi", amount, mapOf(payer to amount), SplitSpec.Equal(everyone), Category.TRANSPORT, LocalDate.of(2026, 12, 2), "")

    /** The Room phone creates a group, and the simulated peer joins it. */
    private suspend fun setUp(): Pair<com.baraabar.domain.id.GroupId, List<com.baraabar.domain.id.MemberId>> {
        val g = data.repo.createGroup("Goa trip", "Alice").value()
        val alice = data.repo.observeGroup(g).first()!!.myMemberId!!
        val bob = data.repo.addMember(g, "Bob").value()
        val genesis = data.store.transaction { eventsAfter(g, data.identity.deviceId(), 0, 1) }
        EventIngestor.ingest(peer.store, g, genesis.map { it.bytes })
        return g to listOf(alice, bob)
    }

    private suspend fun sync(faults: LinkFaults = LinkFaults.NONE) =
        InMemoryLinkPair(faults).let { runBoth(data.session(), it.a, peer.session(), it.b) }

    @Test
    fun `room phone and simulated phone converge`(): Unit = runBlocking {
        val (g, members) = setUp()
        val (alice, bob) = members
        data.repo.addExpense(g, expense(600, alice, members.toSet())).value()
        peer.addExpense(g, SimIds.expense(1), 400, bob, members.toSet())

        val (mine, theirs) = sync()
        assertTrue("${mine.outcome} / ${theirs.outcome}", mine.isSuccess && theirs.isSuccess)
        val roomState = data.repo.observeGroup(g).first()!!.state
        assertEquals(peer.state(g), roomState)
        assertEquals(100L, roomState.netBalances[alice]) // paid 600, owes 300 + 200
    }

    @Test
    fun `screens see synced changes without reloading`(): Unit = runBlocking {
        val (g, members) = setUp()
        sync()
        data.repo.observeGroup(g).test {
            assertEquals(0, awaitItem()!!.state.activeExpenses.size)
            peer.addExpense(g, SimIds.expense(1), 400, members[1], members.toSet())
            sync()
            assertEquals(1, awaitItem()!!.state.activeExpenses.size)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `sync status shows unshared changes until a peer has them`(): Unit = runBlocking {
        val (g, members) = setUp()
        data.repo.observeSyncStatus(g).test {
            // Two local events (genesis, Bob); the peer holds only the genesis and hasn't synced yet.
            assertEquals(2L, awaitItem().unsharedChanges)
            data.repo.addExpense(g, expense(600, members[0], members.toSet())).value()
            assertEquals(3L, awaitItem().unsharedChanges)

            data.wall.now += 5_000
            sync()
            var status = awaitItem()
            while (status.unsharedChanges != 0L || status.peers.isEmpty()) status = awaitItem()
            assertEquals(peer.device, status.peers.single().peer)
            assertTrue(status.peers.single().hasAllMyChanges)
            assertEquals(data.wall.now, status.lastSyncedMs)

            data.repo.addExpense(g, expense(50, members[0], members.toSet())).value()
            status = awaitItem()
            assertEquals(1L, status.unsharedChanges)
            assertFalse(status.peers.single().hasAllMyChanges)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `a dropped sync leaves room storage consistent and the next sync finishes it`(): Unit = runBlocking {
        val (g, members) = setUp()
        repeat(40) { peer.addExpense(g, SimIds.expense(it), 100L + it, members[1], members.toSet()) }

        val pair = InMemoryLinkPair(LinkFaults(dropAfterMessages = 6))
        val (dropped, _) = runBoth(data.session(), pair.a, peer.session(SyncConfig(maxBatchEvents = 5)), pair.b)
        assertFalse(dropped.isSuccess)
        // Two events before the sync, 42 after a complete one; a drop leaves it somewhere between.
        val partial = data.db.events().count(g.hex)
        assertTrue("some but not all events stored: $partial", partial in 3 until 42)

        val (done, _) = sync()
        assertTrue(done.isSuccess)
        assertEquals(peer.state(g), data.repo.observeGroup(g).first()!!.state)
    }

    @Test
    fun `a group received by debug joining can be claimed as mine`(): Unit = runBlocking {
        val g = SimIds.group(9)
        val bob = SimIds.member(2)
        peer.createGroup(g, SimIds.member(1))
        peer.addMember(g, bob)
        val pair = InMemoryLinkPair()
        val (mine, _) = runBoth(data.session(), pair.a, peer.session(SyncConfig(offerAllGroups = true)), pair.b)
        assertTrue(mine.isSuccess)

        assertEquals(null, data.repo.observeGroup(g).first()!!.myMemberId)
        assertEquals(CommandResult.Rejected(CommandError.MemberNotFound), data.repo.setMyMember(g, SimIds.member(7)))
        assertEquals(CommandResult.Rejected(CommandError.GroupNotFound), data.repo.setMyMember(SimIds.group(8), bob))
        data.repo.setMyMember(g, bob).value()
        assertEquals(bob, data.repo.observeGroup(g).first()!!.myMemberId)
        val summary = data.repo.observeGroups().first().single { it.groupId == g }
        assertEquals(bob, summary.myMemberId)
        assertEquals(2, summary.eventCount)
    }
}
