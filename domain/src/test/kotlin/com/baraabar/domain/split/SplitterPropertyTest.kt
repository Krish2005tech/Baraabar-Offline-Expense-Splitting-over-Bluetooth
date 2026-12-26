package com.baraabar.domain.split

import com.baraabar.domain.id.ExpenseId
import com.baraabar.domain.id.MemberId
import com.baraabar.domain.policy.Policy
import com.baraabar.domain.testing.TestIds
import io.kotest.property.Arb
import io.kotest.property.PropTestConfig
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.list
import io.kotest.property.arbitrary.long
import io.kotest.property.checkAll
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SplitterPropertyTest {
    private val config = PropTestConfig(iterations = 2_000, seed = 20261226)

    private val amounts = Arb.long(1L..Policy.maxAmountMinor)
    private val seeds = Arb.int(0..255)

    private fun members(n: Int): List<MemberId> = (1..n).map { TestIds.member(it * 7919) }

    @Test
    fun `shares always add up to the amount and differ from the exact share by less than one unit`(): Unit = runBlocking {
        checkAll(config, amounts, Arb.list(Arb.int(0..Policy.maxShareWeight), 1..20), seeds) { amount, rawWeights, seed ->
            val weights = if (rawWeights.all { it == 0 }) rawWeights.mapIndexed { i, w -> if (i == 0) 1 else w } else rawWeights
            val ids = members(weights.size)
            val spec = SplitSpec.Shares(ids.zip(weights).toMap())
            val owed = (Splitter.split(amount, spec, TestIds.expenseWithFirstByte(seed)) as SplitResult.Ok).owed

            assertEquals(amount, owed.values.sum())
            val total = weights.sumOf { it.toLong() }.toBigInteger()
            for ((id, w) in ids.zip(weights)) {
                // |owed × total − amount × w| < total  ⇔  owed is floor or ceil of the exact share
                val exactScaled = amount.toBigInteger() * w.toBigInteger()
                val diff = (owed.getValue(id).toBigInteger() * total - exactScaled).abs()
                assertTrue(diff < total, "member $id owes ${owed[id]} for weight $w")
            }
        }
    }

    @Test
    fun `equal split differs by at most one unit between participants`(): Unit = runBlocking {
        checkAll(config, amounts, Arb.int(1..20), seeds) { amount, n, seed ->
            val owed = (Splitter.split(amount, SplitSpec.Equal(members(n).toSet()), TestIds.expenseWithFirstByte(seed)) as SplitResult.Ok).owed
            assertEquals(amount, owed.values.sum())
            assertTrue(owed.values.max() - owed.values.min() <= 1)
        }
    }

    @Test
    fun `percentage split always adds up to the amount`(): Unit = runBlocking {
        checkAll(config, amounts, Arb.list(Arb.int(1..10_000), 1..10), seeds) { amount, cuts, seed ->
            // Turn random cut points into basis points that total exactly 10,000.
            val points = (cuts.map { it % Policy.basisPointsTotal } + 0 + Policy.basisPointsTotal).distinct().sorted()
            val bps = points.zipWithNext { a, b -> b - a }
            val ids = members(bps.size)
            val spec = SplitSpec.Percentage(ids.zip(bps).toMap())
            val owed = (Splitter.split(amount, spec, TestIds.expenseWithFirstByte(seed)) as SplitResult.Ok).owed
            assertEquals(amount, owed.values.sum())
        }
    }

    @Test
    fun `split is a pure function of its inputs`(): Unit = runBlocking {
        checkAll(config, amounts, Arb.list(Arb.int(1..100), 1..10), seeds) { amount, weights, seed ->
            val ids = members(weights.size)
            val forward = SplitSpec.Shares(ids.zip(weights).toMap())
            val reversed = SplitSpec.Shares(LinkedHashMap(ids.zip(weights).reversed().toMap()))
            val expense = ExpenseId("%02x".format(seed) + "ab".repeat(15))
            assertEquals(Splitter.split(amount, forward, expense), Splitter.split(amount, reversed, expense))
        }
    }
}
