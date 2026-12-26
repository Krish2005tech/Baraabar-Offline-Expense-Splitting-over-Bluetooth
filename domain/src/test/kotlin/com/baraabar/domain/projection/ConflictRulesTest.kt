package com.baraabar.domain.projection

import com.baraabar.domain.event.Event
import com.baraabar.domain.event.EventPayload
import com.baraabar.domain.expense.ExpenseDetails
import com.baraabar.domain.split.SplitSpec
import com.baraabar.domain.testing.ALICE
import com.baraabar.domain.testing.BOB
import com.baraabar.domain.testing.TestAuthor
import com.baraabar.domain.testing.TestIds
import com.baraabar.domain.testing.details
import com.baraabar.domain.testing.genesis
import com.baraabar.domain.time.Hlc
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Concurrency rules. "Concurrent" means neither device had seen the other's
 * change; the tests model this with two authors whose edits name the same `base`.
 */
class ConflictRulesTest {
    private val group = TestIds.group(1)
    private val phoneA = TestAuthor(TestIds.device(1), group)
    private val phoneB = TestAuthor(TestIds.device(2), group)
    private val e1 = TestIds.expense(1)

    private fun amount(v: Long): ExpenseDetails = details(v, mapOf(ALICE to v), SplitSpec.Equal(setOf(ALICE, BOB)))

    private val g = phoneA.emit(genesis(), Hlc(1_000, 0))
    private val addBob = phoneA.emit(EventPayload.MemberAdded(BOB, "Bob"), Hlc(1_001, 0))
    private val created = phoneA.emit(EventPayload.ExpenseCreated(e1, amount(100)), Hlc(2_000, 0))
    private val base = listOf(g, addBob, created)

    private fun project(vararg extra: Event) = GroupProjector.project(base + extra)!!

    @Test
    fun `concurrent edits - later HLC wins, the loser is kept and the conflict is visible`() {
        val editA = phoneA.emit(EventPayload.ExpenseEdited(e1, created.id, amount(200)), Hlc(3_000, 0))
        val editB = phoneB.emit(EventPayload.ExpenseEdited(e1, created.id, amount(300)), Hlc(3_500, 0))

        val state = project(editB, editA)
        val expense = state.expense(e1)!!
        assertEquals(300L, expense.current.amountMinor)
        assertEquals(listOf(100L, 200L, 300L), expense.versions.map { it.details.amountMinor })
        assertEquals(listOf(EditConflict(winner = editB.id, loser = editA.id)), expense.conflicts)

        val change = state.history.first { it.eventId == editB.id }.change as Change.ExpenseEdited
        assertEquals(editA.id, change.replacedConcurrentEdit)
    }

    @Test
    fun `sequential edits are not conflicts`() {
        val edit1 = phoneA.emit(EventPayload.ExpenseEdited(e1, created.id, amount(200)), Hlc(3_000, 0))
        val edit2 = phoneB.emit(EventPayload.ExpenseEdited(e1, edit1.id, amount(300)), Hlc(4_000, 0))
        val expense = project(edit1, edit2).expense(e1)!!
        assertFalse(expense.hasConflict)
        assertEquals(300L, expense.current.amountMinor)
    }

    @Test
    fun `equal timestamps are decided by device id`() {
        val editA = phoneA.emit(EventPayload.ExpenseEdited(e1, created.id, amount(200)), Hlc(3_000, 0))
        val editB = phoneB.emit(EventPayload.ExpenseEdited(e1, created.id, amount(300)), Hlc(3_000, 0))
        val expense = project(editA, editB).expense(e1)!!
        assertEquals(300L, expense.current.amountMinor, "device 2 sorts after device 1")
        assertEquals(EditConflict(winner = editB.id, loser = editA.id), expense.conflicts.single())
    }

    @Test
    fun `delete wins over a concurrent edit that is later in time`() {
        val delete = phoneA.emit(EventPayload.ExpenseDeleted(e1, created.id), Hlc(3_000, 0))
        val edit = phoneB.emit(EventPayload.ExpenseEdited(e1, created.id, amount(999)), Hlc(9_000, 0))

        val state = project(edit, delete)
        val expense = state.expense(e1)!!
        assertTrue(expense.isDeleted)
        assertTrue(state.netBalances.values.all { it == 0L })
        // The edit isn't lost: it's the content that comes back on restore.
        assertEquals(999L, expense.current.amountMinor)
        val change = state.history.first { it.eventId == edit.id }.change as Change.ExpenseEdited
        assertTrue(change.whileDeleted)
    }

    @Test
    fun `delete wins over a concurrent edit that is earlier in time`() {
        val edit = phoneB.emit(EventPayload.ExpenseEdited(e1, created.id, amount(999)), Hlc(3_000, 0))
        val delete = phoneA.emit(EventPayload.ExpenseDeleted(e1, created.id), Hlc(4_000, 0))
        val state = project(delete, edit)
        assertTrue(state.expense(e1)!!.isDeleted)
        val change = state.history.first { it.eventId == delete.id }.change as Change.ExpenseDeleted
        assertTrue(change.concurrentEdit, "the deleter hadn't seen the edit")
    }

