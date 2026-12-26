package com.baraabar.domain.projection

import com.baraabar.domain.event.Event
import com.baraabar.domain.event.EventBody
import com.baraabar.domain.event.EventCodec
import com.baraabar.domain.event.EventPayload
import com.baraabar.domain.id.Blob
import com.baraabar.domain.split.SplitSpec
import com.baraabar.domain.testing.ALICE
import com.baraabar.domain.testing.BOB
import com.baraabar.domain.testing.CAROL
import com.baraabar.domain.testing.TestAuthor
import com.baraabar.domain.testing.TestIds
import com.baraabar.domain.testing.details
import com.baraabar.domain.testing.genesis
import com.baraabar.domain.time.Hlc
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Who may write, and what removal, linking and rotation do (design §6, assumptions A31–A33). */
class MembershipTest {
    private val group = TestIds.group(1)
    private val alice = TestAuthor(TestIds.device(1), group)
    private val bob = TestAuthor(TestIds.device(2), group)
    private val bobTablet = TestAuthor(TestIds.device(3), group)
    private val carol = TestAuthor(TestIds.device(4), group)
    private val stranger = TestAuthor(TestIds.device(9), group)

    private val g = alice.emit(genesis(creatorKey = alice.key), Hlc(1_000, 0))
    private val addBob = alice.emit(bob.joinsAs(BOB, "Bob"), Hlc(1_100, 0))

    private fun expense(n: Int, amount: Long = 100) =
        EventPayload.ExpenseCreated(TestIds.expense(n), details(amount, mapOf(ALICE to amount), SplitSpec.Equal(setOf(ALICE, BOB))))

    private fun project(vararg events: Event) = GroupProjector.project(events.toList())!!

    private fun reason(state: GroupState, event: Event) =
        (state.history.first { it.eventId == event.id }.change as? Change.Rejected)?.reason

    @Test
    fun `creator and joined devices are known with their keys`() {
        val state = project(g, addBob)
        assertEquals(listOf(TestIds.device(1), TestIds.device(2)), state.devices.map { it.id })
        assertEquals(alice.key, state.device(TestIds.device(1))!!.publicKey)
        assertEquals(BOB, state.memberOf(TestIds.device(2))!!.id)
        assertTrue(state.isActiveDevice(TestIds.device(2)))
        assertEquals(0, state.secretEpoch)
        assertEquals(setOf(0), state.secretCommitments.keys)
    }

    @Test
    fun `events by a device no member introduced are rejected`() {
        val forged = stranger.emit(expense(1), Hlc(2_000, 0))
        val sneaky = stranger.emit(EventPayload.MemberAdded(CAROL, "Carol"), Hlc(2_100, 0))
        val state = project(g, addBob, forged, sneaky)
        assertEquals(RejectionReason.UNKNOWN_AUTHOR, reason(state, forged))
        assertEquals(RejectionReason.UNKNOWN_AUTHOR, reason(state, sneaky))
        assertTrue(state.expenses.isEmpty())
        assertEquals(null, state.member(CAROL))
    }

    @Test
    fun `a member added without a phone takes part in expenses but can't write`() {
        val addCarol = alice.emit(EventPayload.MemberAdded(CAROL, "Carol"), Hlc(1_200, 0))
        val withCarol = EventPayload.ExpenseCreated(TestIds.expense(1), details(300, mapOf(ALICE to 300L), SplitSpec.Equal(setOf(ALICE, BOB, CAROL))))
        val e = alice.emit(withCarol, Hlc(2_000, 0))
        val state = project(g, addBob, addCarol, e)
        assertEquals(-100L, state.netBalances[CAROL])
        assertTrue(state.devicesOf(CAROL).isEmpty())
    }

