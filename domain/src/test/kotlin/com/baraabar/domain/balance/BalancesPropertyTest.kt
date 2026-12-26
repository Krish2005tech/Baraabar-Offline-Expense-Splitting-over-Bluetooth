package com.baraabar.domain.balance

import com.baraabar.domain.expense.Settlement
import com.baraabar.domain.id.MemberId
import com.baraabar.domain.split.SplitResult
import com.baraabar.domain.split.SplitSpec
import com.baraabar.domain.split.Splitter
import com.baraabar.domain.testing.TestIds
import io.kotest.property.Arb
import io.kotest.property.PropTestConfig
import io.kotest.property.arbitrary.arbitrary
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.long
import io.kotest.property.arbitrary.subsequence
import io.kotest.property.checkAll
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.LocalDate

/**
 * Invariants that must hold for *any* history, checked on thousands of
 * random groups.
 */
class BalancesPropertyTest {
    private val config = PropTestConfig(iterations = 1_000, seed = 42)

    private data class Scenario(
        val members: List<MemberId>,
        val expenses: List<ExpenseEffect>,
        val settlements: List<Settlement>,
    )

    private val scenarios = arbitrary { rs ->
        val n = Arb.int(2..20).bind()
        val members = (1..n).map { TestIds.member(it) }
        val expenseCount = Arb.int(0..30).bind()
        val expenses = (0 until expenseCount).map { i ->
            val amount = Arb.long(1L..10_000_000L).bind()
            val participants = Arb.subsequence(members).bind().ifEmpty { listOf(members.first()) }
            val payers = Arb.subsequence(members).bind().ifEmpty { listOf(members.last()) }
            // Divide the amount among the payers with the splitter too, so multi-payer cases are covered.
            val paid = (Splitter.split(amount, SplitSpec.Equal(payers.toSet()), TestIds.expenseWithFirstByte(i % 256, i)) as SplitResult.Ok).owed
            val owed = (Splitter.split(amount, SplitSpec.Equal(participants.toSet()), TestIds.expenseWithFirstByte((i * 31) % 256, i)) as SplitResult.Ok).owed
            ExpenseEffect(paid.filterValues { it > 0 }, owed)
        }
        val settlementCount = Arb.int(0..10).bind()
        val settlements = (0 until settlementCount).mapNotNull {
            val from = members[rs.random.nextInt(n)]
            val to = members[rs.random.nextInt(n)]
            if (from == to) null else Settlement(from, to, Arb.long(1L..1_000_000L).bind(), LocalDate.of(2026, 1, 1), "")
        }
        Scenario(members, expenses, settlements)
    }

    @Test
    fun `net balances always sum to zero`(): Unit = runBlocking {
        checkAll(config, scenarios) { s ->
            assertEquals(0L, Balances.net(s.members, s.expenses, s.settlements).values.sum())
        }
    }

    @Test
    fun `pairwise debts agree exactly with net balances`(): Unit = runBlocking {
        checkAll(config, scenarios) { s ->
            val net = Balances.net(s.members, s.expenses, s.settlements)
            val fromPairs = s.members.associateWith { 0L }.toMutableMap()
            for (d in Balances.pairwise(s.expenses, s.settlements)) {
                fromPairs[d.to] = fromPairs.getValue(d.to) + d.amountMinor
                fromPairs[d.from] = fromPairs.getValue(d.from) - d.amountMinor
            }
            assertEquals(net, fromPairs.toSortedMap())
        }
    }

    @Test
    fun `simplified payments settle everyone in at most n-1 steps`(): Unit = runBlocking {
        checkAll(config, scenarios) { s ->
            val net = Balances.net(s.members, s.expenses, s.settlements)
            val payments = DebtSimplifier.simplify(net)
            val nonZero = net.values.count { it != 0L }
            assertTrue(payments.size <= maxOf(0, nonZero - 1), "${payments.size} payments for $nonZero non-zero balances")

            val after = net.toMutableMap()
            for (p in payments) {
                // A payer always owes, and a receiver is always owed, at the time of payment.
                assertTrue(after.getValue(p.from) < 0 && after.getValue(p.to) > 0)
                after[p.from] = after.getValue(p.from) + p.amountMinor
                after[p.to] = after.getValue(p.to) - p.amountMinor
            }
            assertTrue(after.values.all { it == 0L })
        }
    }

    @Test
    fun `balances do not depend on the order of history`(): Unit = runBlocking {
        checkAll(config, scenarios) { s ->
            val forward = Balances.net(s.members, s.expenses, s.settlements)
            val reversed = Balances.net(s.members.reversed(), s.expenses.reversed(), s.settlements.reversed())
            assertEquals(forward, reversed)
        }
    }
}
