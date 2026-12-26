package com.baraabar.domain.projection

import com.baraabar.domain.balance.Debt
import com.baraabar.domain.event.EventPayload
import com.baraabar.domain.expense.Settlement
import com.baraabar.domain.split.SplitSpec
import com.baraabar.domain.testing.ALICE
import com.baraabar.domain.testing.BOB
import com.baraabar.domain.testing.CAROL
import com.baraabar.domain.testing.DAVE
import com.baraabar.domain.testing.TestAuthor
import com.baraabar.domain.testing.TestIds
import com.baraabar.domain.testing.details
import com.baraabar.domain.testing.genesis
import com.baraabar.domain.time.Hlc
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.LocalDate

class GroupProjectorTest {
    private val group = TestIds.group(1)
    private val phone = TestAuthor(TestIds.device(1), group)

    private val e1 = TestIds.expense(1)
    private val dinner = details(900, mapOf(ALICE to 900L), SplitSpec.Equal(setOf(ALICE, BOB, CAROL)))

    private val base = listOf(
        phone.emit(genesis()),
        phone.emit(EventPayload.MemberAdded(BOB, "Bob")),
        phone.emit(EventPayload.MemberAdded(CAROL, "Carol")),
    )

    @Test
    fun `no genesis means no group`() {
        assertNull(GroupProjector.project(emptyList()))
        assertNull(GroupProjector.project(listOf(phone.emit(EventPayload.GroupRenamed("x")))))
    }

    @Test
    fun `group with members and one expense`() {
        val events = base + phone.emit(EventPayload.ExpenseCreated(e1, dinner))
        val state = GroupProjector.project(events)!!

        assertEquals("Goa trip", state.name)
        assertEquals(listOf(ALICE, BOB, CAROL), state.members.map { it.id })
        assertEquals(mapOf(ALICE to 600L, BOB to -300L, CAROL to -300L), state.netBalances)
        assertEquals(listOf(Debt(BOB, ALICE, 300), Debt(CAROL, ALICE, 300)), state.simplifiedDebts)
        assertEquals(4, state.eventCount)
        assertTrue(state.history.first().change is Change.ExpenseAdded, "history is newest first")
    }

    @Test
    fun `edit replaces the snapshot and keeps every version`() {
        val created = phone.emit(EventPayload.ExpenseCreated(e1, dinner))
        val edited = dinner.copy(amountMinor = 1200, payers = mapOf(ALICE to 1200L))
        val events = base + created + phone.emit(EventPayload.ExpenseEdited(e1, created.id, edited))
        val state = GroupProjector.project(events)!!

        val expense = state.expense(e1)!!
        assertEquals(1200L, expense.current.amountMinor)
        assertEquals(listOf(900L, 1200L), expense.versions.map { it.details.amountMinor })
        assertEquals(mapOf(ALICE to 800L, BOB to -400L, CAROL to -400L), state.netBalances)
        val change = state.history.first().change as Change.ExpenseEdited
        assertEquals(900L, change.before.amountMinor)
        assertEquals(1200L, change.after.amountMinor)
    }

    @Test
    fun `delete removes the expense from balances and restore brings it back`() {
        val created = phone.emit(EventPayload.ExpenseCreated(e1, dinner))
        val deleted = phone.emit(EventPayload.ExpenseDeleted(e1, created.id))
        val afterDelete = GroupProjector.project(base + created + deleted)!!

        assertTrue(afterDelete.expense(e1)!!.isDeleted)
        assertTrue(afterDelete.netBalances.values.all { it == 0L })
        assertEquals(emptyList<ExpenseRecord>(), afterDelete.activeExpenses)

        val restored = phone.emit(EventPayload.ExpenseRestored(e1, deleted.id))
        val afterRestore = GroupProjector.project(base + created + deleted + restored)!!
        assertFalse(afterRestore.expense(e1)!!.isDeleted)
        assertEquals(600L, afterRestore.netBalances[ALICE])
    }

