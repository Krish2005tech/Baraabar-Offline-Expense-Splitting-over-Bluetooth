package com.baraabar.domain.projection

import com.baraabar.domain.event.Event
import com.baraabar.domain.event.EventPayload
import com.baraabar.domain.expense.Settlement
import com.baraabar.domain.id.EventId
import com.baraabar.domain.id.ExpenseId
import com.baraabar.domain.id.MemberId
import com.baraabar.domain.split.SplitSpec
import com.baraabar.domain.testing.TestAuthor
import com.baraabar.domain.testing.TestIds
import com.baraabar.domain.testing.details
import com.baraabar.domain.testing.genesis
import com.baraabar.domain.time.Hlc
import io.kotest.property.Arb
import io.kotest.property.PropTestConfig
import io.kotest.property.arbitrary.arbitrary
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.long
import io.kotest.property.checkAll
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.time.LocalDate
import kotlin.random.Random

/**
 * The convergence guarantee: the projected state depends only on the *set*
 * of events. Shuffling, duplicating or regrouping them must never change it.
 */
class GroupProjectorPropertyTest {
    private val config = PropTestConfig(iterations = 300, seed = 7)
    private val group = TestIds.group(1)

    /**
     * Random history written by 1–4 devices with overlapping clocks. It mixes
     * valid and invalid commands, so rejections are covered too.
     */
    private val histories = arbitrary { rs ->
        val rnd = rs.random
        val deviceCount = Arb.int(1..4).bind()
        val authors = (1..deviceCount).map { TestAuthor(TestIds.device(it), group) }
        val members = mutableListOf(TestIds.member(1))
        val expenses = mutableListOf<Pair<ExpenseId, EventId>>()
        val deletes = mutableListOf<Pair<ExpenseId, EventId>>()
        val events = mutableListOf<Event>()
        var wall = 1_000L

        fun hlc(): Hlc {
            // Clocks overlap and sometimes collide, so the device ID tie-break matters.
            wall += rnd.nextLong(0, 3)
            return Hlc(wall, rnd.nextInt(0, 2))
        }

        events += authors[0].emit(genesis(creator = members[0]), Hlc(500, 0))
        // Every other device joins as its own member, so its events count.
        for (i in 1 until authors.size) {
            val m = TestIds.member(members.size + 1)
            members += m
            events += authors[0].emit(authors[i].joinsAs(m, "Member ${members.size}"), Hlc(500, i))
        }
        repeat(Arb.int(0..40).bind()) {
            val author = authors[rnd.nextInt(authors.size)]
            val payload: EventPayload = when (rnd.nextInt(10)) {
                0, 1 -> {
                    val m = TestIds.member(members.size + 1)
                    members += m
                    EventPayload.MemberAdded(m, "Member ${members.size}")
                }
                2, 3, 4 -> {
                    val id = TestIds.expense(1000 + events.size)
                    val payer = members.random(rnd)
                    val participants = members.shuffled(rnd).take(rnd.nextInt(1, members.size + 1)).toSet()
                    val amount = Arb.long(1L..1_000_000L).bind()
                    EventPayload.ExpenseCreated(id, details(amount, mapOf(payer to amount), SplitSpec.Equal(participants)))
                }
                5 -> expenses.randomOrNull(rnd)?.let { (id, base) ->
                    val amount = rnd.nextLong(1, 50_000)
                    EventPayload.ExpenseEdited(id, base, details(amount, mapOf(members.random(rnd) to amount), SplitSpec.Equal(members.toSet())))
                } ?: EventPayload.GroupRenamed("Renamed")
                6 -> expenses.randomOrNull(rnd)?.let { (id, base) -> EventPayload.ExpenseDeleted(id, base) }
                    ?: EventPayload.GroupRenamed("")
                7 -> deletes.randomOrNull(rnd)?.let { (id, base) -> EventPayload.ExpenseRestored(id, base) }
                    ?: EventPayload.GroupRenamed("Again")
                else -> {
                    val from = members.random(rnd)
                    val to = members.random(rnd)
                    EventPayload.SettlementRecorded(
                        TestIds.settlement(events.size),
                        Settlement(from, to, rnd.nextLong(1, 10_000), LocalDate.of(2026, 1, 1), ""),
                    )
                }
            }
            val event = author.emit(payload, hlc())
            when (payload) {
                is EventPayload.ExpenseCreated -> expenses += payload.expenseId to event.id
                is EventPayload.ExpenseEdited -> expenses += payload.expenseId to event.id
                is EventPayload.ExpenseDeleted -> deletes += payload.expenseId to event.id
                else -> Unit
            }
            events += event
        }
        events.toList()
    }

    @Test
    fun `any arrival order gives the same state`(): Unit = runBlocking {
        checkAll(config, histories, Arb.long()) { events, seed ->
            val expected = GroupProjector.project(events)
            val shuffled = events.shuffled(Random(seed))
            assertEquals(expected, GroupProjector.project(shuffled))
        }
    }

    @Test
    fun `duplicated events give the same state`(): Unit = runBlocking {
        checkAll(config, histories, Arb.long()) { events, seed ->
            val rnd = Random(seed)
            val withDuplicates = (events + events.filter { rnd.nextBoolean() }).shuffled(rnd)
            assertEquals(GroupProjector.project(events), GroupProjector.project(withDuplicates))
        }
    }

    @Test
    fun `balances always sum to zero for any history`(): Unit = runBlocking {
        checkAll(config, histories) { events ->
            val state = GroupProjector.project(events)!!
            assertEquals(0L, state.netBalances.values.sum())
            val viaPairs = HashMap<MemberId, Long>()
            for (d in state.pairwiseDebts) {
                viaPairs.merge(d.to, d.amountMinor, Long::plus)
                viaPairs.merge(d.from, -d.amountMinor, Long::plus)
            }
            assertEquals(state.netBalances.filterValues { it != 0L }, viaPairs.filterValues { it != 0L })
        }
    }

    @Test
    fun `two phones that hold the same events in different batches agree`(): Unit = runBlocking {
        checkAll(config, histories, Arb.long()) { events, seed ->
            val rnd = Random(seed)
            // Phone 1 received the events as batch A then batch B; phone 2 as B then A.
            val (a, b) = events.partition { rnd.nextBoolean() }
            assertEquals(GroupProjector.project(a + b), GroupProjector.project(b + a))
        }
    }
}