    @Test
    fun `removal keeps the balance and ignores the member's events after the cutoff`() {
        val bobBefore = bob.emit(expense(1), Hlc(2_000, 0)) // bob seq 1: counts
        val bobConcurrent = bob.emit(expense(2), Hlc(3_100, 0)) // bob seq 2: not seen by Alice
        val remove = alice.emit(EventPayload.MemberRemoved(BOB, mapOf(TestIds.device(2) to 1L)), Hlc(3_000, 0))
        val bobAfter = bob.emit(expense(3), Hlc(4_000, 0)) // seq 3

        val state = project(g, addBob, bobBefore, bobConcurrent, remove, bobAfter)
        assertFalse(state.member(BOB)!!.isActive)
        assertFalse(state.isActiveDevice(TestIds.device(2)))
        assertEquals(1L, state.device(TestIds.device(2))!!.cutoff)
        assertEquals(listOf(TestIds.expense(1)), state.expenses.map { it.id })
        assertEquals(RejectionReason.AUTHOR_REMOVED, reason(state, bobConcurrent))
        assertEquals(RejectionReason.AUTHOR_REMOVED, reason(state, bobAfter))
        assertEquals(-50L, state.netBalances[BOB], "Bob still owes his share of the expense before removal")
        val change = state.history.first { it.eventId == remove.id }.change as Change.MemberRemoved
        assertFalse(change.left)
    }

    @Test
    fun `a cutoff applies even if the removed member backdates events`() {
        val remove = alice.emit(EventPayload.MemberRemoved(BOB, mapOf(TestIds.device(2) to 0L)), Hlc(3_000, 0))
        // Bob's clock claims these were written long before the removal.
        val backdated = bob.emit(expense(1), Hlc(1_101, 0))
        val state = project(g, addBob, remove, backdated)
        assertEquals(RejectionReason.AUTHOR_REMOVED, reason(state, backdated))
        assertTrue(state.expenses.isEmpty())
    }

    @Test
    fun `leaving is a removal written by the member's own device`() {
        val leave = bob.emit(EventPayload.MemberRemoved(BOB, mapOf(TestIds.device(2) to 0L)), Hlc(2_000, 0))
        val state = project(g, addBob, leave)
        val change = state.history.first { it.eventId == leave.id }.change as Change.MemberRemoved
        assertTrue(change.left)
        assertFalse(state.member(BOB)!!.isActive)
    }

    @Test
    fun `a removed member can no longer change membership`() {
        val remove = alice.emit(EventPayload.MemberRemoved(BOB, emptyMap()), Hlc(2_000, 0))
        val bobAdds = bob.emit(carol.joinsAs(CAROL, "Carol"), Hlc(3_000, 0))
        val state = project(g, addBob, remove, bobAdds)
        assertEquals(RejectionReason.AUTHOR_REMOVED, reason(state, bobAdds))
        assertEquals(null, state.member(CAROL))
    }

    @Test
    fun `cutoffs may only name the removed member's devices`() {
        val bad = alice.emit(EventPayload.MemberRemoved(BOB, mapOf(TestIds.device(1) to 5L)), Hlc(2_000, 0))
        val state = project(g, addBob, bad)
        assertEquals(RejectionReason.BAD_CUTOFFS, reason(state, bad))
        assertTrue(state.member(BOB)!!.isActive)
    }

    @Test
    fun `a linked device writes for its member, and revoking it stops only that device`() {
        val link = bob.emit(EventPayload.DeviceLinked(BOB, bobTablet.device, bobTablet.key), Hlc(2_000, 0))
        val fromTablet = bobTablet.emit(expense(1), Hlc(2_100, 0))
        val revoke = alice.emit(EventPayload.DeviceRevoked(bobTablet.device, 1), Hlc(3_000, 0))
        val tabletAfter = bobTablet.emit(expense(2), Hlc(3_100, 0))
        val phoneAfter = bob.emit(expense(3), Hlc(3_200, 0))

        val state = project(g, addBob, link, fromTablet, revoke, tabletAfter, phoneAfter)
        assertEquals(setOf(TestIds.expense(1), TestIds.expense(3)), state.expenses.map { it.id }.toSet())
        assertEquals(RejectionReason.AUTHOR_REMOVED, reason(state, tabletAfter))
        assertTrue(state.member(BOB)!!.isActive)
        assertEquals(listOf(TestIds.device(2), TestIds.device(3)), state.devicesOf(BOB).map { it.id })
    }