    @Test
    fun `explicit restore brings back the winning version`() {
        val delete = phoneA.emit(EventPayload.ExpenseDeleted(e1, created.id), Hlc(3_000, 0))
        val edit = phoneB.emit(EventPayload.ExpenseEdited(e1, created.id, amount(999)), Hlc(4_000, 0))
        val restore = phoneA.emit(EventPayload.ExpenseRestored(e1, delete.id), Hlc(5_000, 0))
        val state = project(delete, edit, restore)
        val expense = state.expense(e1)!!
        assertFalse(expense.isDeleted)
        assertEquals(999L, expense.current.amountMinor)
        // 999 split two ways: offset 0 gives Alice the extra paisa (she owes 500, Bob 499).
        // She paid 999, so her balance is 999 - 500.
        assertEquals(499L, state.netBalances[ALICE])
    }

    @Test
    fun `two concurrent deletes need two restores`() {
        val deleteA = phoneA.emit(EventPayload.ExpenseDeleted(e1, created.id), Hlc(3_000, 0))
        val deleteB = phoneB.emit(EventPayload.ExpenseDeleted(e1, created.id), Hlc(3_100, 0))
        val restoreA = phoneA.emit(EventPayload.ExpenseRestored(e1, deleteA.id), Hlc(4_000, 0))

        val afterOne = project(deleteA, deleteB, restoreA)
        assertTrue(afterOne.expense(e1)!!.isDeleted, "B's delete is still active")
        assertEquals(deleteB.id, afterOne.expense(e1)!!.deleteEventId)
        assertTrue(afterOne.history.none { it.change is Change.Rejected }, "concurrent deletes are not errors")

        val restoreB = phoneB.emit(EventPayload.ExpenseRestored(e1, deleteB.id), Hlc(5_000, 0))
        assertFalse(project(deleteA, deleteB, restoreA, restoreB).expense(e1)!!.isDeleted)
    }

    @Test
    fun `restoring an already restored delete is rejected as stale`() {
        val delete = phoneA.emit(EventPayload.ExpenseDeleted(e1, created.id), Hlc(3_000, 0))
        val restore1 = phoneA.emit(EventPayload.ExpenseRestored(e1, delete.id), Hlc(4_000, 0))
        val restore2 = phoneB.emit(EventPayload.ExpenseRestored(e1, delete.id), Hlc(4_100, 0))
        val delete2 = phoneA.emit(EventPayload.ExpenseDeleted(e1, created.id), Hlc(5_000, 0))
        val restore3 = phoneB.emit(EventPayload.ExpenseRestored(e1, delete.id), Hlc(6_000, 0))
        val state = project(delete, restore1, restore2, delete2, restore3)
        assertEquals(Change.Rejected(RejectionReason.NOT_DELETED), state.history.first { it.eventId == restore2.id }.change)
        assertEquals(Change.Rejected(RejectionReason.STALE_BASE), state.history.first { it.eventId == restore3.id }.change)
        assertTrue(state.expense(e1)!!.isDeleted)
    }

    @Test
    fun `concurrent settlement deletes are both accepted`() {
        val s1 = TestIds.settlement(1)
        val rec = phoneA.emit(
            EventPayload.SettlementRecorded(s1, com.baraabar.domain.expense.Settlement(BOB, ALICE, 10, java.time.LocalDate.of(2026, 1, 1), "")),
            Hlc(3_000, 0),
        )
        val delA = phoneA.emit(EventPayload.SettlementDeleted(s1, rec.id), Hlc(4_000, 0))
        val delB = phoneB.emit(EventPayload.SettlementDeleted(s1, rec.id), Hlc(4_000, 0))
        val state = project(rec, delA, delB)
        assertTrue(state.settlement(s1)!!.isDeleted)
        assertTrue(state.history.none { it.change is Change.Rejected })
    }

    @Test
    fun `an edit that arrives before its expense is rejected until the expense arrives`() {
        val edit = phoneB.emit(EventPayload.ExpenseEdited(e1, created.id, amount(200)), Hlc(3_000, 0))
        val partial = GroupProjector.project(listOf(g, addBob, edit))!!
        assertNull(partial.expense(e1))
        assertEquals(Change.Rejected(RejectionReason.UNKNOWN_EXPENSE), partial.history.first().change)

        // Rejection isn't stored; it's recomputed. Once the create arrives, the edit applies.
        val complete = GroupProjector.project(listOf(g, addBob, edit, created))!!
        assertEquals(200L, complete.expense(e1)!!.current.amountMinor)
        assertTrue(complete.history.none { it.change is Change.Rejected })
    }
}