    @Test
    fun `restore must name the active delete`() {
        val created = phone.emit(EventPayload.ExpenseCreated(e1, dinner))
        val deleted = phone.emit(EventPayload.ExpenseDeleted(e1, created.id))
        val wrongBase = phone.emit(EventPayload.ExpenseRestored(e1, created.id))
        val state = GroupProjector.project(base + created + deleted + wrongBase)!!
        assertTrue(state.expense(e1)!!.isDeleted)
        assertEquals(Change.Rejected(RejectionReason.STALE_BASE), state.history.first().change)
    }

    @Test
    fun `settlements reduce balances and can be deleted`() {
        val created = phone.emit(EventPayload.ExpenseCreated(e1, dinner))
        val s1 = TestIds.settlement(1)
        val recorded = phone.emit(EventPayload.SettlementRecorded(s1, Settlement(BOB, ALICE, 300, LocalDate.of(2026, 12, 2), "cash")))
        val state = GroupProjector.project(base + created + recorded)!!
        assertEquals(mapOf(ALICE to 300L, BOB to 0L, CAROL to -300L), state.netBalances)
        assertEquals(listOf(Debt(CAROL, ALICE, 300)), state.pairwiseDebts)

        val removed = phone.emit(EventPayload.SettlementDeleted(s1, recorded.id))
        val after = GroupProjector.project(base + created + recorded + removed)!!
        assertTrue(after.settlement(s1)!!.isDeleted)
        assertEquals(-300L, after.netBalances[BOB])
    }

    @Test
    fun `invalid and unknown references are rejected visibly and do not affect balances`() {
        val created = phone.emit(EventPayload.ExpenseCreated(e1, dinner))
        val bad = listOf(
            // DAVE was never added to the group.
            phone.emit(EventPayload.ExpenseCreated(TestIds.expense(2), details(100, mapOf(DAVE to 100L), SplitSpec.Equal(setOf(ALICE))))),
            // Payers don't sum to the amount.
            phone.emit(EventPayload.ExpenseCreated(TestIds.expense(3), details(100, mapOf(ALICE to 90L), SplitSpec.Equal(setOf(ALICE))))),
            phone.emit(EventPayload.ExpenseCreated(e1, dinner)),
            phone.emit(EventPayload.ExpenseDeleted(TestIds.expense(99), created.id)),
            phone.emit(EventPayload.SettlementRecorded(TestIds.settlement(1), Settlement(ALICE, ALICE, 5, LocalDate.of(2026, 1, 1), ""))),
            phone.emit(EventPayload.MemberAdded(BOB, "Bob again")),
            phone.emit(EventPayload.GroupRenamed("   ")),
            phone.emit(genesis(name = "Second genesis")),
        )
        val state = GroupProjector.project(base + created + bad)!!

        val reasons = state.history.mapNotNull { (it.change as? Change.Rejected)?.reason }.reversed()
        assertEquals(
            listOf(
                RejectionReason.INVALID_EXPENSE,
                RejectionReason.INVALID_EXPENSE,
                RejectionReason.DUPLICATE_EXPENSE,
                RejectionReason.UNKNOWN_EXPENSE,
                RejectionReason.INVALID_SETTLEMENT,
                RejectionReason.DUPLICATE_MEMBER,
                RejectionReason.INVALID_NAME,
                RejectionReason.DUPLICATE_GROUP_CREATED,
            ),
            reasons,
        )
        assertEquals("Goa trip", state.name)
        assertEquals(mapOf(ALICE to 600L, BOB to -300L, CAROL to -300L), state.netBalances)
        assertEquals("Bob", state.member(BOB)!!.displayName)
    }

