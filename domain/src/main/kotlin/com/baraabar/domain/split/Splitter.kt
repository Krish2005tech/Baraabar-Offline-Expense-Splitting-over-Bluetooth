package com.baraabar.domain.split

import com.baraabar.domain.id.ExpenseId
import com.baraabar.domain.id.MemberId
import com.baraabar.domain.policy.Policy

/**
 * Divides an amount according to a [SplitSpec] with exact integer arithmetic.
 *
 * Rounding rule (assumption A7). Each participant first gets
 * `floor(amount × weight / totalWeight)`. The few minor units left over go out
 * one at a time by **largest remainder**, meaning the people whose exact share
 * was rounded down the most come first. Ties go to a **tie-break order**:
 * participants sorted by member ID, then rotated by an offset taken from the
 * expense ID. An equal split is the case where every weight is 1, so every
 * remainder ties and the extra paise go to consecutive people in the rotated
 * order. Because the offset depends on the expense, the same person doesn't
 * always pay the extra paisa.
 *
 * The result depends only on the inputs, never on map iteration order, so
 * every phone computes the same split.
 */
object Splitter {

    fun split(amountMinor: Long, spec: SplitSpec, expenseId: ExpenseId): SplitResult {
        if (amountMinor <= 0 || amountMinor > Policy.maxAmountMinor) {
            return SplitResult.Invalid(SplitError.AmountOutOfRange)
        }
        return when (spec) {
            is SplitSpec.Equal -> splitEqual(amountMinor, spec, expenseId)
            is SplitSpec.Exact -> splitExact(amountMinor, spec)
            is SplitSpec.Percentage -> splitPercentage(amountMinor, spec, expenseId)
            is SplitSpec.Shares -> splitShares(amountMinor, spec, expenseId)
        }
    }

    /**
     * Members sorted by ID, rotated left by `expenseId.firstByte mod n`.
     * Public so the rule can be shown and tested directly.
     */
    fun tieBreakOrder(members: Collection<MemberId>, expenseId: ExpenseId): List<MemberId> {
        val sorted = members.distinct().sorted()
        if (sorted.isEmpty()) return sorted
        val offset = expenseId.firstByte % sorted.size
        return sorted.drop(offset) + sorted.take(offset)
    }

    private fun splitEqual(amount: Long, spec: SplitSpec.Equal, expenseId: ExpenseId): SplitResult {
        if (spec.participants.isEmpty()) return SplitResult.Invalid(SplitError.NoParticipants)
        val weights = spec.participants.associateWith { 1L }
        return SplitResult.Ok(largestRemainder(amount, weights, tieBreakOrder(weights.keys, expenseId)))
    }

    private fun splitExact(amount: Long, spec: SplitSpec.Exact): SplitResult {
        firstNegative(spec.amounts)?.let { return SplitResult.Invalid(SplitError.NegativeValue(it)) }
        if (spec.amounts.values.none { it > 0 }) return SplitResult.Invalid(SplitError.NoParticipants)
        if (spec.amounts.values.any { it > Policy.maxAmountMinor }) {
            return SplitResult.Invalid(SplitError.AmountOutOfRange)
        }
        // Each value is at most maxAmountMinor, so the sum can't overflow for
        // any realistic number of participants; addExact guards it anyway.
        val sum = spec.amounts.values.fold(0L, Math::addExact)
        if (sum != amount) return SplitResult.Invalid(SplitError.ExactSumMismatch(expected = amount, actual = sum))
        return SplitResult.Ok(spec.amounts.toSortedMap())
    }

    private fun splitPercentage(amount: Long, spec: SplitSpec.Percentage, expenseId: ExpenseId): SplitResult {
        firstNegative(spec.basisPoints)?.let { return SplitResult.Invalid(SplitError.NegativeValue(it)) }
        if (spec.basisPoints.values.none { it > 0 }) return SplitResult.Invalid(SplitError.NoParticipants)
        val total = spec.basisPoints.values.sumOf { it.toLong() }
        if (total != Policy.basisPointsTotal.toLong()) {
            return SplitResult.Invalid(SplitError.PercentageSumMismatch(total))
        }
        val weights = spec.basisPoints.mapValues { it.value.toLong() }
        return SplitResult.Ok(largestRemainder(amount, weights, tieBreakOrder(weights.keys, expenseId)))
    }

    private fun splitShares(amount: Long, spec: SplitSpec.Shares, expenseId: ExpenseId): SplitResult {
        firstNegative(spec.weights)?.let { return SplitResult.Invalid(SplitError.NegativeValue(it)) }
        spec.weights.entries.sortedBy { it.key }.firstOrNull { it.value > Policy.maxShareWeight }?.let {
            return SplitResult.Invalid(SplitError.WeightTooLarge(it.key))
        }
        if (spec.weights.values.none { it > 0 }) return SplitResult.Invalid(SplitError.NoParticipants)
        val weights = spec.weights.mapValues { it.value.toLong() }
        return SplitResult.Ok(largestRemainder(amount, weights, tieBreakOrder(weights.keys, expenseId)))
    }

    /**
     * The largest-remainder (Hamilton) method.
     *
     * Overflow: `amount ≤ 10¹²` and `weight ≤ 10⁶`, so `amount × weight ≤ 10¹⁸`,
     * which is under `Long.MAX_VALUE` (about 9.2 × 10¹⁸). [Math.multiplyExact]
     * still throws instead of wrapping silently if the limits ever change.
     */
    internal fun largestRemainder(
        amount: Long,
        weights: Map<MemberId, Long>,
        order: List<MemberId>,
    ): Map<MemberId, Long> {
        val totalWeight = weights.values.fold(0L, Math::addExact)
        require(totalWeight > 0) { "Total weight must be positive" }

        val position = order.withIndex().associate { (i, m) -> m to i }
        val base = HashMap<MemberId, Long>(weights.size)
        val remainder = HashMap<MemberId, Long>(weights.size)
        var allocated = 0L
        for ((member, weight) in weights) {
            val scaled = Math.multiplyExact(amount, weight)
            base[member] = scaled / totalWeight
            remainder[member] = scaled % totalWeight
            allocated += scaled / totalWeight
        }

        // Fewer than weights.size units are left over: each remainder is below
        // totalWeight, and together they add up to leftover × totalWeight.
        val leftover = amount - allocated
        val winners = weights.keys
            .sortedWith(compareByDescending<MemberId> { remainder.getValue(it) }.thenBy { position.getValue(it) })
            .take(leftover.toInt())
        for (member in winners) base[member] = base.getValue(member) + 1

        return base.toSortedMap()
    }

    private fun firstNegative(values: Map<MemberId, Number>): MemberId? =
        values.entries.filter { it.value.toLong() < 0 }.minByOrNull { it.key }?.key
}
