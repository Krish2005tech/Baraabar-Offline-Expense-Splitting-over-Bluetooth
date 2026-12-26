package com.baraabar.domain.split

import com.baraabar.domain.policy.Policy
import com.baraabar.domain.testing.ALICE
import com.baraabar.domain.testing.BOB
import com.baraabar.domain.testing.CAROL
import com.baraabar.domain.testing.DAVE
import com.baraabar.domain.testing.TestIds
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

class SplitterTest {
    private val seed0 = TestIds.expenseWithFirstByte(0)

    private fun ok(result: SplitResult) = (result as SplitResult.Ok).owed
    private fun invalid(result: SplitResult) = (result as SplitResult.Invalid).error

    @Nested
    inner class Equal {
        @Test
        fun `divides evenly when possible`() {
            val owed = ok(Splitter.split(900, SplitSpec.Equal(setOf(ALICE, BOB, CAROL)), seed0))
            assertEquals(mapOf(ALICE to 300L, BOB to 300L, CAROL to 300L), owed)
        }

        @Test
        fun `remainder goes to consecutive members starting at the rotation offset`() {
            // 1000 / 3 = 333 r 1. With first byte 0 the offset is 0, so Alice gets the extra paisa.
            assertEquals(
                mapOf(ALICE to 334L, BOB to 333L, CAROL to 333L),
                ok(Splitter.split(1000, SplitSpec.Equal(setOf(ALICE, BOB, CAROL)), TestIds.expenseWithFirstByte(0))),
            )
            // First byte 1: offset 1, so Bob gets it.
            assertEquals(
                mapOf(ALICE to 333L, BOB to 334L, CAROL to 333L),
                ok(Splitter.split(1000, SplitSpec.Equal(setOf(ALICE, BOB, CAROL)), TestIds.expenseWithFirstByte(1))),
            )
            // First byte 5: 5 mod 3 = 2, so Carol gets it.
            assertEquals(
                mapOf(ALICE to 333L, BOB to 333L, CAROL to 334L),
                ok(Splitter.split(1000, SplitSpec.Equal(setOf(ALICE, BOB, CAROL)), TestIds.expenseWithFirstByte(5))),
            )
        }

        @Test
        fun `remainder of two wraps around the order`() {
            // 1001 / 3 = 333 r 2, offset 2: Carol, then Alice.
            assertEquals(
                mapOf(ALICE to 334L, BOB to 333L, CAROL to 334L),
                ok(Splitter.split(1001, SplitSpec.Equal(setOf(ALICE, BOB, CAROL)), TestIds.expenseWithFirstByte(2))),
            )
        }

        @Test
        fun `amount smaller than participant count gives some members zero`() {
            val owed = ok(Splitter.split(2, SplitSpec.Equal(setOf(ALICE, BOB, CAROL)), seed0))
            assertEquals(mapOf(ALICE to 1L, BOB to 1L, CAROL to 0L), owed)
        }

        @Test
        fun `result does not depend on set iteration order`() {
            val a = Splitter.split(1000, SplitSpec.Equal(linkedSetOf(ALICE, BOB, CAROL)), seed0)
            val b = Splitter.split(1000, SplitSpec.Equal(linkedSetOf(CAROL, ALICE, BOB)), seed0)
            assertEquals(a, b)
        }

        @Test
        fun `no participants is invalid`() {
            assertEquals(SplitError.NoParticipants, invalid(Splitter.split(100, SplitSpec.Equal(emptySet()), seed0)))
        }
    }

    @Nested
    inner class Exact {
        @Test
        fun `accepts amounts that sum to the total`() {
            val owed = ok(Splitter.split(1000, SplitSpec.Exact(mapOf(ALICE to 700L, BOB to 300L)), seed0))
            assertEquals(mapOf(ALICE to 700L, BOB to 300L), owed)
        }

        @Test
        fun `rejects a mismatched sum`() {
            assertEquals(
                SplitError.ExactSumMismatch(expected = 1000, actual = 999),
                invalid(Splitter.split(1000, SplitSpec.Exact(mapOf(ALICE to 700L, BOB to 299L)), seed0)),
            )
        }

        @Test
        fun `rejects negative values`() {
            assertEquals(
                SplitError.NegativeValue(BOB),
                invalid(Splitter.split(1000, SplitSpec.Exact(mapOf(ALICE to 1100L, BOB to -100L)), seed0)),
            )
        }

        @Test
        fun `rejects all zero`() {
            assertEquals(SplitError.NoParticipants, invalid(Splitter.split(1000, SplitSpec.Exact(mapOf(ALICE to 0L)), seed0)))
        }
    }