    @Test
    fun `member added later in order can still be referenced by an expense`() {
        // Validation uses the final member set (assumption A11), so the result
        // doesn't depend on how events interleave.
        val a = TestAuthor(TestIds.device(1), group, startWallMs = 1_000)
        val b = TestAuthor(TestIds.device(2), group, startWallMs = 1_000)
        val g = a.emit(genesis(), Hlc(1_000, 0))
        val addBob = a.emit(b.joinsAs(BOB, "Bob"), Hlc(1_500, 0))
        val expense = b.emit(EventPayload.ExpenseCreated(e1, details(100, mapOf(ALICE to 100L), SplitSpec.Equal(setOf(ALICE, DAVE)))), Hlc(2_000, 0))
        val addDave = a.emit(EventPayload.MemberAdded(DAVE, "Dave"), Hlc(3_000, 0))
        val state = GroupProjector.project(listOf(g, addBob, expense, addDave))!!
        assertNotNull(state.expense(e1))
        assertEquals(-50L, state.netBalances[DAVE])
    }

    @Test
    fun `later edit by HLC wins even if it arrives first`() {
        val a = TestAuthor(TestIds.device(1), group)
        val b = TestAuthor(TestIds.device(2), group)
        val g = a.emit(genesis(), Hlc(1_000, 0))
        val add = a.emit(b.joinsAs(BOB, "Bob"), Hlc(1_001, 0))
        val created = a.emit(EventPayload.ExpenseCreated(e1, details(100, mapOf(ALICE to 100L), SplitSpec.Equal(setOf(ALICE, BOB)))), Hlc(2_000, 0))
        val editByB = b.emit(EventPayload.ExpenseEdited(e1, created.id, details(300, mapOf(ALICE to 300L), SplitSpec.Equal(setOf(ALICE, BOB)))), Hlc(4_000, 0))
        val editByA = a.emit(EventPayload.ExpenseEdited(e1, created.id, details(200, mapOf(ALICE to 200L), SplitSpec.Equal(setOf(ALICE, BOB)))), Hlc(3_000, 0))

        val s1 = GroupProjector.project(listOf(editByB, editByA, created, add, g))!!
        val s2 = GroupProjector.project(listOf(g, add, created, editByA, editByB))!!
        assertEquals(s1, s2)
        assertEquals(300L, s1.expense(e1)!!.current.amountMinor)
        assertEquals(3, s1.expense(e1)!!.versions.size)
    }

    @Test
    fun `equal HLC is broken by device id`() {
        val a = TestAuthor(TestIds.device(1), group)
        val b = TestAuthor(TestIds.device(2), group)
        val g = a.emit(genesis(), Hlc(1_000, 0))
        val addB = a.emit(b.joinsAs(BOB, "Bob"), Hlc(1_500, 0))
        val created = a.emit(EventPayload.ExpenseCreated(e1, details(100, mapOf(ALICE to 100L), SplitSpec.Equal(setOf(ALICE)))), Hlc(2_000, 0))
        val fromA = a.emit(EventPayload.ExpenseEdited(e1, created.id, details(111, mapOf(ALICE to 111L), SplitSpec.Equal(setOf(ALICE)))), Hlc(5_000, 0))
        val fromB = b.emit(EventPayload.ExpenseEdited(e1, created.id, details(222, mapOf(ALICE to 222L), SplitSpec.Equal(setOf(ALICE)))), Hlc(5_000, 0))
        val state = GroupProjector.project(listOf(g, addB, created, fromB, fromA))!!
        assertEquals(222L, state.expense(e1)!!.current.amountMinor, "device 2 > device 1, so B's edit is applied last")
    }

    @Test
    fun `duplicates are ignored`() {
        val events = base + phone.emit(EventPayload.ExpenseCreated(e1, dinner))
        assertEquals(GroupProjector.project(events), GroupProjector.project(events + events + events.reversed()))
    }

    @Test
    fun `events from another group are ignored`() {
        val other = TestAuthor(TestIds.device(5), TestIds.group(2), startWallMs = 999_999_999)
        val events = base + other.emit(EventPayload.MemberAdded(DAVE, "Dave"))
        val state = GroupProjector.project(events)!!
        assertEquals(group, state.groupId)
        assertNull(state.member(DAVE))
    }
}
