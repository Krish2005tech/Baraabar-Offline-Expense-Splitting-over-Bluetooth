package com.baraabar.domain.balance

import com.baraabar.domain.expense.Settlement
import com.baraabar.domain.testing.ALICE
import com.baraabar.domain.testing.BOB
import com.baraabar.domain.testing.CAROL
import com.baraabar.domain.testing.DAVE
import com.baraabar.domain.testing.TestIds
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.LocalDate

class BalancesTest {
    private val day = LocalDate.of(2026, 12, 1)
    private fun settle(from: com.baraabar.domain.id.MemberId, to: com.baraabar.domain.id.MemberId, amount: Long) =
        Settlement(from, to, amount, day, "")

    @Test
    fun `single payer equal split`() {
        // Alice pays 900 for three people.
        val dinner = ExpenseEffect(paid = mapOf(ALICE to 900L), owed = mapOf(ALICE to 300L, BOB to 300L, CAROL to 300L))
        val net = Balances.net(listOf(ALICE, BOB, CAROL), listOf(dinner), emptyList())
        assertEquals(mapOf(ALICE to 600L, BOB to -300L, CAROL to -300L), net)
        assertEquals(
            listOf(Debt(BOB, ALICE, 300), Debt(CAROL, ALICE, 300)),
            Balances.pairwise(listOf(dinner), emptyList()).sortedBy { it.from },
        )
    }

    @Test
    fun `members with no activity have zero balance`() {
        val net = Balances.net(listOf(ALICE, BOB, DAVE), emptyList(), emptyList())
        assertEquals(mapOf(ALICE to 0L, BOB to 0L, DAVE to 0L), net)
    }

    @Test
    fun `multiple payers`() {
        // Alice paid 600 and Bob paid 300 of a 900 bill split three ways.
        val e = ExpenseEffect(paid = mapOf(ALICE to 600L, BOB to 300L), owed = mapOf(ALICE to 300L, BOB to 300L, CAROL to 300L))
        assertEquals(mapOf(ALICE to 300L, BOB to 0L, CAROL to -300L), Balances.net(listOf(ALICE, BOB, CAROL), listOf(e), emptyList()))
        assertEquals(listOf(Debt(CAROL, ALICE, 300)), Balances.pairwise(listOf(e), emptyList()))
    }

    @Test
    fun `full and partial settlements reduce debts`() {
        val e = ExpenseEffect(paid = mapOf(ALICE to 1000L), owed = mapOf(ALICE to 500L, BOB to 500L))
        val partial = listOf(settle(BOB, ALICE, 200))
        assertEquals(mapOf(ALICE to 300L, BOB to -300L), Balances.net(listOf(ALICE, BOB), listOf(e), partial))
        assertEquals(listOf(Debt(BOB, ALICE, 300)), Balances.pairwise(listOf(e), partial))

        val full = partial + settle(BOB, ALICE, 300)
        assertEquals(mapOf(ALICE to 0L, BOB to 0L), Balances.net(listOf(ALICE, BOB), listOf(e), full))
        assertEquals(emptyList<Debt>(), Balances.pairwise(listOf(e), full))
    }

    @Test
    fun `overpaying a settlement flips the direction`() {
        val e = ExpenseEffect(paid = mapOf(ALICE to 1000L), owed = mapOf(ALICE to 500L, BOB to 500L))
        val over = listOf(settle(BOB, ALICE, 700))
        assertEquals(listOf(Debt(ALICE, BOB, 200)), Balances.pairwise(listOf(e), over))
    }

    @Test
    fun `opposite debts between a pair are netted`() {
        val e1 = ExpenseEffect(paid = mapOf(ALICE to 1000L), owed = mapOf(BOB to 1000L))
        val e2 = ExpenseEffect(paid = mapOf(BOB to 400L), owed = mapOf(ALICE to 400L))
        assertEquals(listOf(Debt(BOB, ALICE, 600)), Balances.pairwise(listOf(e1, e2), emptyList()))
    }

    @Test
    fun `debt validates its fields`() {
        assertThrows<IllegalArgumentException> { Debt(ALICE, BOB, 0) }
        assertThrows<IllegalArgumentException> { Debt(ALICE, ALICE, 10) }
    }
}

class DebtSimplifierTest {
    private fun m(n: Int) = TestIds.member(n)

    private fun applyAll(net: Map<com.baraabar.domain.id.MemberId, Long>, debts: List<Debt>): Map<com.baraabar.domain.id.MemberId, Long> {
        val b = net.toMutableMap()
        for (d in debts) {
            b[d.from] = b.getValue(d.from) + d.amountMinor
            b[d.to] = b.getValue(d.to) - d.amountMinor
        }
        return b
    }

    @Test
    fun `chain of debts collapses`() {
        // Bob owes Alice 100 and Carol owes Bob 100: Carol can pay Alice directly.
        val net = mapOf(ALICE to 100L, BOB to 0L, CAROL to -100L)
        assertEquals(listOf(Debt(CAROL, ALICE, 100)), DebtSimplifier.simplify(net))
    }

    @Test
    fun `settled group needs no payments`() {
        assertEquals(emptyList<Debt>(), DebtSimplifier.simplify(mapOf(ALICE to 0L, BOB to 0L)))
    }

    @Test
    fun `largest debtor pays largest creditor first`() {
        val net = mapOf(ALICE to 500L, BOB to 200L, CAROL to -600L, DAVE to -100L)
        assertEquals(
            listOf(Debt(CAROL, ALICE, 500), Debt(CAROL, BOB, 100), Debt(DAVE, BOB, 100)),
            DebtSimplifier.simplify(net),
        )
    }

    @Test
    fun `ties are broken by smallest member id`() {
        val net = mapOf(m(1) to 100L, m(2) to 100L, m(3) to -100L, m(4) to -100L)
        assertEquals(listOf(Debt(m(3), m(1), 100), Debt(m(4), m(2), 100)), DebtSimplifier.simplify(net))
    }

    @Test
    fun `greedy is not always minimal - documented counterexample`() {
        // Balances {-4, -5, +5, -4, +8}. The minimum is 3 payments
        // (m2 pays m3 5, m1 pays m5 4, m4 pays m5 4), because {-5, +5} and
        // {-4, -4, +8} each sum to zero. Greedy pairs the largest amounts
        // first and needs 4 (still within the n-1 = 4 bound).
        val net = mapOf(m(1) to -4L, m(2) to -5L, m(3) to 5L, m(4) to -4L, m(5) to 8L)
        val payments = DebtSimplifier.simplify(net)
        assertEquals(4, payments.size)
        assertTrue(applyAll(net, payments).values.all { it == 0L })
    }

    @Test
    fun `rejects balances that do not sum to zero`() {
        assertThrows<IllegalArgumentException> { DebtSimplifier.simplify(mapOf(ALICE to 1L)) }
    }
}
