package com.baraabar.data.repository

import com.baraabar.domain.event.EventPayload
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

    /** Restore the expense before editing it. */
    data object ExpenseIsDeleted : CommandError
    data object AlreadyDeleted : CommandError
    data object NotDeleted : CommandError
    data object SettlementNotFound : CommandError
    data class InvalidExpense(val errors: List<ExpenseError>) : CommandError
    data class InvalidSettlement(val errors: List<SettlementError>) : CommandError
}

/** What a command decides after looking at the current state. */
sealed interface Decision<out T> {
    data class Append<T>(val payload: EventPayload, val result: T) : Decision<T>
    data class Reject(val error: CommandError) : Decision<Nothing>
}
