package com.baraabar.domain.expense

import com.baraabar.domain.id.ExpenseId
import com.baraabar.domain.id.MemberId
import com.baraabar.domain.policy.Policy
import com.baraabar.domain.split.SplitError
import com.baraabar.domain.split.SplitResult
import com.baraabar.domain.split.Splitter

sealed interface ExpenseError {
    data object BlankDescription : ExpenseError
    data object DescriptionTooLong : ExpenseError
    data object NoteTooLong : ExpenseError
    data object AmountOutOfRange : ExpenseError
    data object NoPayers : ExpenseError
    data class PayerAmountNotPositive(val member: MemberId) : ExpenseError
    data class PayerSumMismatch(val expected: Long, val actual: Long) : ExpenseError
    data class UnknownMember(val member: MemberId) : ExpenseError
    data class InvalidSplit(val error: SplitError) : ExpenseError
}

sealed interface ExpenseValidation {
    /** The expense is valid; [owed] is each participant's share. */
    data class Valid(val owed: Map<MemberId, Long>) : ExpenseValidation
    data class Invalid(val errors: List<ExpenseError>) : ExpenseValidation
}

/**
 * Checks an expense before it's written, and again when events are projected.
 * Because a received event is checked with exactly the same rules, a malformed
 * or malicious event can't corrupt balances.
 */
object ExpenseValidator {

    fun validate(id: ExpenseId, details: ExpenseDetails, members: Set<MemberId>): ExpenseValidation {
        val errors = mutableListOf<ExpenseError>()

        if (details.description.isBlank()) errors += ExpenseError.BlankDescription
        if (details.description.length > Policy.maxDescriptionLength) errors += ExpenseError.DescriptionTooLong
        if (details.note.length > Policy.maxNoteLength) errors += ExpenseError.NoteTooLong

        val amountOk = details.amountMinor in 1..Policy.maxAmountMinor
        if (!amountOk) errors += ExpenseError.AmountOutOfRange

        details.involvedMembers.sorted().filterNot { it in members }.forEach {
            errors += ExpenseError.UnknownMember(it)
        }

        if (details.payers.isEmpty()) {
            errors += ExpenseError.NoPayers
        } else {
            val badPayers = details.payers.entries
                .filter { it.value <= 0 || it.value > Policy.maxAmountMinor }
                .map { it.key }
                .sorted()
            badPayers.forEach { errors += ExpenseError.PayerAmountNotPositive(it) }
            if (badPayers.isEmpty()) {
                val paid = details.payers.values.fold(0L, Math::addExact)
                if (paid != details.amountMinor) {
                    errors += ExpenseError.PayerSumMismatch(expected = details.amountMinor, actual = paid)
                }
            }
        }

        var owed: Map<MemberId, Long>? = null
        if (amountOk) {
            when (val result = Splitter.split(details.amountMinor, details.split, id)) {
                is SplitResult.Ok -> owed = result.owed
                is SplitResult.Invalid -> errors += ExpenseError.InvalidSplit(result.error)
            }
        }

        return if (errors.isEmpty() && owed != null) {
            ExpenseValidation.Valid(owed)
        } else {
            ExpenseValidation.Invalid(errors)
        }
    }
}

sealed interface SettlementError {
    data object SamePerson : SettlementError
    data object AmountOutOfRange : SettlementError
    data object NoteTooLong : SettlementError
    data class UnknownMember(val member: MemberId) : SettlementError
}

object SettlementValidator {
    fun validate(settlement: Settlement, members: Set<MemberId>): List<SettlementError> = buildList {
        if (settlement.from == settlement.to) add(SettlementError.SamePerson)
        if (settlement.amountMinor !in 1..Policy.maxAmountMinor) add(SettlementError.AmountOutOfRange)
        if (settlement.note.length > Policy.maxNoteLength) add(SettlementError.NoteTooLong)
        listOf(settlement.from, settlement.to).distinct().sorted()
            .filterNot { it in members }
            .forEach { add(SettlementError.UnknownMember(it)) }
    }
}
