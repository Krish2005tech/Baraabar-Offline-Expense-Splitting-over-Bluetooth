package com.baraabar.data

import app.cash.turbine.test
import com.baraabar.data.repository.CommandError
import com.baraabar.data.repository.CommandResult
import com.baraabar.domain.expense.Category
import com.baraabar.domain.expense.ExpenseDetails
import com.baraabar.domain.id.GroupId
import com.baraabar.domain.id.MemberId
import com.baraabar.domain.split.SplitSpec
import com.baraabar.sync.keys.InviteCodec
import com.baraabar.sync.session.SyncConfig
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDate

/**
 * The real Room-backed data layer syncing with a simulated phone: checks that
 * the app's storage, keyring, the shared writer and the session work
 * together, that joining by invite works in both directions, and that the UI
 * flows update after a sync.
 *
 * These tests use runBlocking, not runTest: Room runs queries on real threads,
 * and under runTest's virtual time a session's receive timeout would fire
 * the moment a coroutine waits for Room.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RoomSyncTest {
    private val data = TestData.inMemory()
    private val peer = SimPhone("peer", 200, SimTime(data.wall.now))

    @After
    fun close() = data.db.close()

    private fun expense(amount: Long, payer: MemberId, everyone: Set<MemberId>) =
        ExpenseDetails("Taxi", amount, mapOf(payer to amount), SplitSpec.Equal(everyone), Category.TRANSPORT, LocalDate.of(2026, 12, 2), "")

    /** The Room phone creates a group with Bob, and the simulated peer joins as Bob by invite. */
    private suspend fun setUp(): Pair<GroupId, List<MemberId>> {
        val g = data.repo.createGroup("Goa trip", "Alice").value()
        val alice = data.repo.observeGroup(g).first()!!.myMemberId!!
        val bob = data.repo.addMember(g, "Bob").value()
        val ticket = data.repo.createInvite(g, forMember = bob).value()
        peer.scan((InviteCodec.decode(ticket.text) as InviteCodec.Result.Ok).invite)
        val (_, theirs) = sync()
        check(theirs.joinedGroup == g) { "peer failed to join: $theirs" }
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
            var status = awaitItem()
            while (status.peers.isEmpty()) status = awaitItem()
            assertEquals("the join sync shared everything", 0L, status.unsharedChanges)
            data.repo.addExpense(g, expense(600, members[0], members.toSet())).value()
            status = awaitItem()
            assertEquals(1L, status.unsharedChanges)
            assertFalse(status.peers.single().hasAllMyChanges)

            data.wall.now += 5_000
            sync()
            status = awaitItem()
            while (status.unsharedChanges != 0L || status.lastSyncedMs != data.wall.now) status = awaitItem()
            assertEquals(peer.device, status.peers.single().peer)
            assertTrue(status.peers.single().hasAllMyChanges)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `a dropped sync leaves room storage consistent and the next sync finishes it`(): Unit = runBlocking {
        val (g, members) = setUp()
        repeat(40) { peer.addExpense(g, SimIds.expense(it), 100L + it, members[1], members.toSet()) }

        val pair = InMemoryLinkPair(LinkFaults(dropAfterMessages = 16))
        val (dropped, _) = runBoth(data.session(), pair.a, peer.session(SyncConfig(maxBatchEvents = 5)), pair.b)
        assertFalse(dropped.isSuccess)
        // Three events before (genesis, Bob, the peer's device link), 43 after a complete sync.
        val partial = data.db.events().count(g.hex)
        assertTrue("some but not all events stored: $partial", partial in 4 until 43)

        val (done, _) = sync()
        assertTrue(done.isSuccess)
        assertEquals(peer.state(g), data.repo.observeGroup(g).first()!!.state)
    }

    @Test
    fun `joining by invite makes this phone that member and stores the secret`(): Unit = runBlocking {
        val bob = SimIds.member(2)
        val g = peer.createGroup(SimIds.member(1))
        peer.addMember(g, bob)
        val text = InviteCodec.encode(peer.invite(g, asMember = bob))

        data.repo.acceptInvite(text, "Bob").value()
        assertEquals(g, data.repo.pendingJoins().single().invite.groupId)
        assertNull("nothing is written before the session", data.repo.observeGroup(g).first())

        val (mine, _) = sync()
        assertEquals(g, mine.joinedGroup)
        assertEquals(bob, data.repo.observeGroup(g).first()!!.myMemberId)
        assertEquals(bob, data.repo.observeGroups().first().single().myMemberId)
        assertTrue(data.repo.pendingJoins().isEmpty())
        assertEquals(peer.keyring.secrets(), data.keyring.secrets())
        // Now a member: this phone can write, and invite others.
        data.repo.addExpense(g, expense(200, bob, setOf(bob))).value()
        assertTrue(data.repo.createInvite(g) is CommandResult.Ok)
    }

    @Test
    fun `bad invites are refused without writing anything`(): Unit = runBlocking {
        assertTrue(data.repo.acceptInvite("hello", "Bob").let { it is CommandResult.Rejected && it.error is CommandError.InvalidInvite })
        val (g, _) = setUp()
        val own = data.repo.createInvite(g).value()
        assertTrue((data.repo.acceptInvite(own.text, "Me") as CommandResult.Rejected).error is CommandError.InvalidInvite)
        val peerInvite = InviteCodec.encode(peer.invite(g))
        assertEquals(CommandResult.Rejected(CommandError.AlreadyMember), data.repo.acceptInvite(peerInvite, "Alice"))
        assertEquals(CommandResult.Rejected(CommandError.InvalidName), data.repo.acceptInvite(InviteCodec.encode(peer.invite(peer.createGroup(SimIds.member(5), n = 2))), " "))
    }

    @Test
    fun `removing a member warns about the balance, then rotates the secret`(): Unit = runBlocking {
        val (g, members) = setUp()
        val (alice, bob) = members
        data.repo.addExpense(g, expense(600, alice, members.toSet())).value()

        assertEquals(CommandResult.Rejected(CommandError.BalanceNotSettled(-300)), data.repo.removeMember(g, bob))
        assertEquals(CommandResult.Rejected(CommandError.UseLeaveInstead), data.repo.removeMember(g, alice))
        data.repo.removeMember(g, bob, evenIfUnsettled = true).value()

        val state = data.repo.observeGroup(g).first()!!.state
        assertFalse(state.member(bob)!!.isActive)
        assertEquals("the balance stays in the group", -300L, state.netBalances[bob])
        assertEquals(1, state.secretEpoch)
        assertEquals(setOf(0, 1), data.keyring.secrets().getValue(g).keys)

        // Bob's phone still holds the old secret, but this phone won't sync the group with it.
        val (mine, _) = sync()
        assertTrue(mine.groups.isEmpty())
        assertFalse(1 in peer.keyring.secrets().getValue(g))
    }

    @Test
    fun `leaving keeps the history readable but stops writing`(): Unit = runBlocking {
        val (g, members) = setUp()
        data.repo.addExpense(g, expense(600, members[1], members.toSet())).value()
        assertEquals(CommandResult.Rejected(CommandError.BalanceNotSettled(-300)), data.repo.leaveGroup(g))
        data.repo.leaveGroup(g, evenIfUnsettled = true).value()
        val snapshot = data.repo.observeGroup(g).first()!!
        assertNull(snapshot.myMemberId)
        assertEquals(CommandResult.Rejected(CommandError.NotAMember), data.repo.addExpense(g, expense(1, members[0], setOf(members[0]))))
        assertEquals(CommandResult.Rejected(CommandError.NotAMember), data.repo.createInvite(g))
    }
}
