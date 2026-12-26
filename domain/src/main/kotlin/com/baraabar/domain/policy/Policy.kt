package com.baraabar.domain.policy

import com.baraabar.domain.money.CurrencySpec

/**
 * Every tunable product rule in one place. Each constant names the assumption
 * in docs/DESIGN.md §10 that it implements.
 *
 * Every phone must use the same values: a phone with different limits could
 * accept an event that another phone rejects, and their balances would differ.
 * If you change a value here, treat it as a protocol change.
 */
object Policy {
    /** A8: largest amount of one expense or settlement, in minor units. */
    const val maxAmountMinor: Long = 1_000_000_000_000L

    /** A8: largest weight in a "split by shares". */
    const val maxShareWeight: Int = 1_000_000

    /** A8: percentages are basis points; 100% = 10,000. */
    const val basisPointsTotal: Int = 10_000

    /** A13: text limits, in UTF-16 chars. */
    const val maxDescriptionLength: Int = 100
    const val maxNoteLength: Int = 1_000
    const val maxGroupNameLength: Int = 60
    const val maxDisplayNameLength: Int = 40

    /** A2: no admin role, so any member may edit or delete any expense or settlement. */
    const val anyMemberCanEditAnyExpense: Boolean = true

    /** A6: warn the user when a peer's clock is this far ahead of ours. */
    const val clockSkewWarningMs: Long = 5 * 60 * 1000L

    /** One currency per group; INR unless the creator picks another. */
    val defaultCurrency: CurrencySpec = CurrencySpec.INR
}
