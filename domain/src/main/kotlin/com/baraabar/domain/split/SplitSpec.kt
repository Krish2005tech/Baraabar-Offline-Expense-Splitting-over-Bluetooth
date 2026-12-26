package com.baraabar.domain.split

import com.baraabar.domain.id.MemberId

/**
 * How an expense's amount is divided among participants. Every variant is
 * integer-only: exact amounts in minor units, percentages in basis points
 * (1/100 of a percent), and shares as integer weights.
 */
sealed interface SplitSpec {
    /** Every member this split mentions. */
    val members: Set<MemberId>

    /** Everyone pays the same, give or take one minor unit. */
    data class Equal(val participants: Set<MemberId>) : SplitSpec {
        override val members: Set<MemberId> get() = participants
    }

    /** Each participant's amount in minor units; the amounts must add up to the total. */
    data class Exact(val amounts: Map<MemberId, Long>) : SplitSpec {
        override val members: Set<MemberId> get() = amounts.keys
    }

    /** Basis points per participant; they must add up to 10,000 (100%). */
    data class Percentage(val basisPoints: Map<MemberId, Int>) : SplitSpec {
        override val members: Set<MemberId> get() = basisPoints.keys
    }

    /** Integer weights, for example 2 shares for a couple and 1 for a single person. */
    data class Shares(val weights: Map<MemberId, Int>) : SplitSpec {
        override val members: Set<MemberId> get() = weights.keys
    }
}

sealed interface SplitError {
    data object NoParticipants : SplitError
    data object AmountOutOfRange : SplitError
    data class NegativeValue(val member: MemberId) : SplitError
    data class WeightTooLarge(val member: MemberId) : SplitError
    data class ExactSumMismatch(val expected: Long, val actual: Long) : SplitError
    data class PercentageSumMismatch(val actualBasisPoints: Long) : SplitError
}

sealed interface SplitResult {
    /** What each participant owes, in minor units. The values add up to the amount. */
    data class Ok(val owed: Map<MemberId, Long>) : SplitResult
    data class Invalid(val error: SplitError) : SplitResult
}
