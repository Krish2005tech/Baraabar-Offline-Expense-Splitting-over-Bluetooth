package com.baraabar.domain.money

/**
 * Formats minor units as a plain number with grouping separators. It doesn't
 * add a currency symbol; the UI does that.
 *
 * INR uses Indian grouping (`12,34,567.89`); every other currency groups by
 * thousands (`1,234,567.89`). This is assumption A10.
 */
object AmountFormatter {
    fun format(minor: Long, currency: CurrencySpec): String {
        // Long.MIN_VALUE has no positive counterpart; amounts never get close
        // (Policy.maxAmountMinor), but format must not throw.
        val negative = minor < 0
        val magnitude = if (negative) minor.toBigInteger().negate().toString() else minor.toString()

        val digits = currency.fractionDigits
        val padded = magnitude.padStart(digits + 1, '0')
        val whole = padded.substring(0, padded.length - digits)
        val fraction = padded.substring(padded.length - digits)

        val grouped = if (currency.code == "INR") groupIndian(whole) else groupThousands(whole)
        val sign = if (negative) "-" else ""
        return if (digits == 0) "$sign$grouped" else "$sign$grouped.$fraction"
    }

    private fun groupThousands(whole: String): String =
        whole.reversed().chunked(3).joinToString(",").reversed()

    private fun groupIndian(whole: String): String {
        if (whole.length <= 3) return whole
        val lastThree = whole.takeLast(3)
        val rest = whole.dropLast(3)
        val restGrouped = rest.reversed().chunked(2).joinToString(",").reversed()
        return "$restGrouped,$lastThree"
    }
}
