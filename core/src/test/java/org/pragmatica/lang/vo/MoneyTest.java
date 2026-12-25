// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.lang.vo;

import java.math.BigDecimal;
import java.math.RoundingMode;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.vo.Money.Columns;
import org.pragmatica.lang.vo.Money.MoneyError.CurrencyMismatch;
import org.pragmatica.lang.vo.Money.MoneyError.ExcessDigits;
import org.pragmatica.lang.vo.Money.MoneyError.General;
import org.pragmatica.lang.vo.Money.MoneyError.NoMinorUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

class MoneyTest {
    private static final Currency USD = currency("USD");
    private static final Currency JPY = currency("JPY");
    private static final Currency BHD = currency("BHD");
    private static final Currency XAU = currency("XAU");

    @ParameterizedTest
    @CsvSource({"5, USD, 5.00",
                "10.5, USD, 10.50",
                "-10.50, USD, -10.50",
                "500.00, JPY, 500",
                "1E+3, JPY, 1000",
                "1.234, BHD, 1.234",
                "1.2, BHD, 1.200",
                "1.5000, USD, 1.50",
                "0.0000, JPY, 0"})
    void money_hasTheScaleOfItsCurrency(String amount, String code, String expected) {
        assertEquals(new BigDecimal(expected), money(amount, currency(code)).amount());
    }

    @Test
    void money_equal_whateverTheInputScale() {
        assertEquals(money("5", USD), money("5.000", USD));
        assertEquals(money("5", USD).hashCode(), money("5.000", USD).hashCode());
    }

    @ParameterizedTest
    @CsvSource({"1.005, USD", "-0.001, USD", "500.5, JPY", "1.2345, BHD"})
    void money_failure_excessDigits(String amount, String code) {
        var cause = assertInstanceOf(ExcessDigits.class, failure(Money.money(new BigDecimal(amount), currency(code))));

        assertEquals(new BigDecimal(amount), cause.amount());
        assertEquals(currency(code), cause.currency());
        assertEquals("Amount " + amount + " has more fraction digits than " + code + " allows", cause.message());
    }

    @Test
    void money_failure_pseudoCurrency() {
        assertEquals(NoMinorUnit.noMinorUnit(XAU), failure(Money.money(BigDecimal.ONE, XAU)));
        assertEquals("Currency XAU has no minor unit", NoMinorUnit.noMinorUnit(XAU).message());
    }

    @Test
    void money_failure_missingPart() {
        assertEquals(General.NUMBER_MISSING, failure(Money.money(null, USD)));
        assertEquals(General.CURRENCY_MISSING, failure(Money.money(BigDecimal.ONE, null)));
    }

    /// Rescaling such a number would materialise all its digits, so it is refused before any arithmetic.
    @ParameterizedTest
    @ValueSource(strings = {"1E+999999999", "1E+2147483647", "1E-2147483647", "1E+1000", "1E-1001"})
    void numberOutOfRange_isRefused_asAmountAndAsFactor(String number) {
        var value = new BigDecimal(number);

        assertEquals(General.NUMBER_OUT_OF_RANGE, failure(Money.money(value, USD)));
        assertEquals(General.NUMBER_OUT_OF_RANGE, failure(money("1", USD).multiply(value, RoundingMode.DOWN)));
        assertEquals(General.NUMBER_OUT_OF_RANGE, failure(money("1", USD).convert(JPY, value, RoundingMode.DOWN)));
    }

    /// The limit is on integer digits, so a value the factory built is accepted by it again.
    @Test
    void largestAmount_isAcceptedAgain() {
        var largest = money("1E+999", USD);

        assertEquals(largest, Money.money(largest.amount(), USD).unwrap());
        assertEquals(General.NUMBER_OUT_OF_RANGE, failure(largest.multiply(BigDecimal.TEN, RoundingMode.DOWN)));
    }

    @Test
    void failures_areValidationCauses() {
        assertInstanceOf(Cause.Validation.class, failure(Money.money(new BigDecimal("0.1"), JPY)));
        assertInstanceOf(Cause.Validation.class, failure(Money.money(null, JPY)));
    }

