package com.baraabar.data.repository

import com.baraabar.domain.expense.ExpenseError
import com.baraabar.domain.expense.SettlementError

sealed interface CommandResult<out T> {
    data class Ok<T>(val value: T) : CommandResult<T>
    data class Rejected(val error: CommandError) : CommandResult<Nothing>
}

/** Why a user command was refused. Nothing is written when a command is rejected. */
sealed interface CommandError {
    data object GroupNotFound : CommandError
    data object GroupAlreadyExists : CommandError
    data object InvalidName : CommandError
    data object ExpenseNotFound : CommandError
    data object MemberNotFound : CommandError

    /** This device isn't an active device of the group: it never joined, left, or was removed. */
    data object NotAMember : CommandError
    data object AlreadyMember : CommandError

    /** To remove yourself, leave the group instead. */
    data object UseLeaveInstead : CommandError

    /**
     * The member's balance isn't zero. Their balance stays in the group either
     * way; the screen shows this warning and can repeat the command to confirm.
     */
    data class BalanceNotSettled(val balanceMinor: Long) : CommandError
    data class InvalidInvite(val reason: String) : CommandError

    /** Restore the expense before editing it (assumption A20). */
    data object ExpenseIsDeleted : CommandError
    data object AlreadyDeleted : CommandError
    data object NotDeleted : CommandError
    data object SettlementNotFound : CommandError
    data class InvalidExpense(val errors: List<ExpenseError>) : CommandError
    data class InvalidSettlement(val errors: List<SettlementError>) : CommandError
}
