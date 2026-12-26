package com.baraabar.domain.expense

import com.baraabar.domain.id.MemberId
import com.baraabar.domain.split.SplitSpec
import java.time.LocalDate

enum class Category {
    FOOD,
    GROCERIES,
    TRANSPORT,
    TRAVEL,
    STAY,
    ENTERTAINMENT,
    SHOPPING,
    UTILITIES,
    RENT,
    HEALTH,
    GIFTS,
    OTHER,
}

/**
 * Everything the user enters for an expense. An edit replaces the whole
 * snapshot (assumption A5).
 *
 * @property payers who paid and how much, in minor units; adds up to [amountMinor]
 * @property date the date the user says the expense happened. It's only for
 *   display and never used to order events, which use the hybrid logical clock.
 */
data class ExpenseDetails(
    val description: String,
    val amountMinor: Long,
    val payers: Map<MemberId, Long>,
    val split: SplitSpec,
    val category: Category,
    val date: LocalDate,
    val note: String,
) {
    /** Everyone this expense mentions, as payer or participant. */
    val involvedMembers: Set<MemberId> get() = payers.keys + split.members
}

/**
 * A payment that happened outside the app: [from] paid [to]. The app never
 * moves money; it only records that the payment happened. A partial settlement
 * is just a smaller amount.
 */
data class Settlement(
    val from: MemberId,
    val to: MemberId,
    val amountMinor: Long,
    val date: LocalDate,
    val note: String,
)
