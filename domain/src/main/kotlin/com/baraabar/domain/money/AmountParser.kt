package com.baraabar.domain.money

import com.baraabar.domain.policy.Policy

enum class AmountParseError {
    EMPTY,
    INVALID_CHARACTER,
    MULTIPLE_DECIMAL_POINTS,
    TOO_MANY_DECIMALS,
    NOT_POSITIVE,
    TOO_LARGE,
}

sealed interface AmountParseResult {
    data class Ok(val minor: Long) : AmountParseResult
    data class Error(val reason: AmountParseError) : AmountParseResult
}

/**
 * Turns user input such as `"1,234.50"` into minor units (`123450`) with only
 * integer arithmetic. It never goes through `Double`, which can't represent
 * most decimal fractions exactly.
 *
 * Accepted: digits, at most one `.` decimal point, and `,` or spaces as
 * grouping in the whole part (assumption A9). Signs aren't accepted: an amount
 * is always positive, and direction comes from who paid.
 */
object AmountParser {
    // Policy.maxAmountMinor has 13 digits; refusing more than 15 whole digits up
    // front keeps the accumulation below far from Long overflow.
    private const val MAX_WHOLE_DIGITS = 15

    fun parse(input: String, currency: CurrencySpec): AmountParseResult {
        val text = input.trim()
        if (text.isEmpty()) return error(AmountParseError.EMPTY)

        val pointIndex = text.indexOf('.')
        if (pointIndex != -1 && text.indexOf('.', pointIndex + 1) != -1) {
            return error(AmountParseError.MULTIPLE_DECIMAL_POINTS)
        }
        val wholeRaw = if (pointIndex == -1) text else text.substring(0, pointIndex)
        val fraction = if (pointIndex == -1) "" else text.substring(pointIndex + 1)

        val whole = wholeRaw.filterNot { it == ',' || it == ' ' }
        if (!whole.all { it in '0'..'9' } || !fraction.all { it in '0'..'9' }) {
            return error(AmountParseError.INVALID_CHARACTER)
        }
        if (whole.isEmpty() && fraction.isEmpty()) return error(AmountParseError.INVALID_CHARACTER)
        if (fraction.length > currency.fractionDigits) return error(AmountParseError.TOO_MANY_DECIMALS)

        val significantWhole = whole.trimStart('0')
        if (significantWhole.length > MAX_WHOLE_DIGITS) return error(AmountParseError.TOO_LARGE)

        var minor = 0L
        for (c in significantWhole) minor = minor * 10 + (c - '0')
        for (c in fraction.padEnd(currency.fractionDigits, '0')) minor = minor * 10 + (c - '0')

        return when {
            minor <= 0 -> error(AmountParseError.NOT_POSITIVE)
            minor > Policy.maxAmountMinor -> error(AmountParseError.TOO_LARGE)
            else -> AmountParseResult.Ok(minor)
        }
    }

    private fun error(reason: AmountParseError) = AmountParseResult.Error(reason)
}