    @Nested
    inner class Percentage {
        @Test
        fun `one third each uses largest remainder`() {
            // 33.33% + 33.33% + 33.34% of ₹100.00
            val spec = SplitSpec.Percentage(mapOf(ALICE to 3333, BOB to 3333, CAROL to 3334))
            val owed = ok(Splitter.split(10000, spec, seed0))
            assertEquals(mapOf(ALICE to 3333L, BOB to 3333L, CAROL to 3334L), owed)
        }

        @Test
        fun `largest fractional part gets the leftover unit`() {
            // ₹0.10 split 25% / 75%: exact shares are 2.5 and 7.5; both remainders tie,
            // so the rotated order (offset 0 = Alice first) breaks it.
            val spec = SplitSpec.Percentage(mapOf(ALICE to 2500, BOB to 7500))
            assertEquals(mapOf(ALICE to 3L, BOB to 7L), ok(Splitter.split(10, spec, seed0)))

            // ₹0.10 split 14% / 86%: exact 1.4 and 8.6; Bob's .6 is larger, so Bob gets the unit.
            val spec2 = SplitSpec.Percentage(mapOf(ALICE to 1400, BOB to 8600))
            assertEquals(mapOf(ALICE to 1L, BOB to 9L), ok(Splitter.split(10, spec2, seed0)))
        }

        @Test
        fun `rejects percentages that do not total 100`() {
            assertEquals(
                SplitError.PercentageSumMismatch(9999),
                invalid(Splitter.split(100, SplitSpec.Percentage(mapOf(ALICE to 5000, BOB to 4999)), seed0)),
            )
        }
    }

    @Nested
    inner class Shares {
        @Test
        fun `splits by weights`() {
            // Couple (2 shares) + two singles (1 each) on ₹1,000.00
            val spec = SplitSpec.Shares(mapOf(ALICE to 2, BOB to 1, CAROL to 1))
            assertEquals(mapOf(ALICE to 50000L, BOB to 25000L, CAROL to 25000L), ok(Splitter.split(100000, spec, seed0)))
        }

        @Test
        fun `zero weight member owes nothing`() {
            val spec = SplitSpec.Shares(mapOf(ALICE to 1, BOB to 0, CAROL to 1, DAVE to 1))
            val owed = ok(Splitter.split(100, spec, seed0))
            assertEquals(0L, owed[BOB])
            assertEquals(100L, owed.values.sum())
        }

        @Test
        fun `rejects weights above the policy limit`() {
            val spec = SplitSpec.Shares(mapOf(ALICE to Policy.maxShareWeight + 1, BOB to 1))
            assertEquals(SplitError.WeightTooLarge(ALICE), invalid(Splitter.split(100, spec, seed0)))
        }

        @Test
        fun `largest amount with largest weights does not overflow`() {
            val spec = SplitSpec.Shares(mapOf(ALICE to Policy.maxShareWeight, BOB to Policy.maxShareWeight - 1))
            val owed = ok(Splitter.split(Policy.maxAmountMinor, spec, seed0))
            assertEquals(Policy.maxAmountMinor, owed.values.sum())
        }
    }

    @Test
    fun `amount out of range is rejected for every kind`() {
        val specs = listOf(
            SplitSpec.Equal(setOf(ALICE)),
            SplitSpec.Exact(mapOf(ALICE to 0L)),
            SplitSpec.Percentage(mapOf(ALICE to 10000)),
            SplitSpec.Shares(mapOf(ALICE to 1)),
        )
        for (spec in specs) {
            assertEquals(SplitError.AmountOutOfRange, invalid(Splitter.split(0, spec, seed0)))
            assertEquals(SplitError.AmountOutOfRange, invalid(Splitter.split(Policy.maxAmountMinor + 1, spec, seed0)))
        }
    }

    @Test
    fun `tie-break order is sorted then rotated`() {
        val members = listOf(CAROL, ALICE, DAVE, BOB)
        assertEquals(listOf(ALICE, BOB, CAROL, DAVE), Splitter.tieBreakOrder(members, TestIds.expenseWithFirstByte(0)))
        assertEquals(listOf(CAROL, DAVE, ALICE, BOB), Splitter.tieBreakOrder(members, TestIds.expenseWithFirstByte(6)))
        assertEquals(listOf(DAVE, ALICE, BOB, CAROL), Splitter.tieBreakOrder(members, TestIds.expenseWithFirstByte(255)))
    }
}
