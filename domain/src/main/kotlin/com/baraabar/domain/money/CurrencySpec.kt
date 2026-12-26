package com.baraabar.domain.money

import java.util.Currency

/**
 * A group's currency. Amounts are always a [Long] count of minor units (for
 * example paise), and [fractionDigits] says how many of those make one major
 * unit: 2 for INR, 0 for JPY.
 */
data class CurrencySpec(val code: String, val fractionDigits: Int) {
    init {
        require(code.length == 3 && code.all { it in 'A'..'Z' }) { "Currency code must be 3 letters A-Z: '$code'" }
        require(fractionDigits in 0..MAX_FRACTION_DIGITS) { "Unsupported fraction digits: $fractionDigits" }
    }

    companion object {
        const val MAX_FRACTION_DIGITS = 4

        val INR = CurrencySpec("INR", 2)

        /**
         * Looks up an ISO 4217 code. Codes with no fixed minor unit (for
         * example XAU, gold) are rejected because amounts must be exact integers.
         */
        fun of(code: String): CurrencySpec {
            val currency = Currency.getInstance(code)
            val digits = currency.defaultFractionDigits
            require(digits in 0..MAX_FRACTION_DIGITS) { "Currency $code has no fixed minor unit" }
            return CurrencySpec(currency.currencyCode, digits)
        }
    }
}
