package com.baraabar.domain.money

import com.baraabar.domain.policy.Policy
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

class AmountParserTest {
    private val inr = CurrencySpec.INR
    private val jpy = CurrencySpec.of("JPY")

    @ParameterizedTest(name = "\"{0}\" -> {1}")
    @CsvSource(
        "'1', 100",
        "'1.5', 150",
        "'1.50', 150",
        "'0.01', 1",
        "'.75', 75",
        "'12.', 1200",
        "'1,234.56', 123456",
        "'1,23,456.78', 12345678",
        "' 99 ', 9900",
        "'1 000', 100000",
        "'007.10', 710",
        "'10000000000.00', 1000000000000",
    )
    fun `parses valid INR amounts exactly`(input: String, expected: Long) {
        assertEquals(AmountParseResult.Ok(expected), AmountParser.parse(input, inr))
    }

    @ParameterizedTest(name = "\"{0}\" -> {1}")
    @CsvSource(
        "'', EMPTY",
        "'   ', EMPTY",
        "'abc', INVALID_CHARACTER",
        "'-5', INVALID_CHARACTER",
        "'+5', INVALID_CHARACTER",
        "'1e3', INVALID_CHARACTER",
        "'.', INVALID_CHARACTER",
        "'1.2.3', MULTIPLE_DECIMAL_POINTS",
        "'1.234', TOO_MANY_DECIMALS",
        "'1.2,3', INVALID_CHARACTER",
        "'0', NOT_POSITIVE",
        "'0.00', NOT_POSITIVE",
        "'10000000000.01', TOO_LARGE",
        "'99999999999999999999999', TOO_LARGE",
    )
    fun `rejects invalid INR input`(input: String, expected: AmountParseError) {
        assertEquals(AmountParseResult.Error(expected), AmountParser.parse(input, inr))
    }

    @Test
    fun `zero-decimal currency rejects fractions`() {
        assertEquals(AmountParseResult.Ok(500), AmountParser.parse("500", jpy))
        assertEquals(AmountParseResult.Error(AmountParseError.TOO_MANY_DECIMALS), AmountParser.parse("5.5", jpy))
    }

    @Test
    fun `maximum allowed amount parses`() {
        val max = Policy.maxAmountMinor
        assertEquals(AmountParseResult.Ok(max), AmountParser.parse(AmountFormatter.format(max, inr), inr))
    }
}

class AmountFormatterTest {
    @ParameterizedTest(name = "{0} -> {1}")
    @CsvSource(
        "0, '0.00'",
        "1, '0.01'",
        "100, '1.00'",
        "123456, '1,234.56'",
        "12345678, '1,23,456.78'",
        "1000000000000, '10,00,00,00,000.00'",
        "-150, '-1.50'",
    )
    fun `formats INR with Indian grouping`(minor: Long, expected: String) {
        assertEquals(expected, AmountFormatter.format(minor, CurrencySpec.INR))
    }

    @Test
    fun `formats other currencies with thousands grouping`() {
        assertEquals("1,234,567.89", AmountFormatter.format(123456789, CurrencySpec.of("USD")))
        assertEquals("1,234,567", AmountFormatter.format(1234567, CurrencySpec.of("JPY")))
    }

    @Test
    fun `format and parse round-trip`() {
        for (minor in listOf(1L, 99L, 100L, 12345L, 9_876_543_210L)) {
            val text = AmountFormatter.format(minor, CurrencySpec.INR)
            assertEquals(AmountParseResult.Ok(minor), AmountParser.parse(text, CurrencySpec.INR), text)
        }
    }

    @Test
    fun `formatting Long MIN_VALUE does not throw`() {
        assertEquals("-92,23,37,20,36,85,47,758.08", AmountFormatter.format(Long.MIN_VALUE, CurrencySpec.INR))
    }
}

class CurrencySpecTest {
    @Test
    fun `looks up ISO currencies`() {
        assertEquals(CurrencySpec("INR", 2), CurrencySpec.of("INR"))
        assertEquals(CurrencySpec("JPY", 0), CurrencySpec.of("JPY"))
        assertEquals(CurrencySpec("KWD", 3), CurrencySpec.of("KWD"))
    }

    @Test
    fun `rejects currencies without a fixed minor unit and bad codes`() {
        assertThrows<IllegalArgumentException> { CurrencySpec.of("XAU") }
        assertThrows<IllegalArgumentException> { CurrencySpec("inr", 2) }
    }
}