    @Test
    fun `a device can't be introduced twice`() {
        val again = alice.emit(EventPayload.DeviceLinked(ALICE, bob.device, bob.key), Hlc(2_000, 0))
        val state = project(g, addBob, again)
        assertEquals(RejectionReason.DEVICE_IN_USE, reason(state, again))
        assertEquals(BOB, state.memberOf(bob.device)!!.id)
    }

    @Test
    fun `a removed member can rejoin with a new phone and keeps their balance`() {
        val e = alice.emit(expense(1, 200), Hlc(1_500, 0))
        val remove = alice.emit(EventPayload.MemberRemoved(BOB, mapOf(bob.device to 0L)), Hlc(2_000, 0))
        val newPhone = TestAuthor(TestIds.device(7), group)
        val rejoin = alice.emit(newPhone.joinsAs(BOB, "Bob"), Hlc(3_000, 0))
        val state = project(g, addBob, e, remove, rejoin)
        assertTrue(state.member(BOB)!!.isActive)
        assertTrue(state.isActiveDevice(newPhone.device))
        assertFalse(state.isActiveDevice(bob.device))
        assertEquals(-100L, state.netBalances[BOB])
        assertTrue((state.history.first { it.eventId == rejoin.id }.change as Change.MemberAdded).rejoined)
    }

    @Test
    fun `of two concurrent rotations to the same epoch, the first in order wins`() {
        val c1 = Blob("aa".repeat(32))
        val c2 = Blob("bb".repeat(32))
        val byAlice = alice.emit(EventPayload.SecretRotated(1, c1), Hlc(2_000, 0))
        val byBob = bob.emit(EventPayload.SecretRotated(1, c2), Hlc(2_000, 0))
        val next = bob.emit(EventPayload.SecretRotated(2, c2), Hlc(2_500, 0))
        val skip = alice.emit(EventPayload.SecretRotated(4, c2), Hlc(2_600, 0))
        for (order in listOf(listOf(g, addBob, byAlice, byBob, next, skip), listOf(skip, next, byBob, byAlice, addBob, g))) {
            val state = GroupProjector.project(order)!!
            assertEquals(2, state.secretEpoch)
            assertEquals(mapOf(0 to Blob("02".repeat(32)), 1 to c1, 2 to c2), state.secretCommitments)
            assertEquals(RejectionReason.STALE_EPOCH, reason(state, byBob))
            assertEquals(RejectionReason.STALE_EPOCH, reason(state, skip))
        }
    }

    @Test
    fun `a proven fork is left out from its seq on, so phones holding either branch agree`() {
        val first = bob.emit(expense(1))
        val x2 = bob.emit(expense(2))
        val x3 = bob.emit(expense(3))
        // The same device signs a different seq 2 for another phone.
        val y2 = EventCodec.encode(
            EventBody(group, bob.device, 2, first.id, Hlc(9_000_000, 0), EventPayload.GroupRenamed("Forked")),
            bob.signer,
        ).event

        assertNotEquals(project(g, addBob, first, x2, x3), project(g, addBob, first, y2), "without the proof the branches differ")
        val forks = mapOf(bob.device to 2L)
        val onX = GroupProjector.project(listOf(g, addBob, first, x2, x3), forks)!!
        val onY = GroupProjector.project(listOf(g, addBob, first, y2), forks)!!
        assertEquals(onX, onY)
        assertEquals(listOf(TestIds.expense(1)), onX.activeExpenses.map { it.id }, "events before the fork still count")
        assertEquals("Goa trip", onX.name)
        assertEquals(forks, onX.forks)
    }

    @Test
    fun `a fork at the genesis keeps the group itself`() {
        val state = GroupProjector.project(listOf(g, addBob), mapOf(alice.device to 1L))!!
        assertEquals("Goa trip", state.name)
        assertEquals(listOf(ALICE), state.members.map { it.id }, "Alice's later events, including adding Bob, are left out")
    }
}
