package com.baraabar.data

import android.database.sqlite.SQLiteConstraintException
import app.cash.turbine.test
import com.baraabar.data.db.EventEntity
import com.baraabar.data.repository.CommandError
import com.baraabar.data.repository.CommandResult
import com.baraabar.sync.log.deviceId
import com.baraabar.domain.balance.Debt
import com.baraabar.crypto.GroupKeys
import com.baraabar.domain.event.DecodeResult
import com.baraabar.domain.event.EventCodec
import com.baraabar.domain.id.Blob
import com.baraabar.domain.id.KeyIds
import com.baraabar.domain.event.EventPayload
import com.baraabar.domain.expense.Category
import com.baraabar.domain.expense.ExpenseDetails
import com.baraabar.domain.expense.ExpenseError
import com.baraabar.domain.expense.Settlement
import com.baraabar.domain.id.EventId
import com.baraabar.domain.id.GroupId
import com.baraabar.domain.id.MemberId
import com.baraabar.domain.projection.Change
import com.baraabar.domain.split.SplitSpec
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDate

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GroupRepositoryTest {
    private val data = TestData.inMemory()
    private val repo = data.repo

    @After
    fun close() = data.db.close()

    private fun dinner(amount: Long, payer: MemberId, participants: Set<MemberId>) = ExpenseDetails(
        description = "  Dinner  ",
        amountMinor = amount,
        payers = mapOf(payer to amount),
        split = SplitSpec.Equal(participants),
        category = Category.FOOD,
        date = LocalDate.of(2026, 12, 20),
        note = "",
    )

    private suspend fun groupWithThree(): Triple<GroupId, List<MemberId>, MemberId> {
        val g = repo.createGroup("Goa trip", "Alice").value()
        val me = repo.observeGroup(g).first()!!.myMemberId!!
        val bob = repo.addMember(g, "Bob").value()
        val carol = repo.addMember(g, "Carol").value()
        return Triple(g, listOf(me, bob, carol), me)
    }

    @Test
    fun `create group makes the user its first member`() = runTest {
        val g = repo.createGroup("  Goa trip ", " Alice ").value()
        val snapshot = repo.observeGroup(g).first()!!
        assertEquals("Goa trip", snapshot.state.name)
        assertEquals(listOf("Alice"), snapshot.state.members.map { it.displayName })
        assertEquals(snapshot.state.createdBy, snapshot.myMemberId)
        assertEquals("INR", snapshot.state.currency.code)

        val summary = repo.observeGroups().first().single()
        assertEquals(g, summary.groupId)
        assertEquals(0L, summary.myBalanceMinor)
    }

    @Test
    fun `full lifecycle - add, edit, delete, restore, settle`() = runTest {
        val (g, members, alice) = groupWithThree()
        val (_, bob, carol) = members
        val everyone = members.toSet()

        val e = repo.addExpense(g, dinner(900, alice, everyone)).value()
        var state = repo.observeGroup(g).first()!!.state
        assertEquals("Dinner", state.expense(e)!!.current.description) // trimmed
        assertEquals(600L, state.netBalances[alice])

        repo.editExpense(g, e, dinner(1200, alice, everyone)).value()
        state = repo.observeGroup(g).first()!!.state
        assertEquals(listOf(900L, 1200L), state.expense(e)!!.versions.map { it.details.amountMinor })
        assertEquals(mapOf(alice to 800L, bob to -400L, carol to -400L), state.netBalances)

        repo.deleteExpense(g, e).value()
        state = repo.observeGroup(g).first()!!.state
        assertTrue(state.netBalances.values.all { it == 0L })

        repo.restoreExpense(g, e).value()
        state = repo.observeGroup(g).first()!!.state
        assertEquals(800L, state.netBalances[alice])

        val s = repo.recordSettlement(g, Settlement(bob, alice, 150, LocalDate.of(2026, 12, 21), " UPI ")).value()
        state = repo.observeGroup(g).first()!!.state
        assertEquals("UPI", state.settlement(s)!!.settlement.note)
        assertEquals(-250L, state.netBalances[bob])
        assertEquals(listOf(Debt(carol, alice, 400), Debt(bob, alice, 250)), state.simplifiedDebts)

        repo.deleteSettlement(g, s).value()
        state = repo.observeGroup(g).first()!!.state
        assertEquals(-400L, state.netBalances[bob])

        val kinds = state.history.reversed().map { it.change::class.simpleName }
        assertEquals(
            listOf(
                "GroupCreated", "MemberAdded", "MemberAdded", "ExpenseAdded", "ExpenseEdited",
                "ExpenseDeleted", "ExpenseRestored", "SettlementRecorded", "SettlementDeleted",
            ),
            kinds,
        )
    }

    @Test
    fun `observers receive new state after a write`() = runTest {
        val (g, members, alice) = groupWithThree()
        repo.observeGroup(g).test {
            assertEquals(0, awaitItem()!!.state.activeExpenses.size)
            repo.addExpense(g, dinner(300, alice, members.toSet())).value()
            assertEquals(1, awaitItem()!!.state.activeExpenses.size)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `invalid commands are rejected and write nothing`() = runTest {
        val (g, members, alice) = groupWithThree()
        val before = data.db.events().count(g.hex)
        val stranger = MemberId("ff".repeat(16))

        val bad = repo.addExpense(g, dinner(900, alice, setOf(stranger)))
        assertEquals(CommandResult.Rejected(CommandError.InvalidExpense(listOf(ExpenseError.UnknownMember(stranger)))), bad)
        assertEquals(CommandResult.Rejected(CommandError.InvalidName), repo.addMember(g, "   "))
        assertEquals(CommandResult.Rejected(CommandError.InvalidName), repo.renameGroup(g, "x".repeat(61)))
        assertEquals(CommandResult.Rejected(CommandError.GroupNotFound), repo.addMember(GroupId("00".repeat(16)), "Zed"))

        val e = repo.addExpense(g, dinner(900, alice, members.toSet())).value()
        repo.deleteExpense(g, e).value()
        assertEquals(CommandResult.Rejected(CommandError.AlreadyDeleted), repo.deleteExpense(g, e))
        assertEquals(CommandResult.Rejected(CommandError.ExpenseIsDeleted), repo.editExpense(g, e, dinner(1, alice, setOf(alice))))
        repo.restoreExpense(g, e).value()
        assertEquals(CommandResult.Rejected(CommandError.NotDeleted), repo.restoreExpense(g, e))
        assertTrue(repo.recordSettlement(g, Settlement(alice, alice, 5, LocalDate.now(), "")) is CommandResult.Rejected)

        // Only the three successful writes (add, delete, restore) were stored.
        assertEquals(before + 3, data.db.events().count(g.hex))
    }

    @Test
    fun `local events form a gapless hash chain with increasing HLC even if the clock goes back`() = runTest {
        val (g, members, alice) = groupWithThree()
        data.wall.now -= 3_600_000 // the user moves the clock back an hour
        repeat(5) { repo.addExpense(g, dinner(100L + it, alice, members.toSet())).value() }

        val rows = data.db.events().forGroup(g.hex).sortedBy { it.seq }
        val events = data.events(g)
        assertEquals((1L..8L).toList(), events.map { it.seq })
        assertNull(events.first().body.prev)
        events.zipWithNext { a, b ->
            assertEquals(a.id, b.body.prev)
            assertTrue("HLC must increase: ${a.hlc} -> ${b.hlc}", b.hlc > a.hlc)
        }
        // Each stored event's signed body hashes to its ID.
        rows.forEach { assertEquals(EventId(it.eventId), EventCodec.idOf((EventCodec.decode(it.body) as DecodeResult.Ok).body)) }
    }

    @Test
    fun `concurrent commands never reuse a sequence number`() = runTest {
        val (g, members, alice) = groupWithThree()
        val results = (1..30).map { i ->
            async { repo.addExpense(g, dinner(100L * i, alice, members.toSet())) }
        }.awaitAll()
        assertTrue(results.all { it is CommandResult.Ok })
        val seqs = data.db.events().forGroup(g.hex).map { it.seq }.sorted()
        assertEquals((1L..33L).toList(), seqs)
    }

    @Test
    fun `tampered rows are excluded and counted`() = runTest {
        val (g, members, alice) = groupWithThree()
        val e = repo.addExpense(g, dinner(900, alice, members.toSet())).value()
        val original = data.db.events().forGroup(g.hex).maxBy { it.seq }

        // Write a forged row: someone else's bytes under a made-up ID.
        val forgedBody = original.body.copyOf().also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() }
        data.db.events().insert(
            EventEntity(
                eventId = "ee".repeat(32), groupId = g.hex, author = original.author, seq = 99,
                hlcWallMs = original.hlcWallMs, hlcCounter = original.hlcCounter + 1, type = original.type,
                body = forgedBody, storedAtMs = 0,
            ),
        )
        val snapshot = repo.observeGroup(g).first()!!
        assertEquals(1, snapshot.corruptRows)
        assertEquals(1, snapshot.state.activeExpenses.size)
        assertEquals(e, snapshot.state.activeExpenses.single().id)
    }

    @Test
    fun `database rejects a second event with the same author and seq`() = runTest {
        val (g, _, _) = groupWithThree()
        val row = data.db.events().forGroup(g.hex).first { it.seq == 2L }
        try {
            data.db.events().insert(
                EventEntity("cd".repeat(32), row.groupId, row.author, row.seq, row.hlcWallMs, row.hlcCounter, row.type, row.body, 0),
            )
            fail("expected a constraint violation")
        } catch (expected: SQLiteConstraintException) {
            // A fork in one device's log is impossible to store.
        }
    }

    @Test
    fun `groups list shows my balance and orders by latest activity`() = runTest {
        val (g1, members, alice) = groupWithThree()
        data.wall.now += 10_000
        val g2 = repo.createGroup("Flat", "Alice").value()
        repo.addExpense(g1, dinner(900, alice, members.toSet())).value()

        val groups = repo.observeGroups().first()
        assertEquals(listOf(g1, g2), groups.map { it.groupId })
        assertEquals(600L, groups.first().myBalanceMinor)
        assertEquals(1, groups.first().activeExpenseCount)
    }

    @Test
    fun `state and identity survive closing and reopening the database`() = runTest {
        val file = "reopen-test.db"
        TestData.context().deleteDatabase(file)
        val first = TestData.onDisk(file)
        val g = first.repo.createGroup("Goa trip", "Alice").value()
        val alice = first.repo.observeGroup(g).first()!!.myMemberId!!
        first.repo.addExpense(g, dinner(500, alice, setOf(alice))).value()
        val device = first.identity.deviceId()
        val stateBefore = first.repo.observeGroup(g).first()!!.state
        first.db.close()

        val second = TestData.onDisk(file, MutableWallClock(first.wall.now - 86_400_000)) // and the clock went back a day
        assertEquals(device, second.identity.deviceId())
        assertEquals(stateBefore, second.repo.observeGroup(g).first()!!.state)

        // The restarted clock continues after the stored events, not from its own wall time.
        second.repo.renameGroup(g, "Goa 2026").value()
        val events = second.events(g)
        assertTrue(events.last().hlc > events[events.size - 2].hlc)
        assertEquals(3L, events.last().seq)
        second.db.close()
        TestData.context().deleteDatabase(file)
    }

    @Test
    fun `stored events are signed by this device and the group id is bound to its key`() = runTest {
        val g = repo.createGroup("Goa trip", "Alice").value()
        val row = data.db.events().forGroup(g.hex).single()
        val decoded = EventCodec.decode(row.body) as DecodeResult.Ok
        val key = data.identity.signer().publicKey
        assertTrue(EventCodec.verify(decoded, key))
        assertEquals(KeyIds.deviceId(key), decoded.event.author)
        val genesis = decoded.event.payload as EventPayload.GroupCreated
        assertEquals(g, KeyIds.groupId(key, genesis.groupNonce.toBytes()))
        // The secret is in the keyring, wrapped; the log holds only its commitment.
        val secret = data.keyring.secrets().getValue(g).getValue(0)
        assertEquals(Blob.of(GroupKeys.commitment(secret.toBytes())), genesis.secretCommitment)
        assertFalse(data.db.keyring().secrets().single().wrapped.toList().windowed(8).contains(secret.toBytes().copyOf(8).toList()))
        assertFalse(repo.observeGroup(g).first()!!.state.history.single().change is Change.Rejected)
    }
}