    @Test
    void addAndSubtract_areExact_andMayGoNegative() {
        assertEquals(money("0.30", USD), money("0.10", USD).add(money("0.20", USD)).unwrap());
        assertEquals(money("-0.10", USD), money("0.10", USD).subtract(money("0.20", USD)).unwrap());
    }

    @Test
    void compare_ordersAmounts() {
        assertTrue(money("1", USD).compare(money("2", USD)).unwrap() < 0);
        assertTrue(money("2", USD).compare(money("1", USD)).unwrap() > 0);
        assertEquals(0, money("2", USD).compare(money("2.00", USD)).unwrap());
    }

    @Test
    void addSubtractCompare_failure_currencyMismatch() {
        var dollars = money("1", USD);
        var yen = money("1", JPY);
        var expected = CurrencyMismatch.currencyMismatch(USD, JPY);

        assertEquals(expected, failure(dollars.add(yen)));
        assertEquals(expected, failure(dollars.subtract(yen)));
        assertEquals(expected, failure(dollars.compare(yen)));
        assertEquals("Currency mismatch: expected USD, got JPY", expected.message());
    }

    @ParameterizedTest
    @CsvSource({"HALF_UP, 0.13", "HALF_EVEN, 0.12", "DOWN, 0.12", "UP, 0.13"})
    void multiply_roundsAsTheCallerSays(RoundingMode mode, String expected) {
        assertEquals(money(expected, USD), money("0.25", USD).multiply(new BigDecimal("0.5"), mode).unwrap());
    }

    @Test
    void convert_carriesTheTarget_atItsScale() {
        assertEquals(money("1575", JPY), money("10.50", USD).convert(JPY, new BigDecimal("150.04"), RoundingMode.HALF_UP).unwrap());
        assertEquals(money("3.959", BHD), money("10.50", USD).convert(BHD, new BigDecimal("0.377"), RoundingMode.HALF_UP).unwrap());
    }

    @Test
    void convert_failure_pseudoCurrencyTarget() {
        assertEquals(NoMinorUnit.noMinorUnit(XAU),
                     failure(money("1", USD).convert(XAU, BigDecimal.ONE, RoundingMode.HALF_UP)));
    }

    @Test
    void unnecessaryRounding_isAFailureWhenTheResultIsInexact() {
        assertInstanceOf(ExcessDigits.class,
                         failure(money("0.25", USD).multiply(new BigDecimal("0.5"), RoundingMode.UNNECESSARY)));
        assertEquals(money("0.50", USD), money("0.25", USD).multiply(new BigDecimal("2"), RoundingMode.UNNECESSARY).unwrap());
    }

    @Test
    void missingFactor_isRefused() {
        assertEquals(General.NUMBER_MISSING, failure(money("1", USD).multiply(null, RoundingMode.UP)));
    }

    @Test
    void valueMapping_storesAmountAndCode_andReadsThroughTheFactory() {
        var mapping = Money.valueMapping();

        assertEquals(Columns.columns(new BigDecimal("10.50"), "USD"), mapping.lower().apply(money("10.5", USD)));
        assertEquals(money("500", JPY), mapping.lift().apply(Columns.columns(new BigDecimal("500.0000"), "JPY")).unwrap());
        assertInstanceOf(ExcessDigits.class,
                         failure(mapping.lift().apply(Columns.columns(new BigDecimal("500.5000"), "JPY"))));
        assertInstanceOf(Currency.CurrencyError.UnknownCode.class,
                         failure(mapping.lift().apply(Columns.columns(BigDecimal.ONE, "ZZZ"))));
    }

    private static Currency currency(String code) {
        return Currency.currency(code).unwrap();
    }

    private static Money money(String amount, Currency currency) {
        return Money.money(new BigDecimal(amount), currency).unwrap();
    }

    private static Cause failure(Result<?> result) {
        return result.fold(cause -> cause, value -> fail("Expected failure, got " + value));
    }
}
