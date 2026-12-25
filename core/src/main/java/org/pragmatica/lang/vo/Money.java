// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.lang.vo;

import java.math.BigDecimal;
import java.math.RoundingMode;

import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Verify;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Functions.Fn2;
import org.pragmatica.lang.utils.Causes;


/// An exact, signed amount in one ISO 4217 currency.
///
/// The scale of `amount()` is always the currency's number of fraction digits (JPY 0, USD 2, BHD 3), so record
/// equality compares values: `5` JPY and `5.00` JPY build equal `Money`. The digits come from the JDK's currency
/// table; a pseudo-currency without a minor unit (XAU) is refused.
///
/// Nothing rounds unless the caller names a [RoundingMode]. The factory refuses an amount with more significant
/// fraction digits than the currency has and accepts trailing zeros (`500.00` JPY from a `NUMERIC(19,2)` column).
/// [#multiply] and [#convert] take the mode explicitly, with no default; [RoundingMode#UNNECESSARY] makes a
/// result that would need rounding a failure.
///
/// An amount, factor or rate has at most 1000 integer and 1000 fraction digits; anything longer is refused, so an
/// input such as `1e999999999` cannot make the factory allocate every digit.
///
/// Amounts in different currencies do not mix: [#add], [#subtract] and [#compare] give
/// [MoneyError.CurrencyMismatch], and [#convert] is the only crossing.
///
/// Negative amounts are valid (refunds, ledger entries). Where only a non-negative amount makes sense, that is the
/// caller's check: `money.amount().signum() >= 0`.
///
/// **Prefer this over a hand-rolled money value object** — see the package doc for the full catalog of built-in
/// value objects.
public record Money(BigDecimal amount, Currency currency) {
    // The same number as the maximum precision of PostgreSQL's NUMERIC(p, s).
    private static final int DIGIT_LIMIT = 1_000;

    /// The database columns of a [Money]: the amount and the ISO 4217 code. The amount column must be at least as wide
    /// as the currency needs, because PostgreSQL silently rounds on insert into `NUMERIC(p, s)`; `NUMERIC(19, 4)` holds
    /// every ISO currency.
    public record Columns(BigDecimal amount, String currency) {
        /// Create the columns record.
        ///
        /// @param amount   the amount
        /// @param currency the ISO 4217 code
        /// @return the columns
        public static Columns columns(BigDecimal amount, String currency) {
            return new Columns(amount, currency);
        }
    }

    /// Failures of [Money].
    public sealed interface MoneyError extends Cause.Validation {
        /// The amount has significant digits the currency cannot hold, and nobody named a rounding mode.
        record ExcessDigits(BigDecimal amount, Currency currency, String message) implements MoneyError {
            static final Fn2<ExcessDigits, BigDecimal, Currency> FACTORY = Causes.forTwoValues("Amount %s has more fraction digits than %s allows",
                                                                                               ExcessDigits::new);

            /// Create the failure for an amount that would need rounding.
            ///
            /// @param amount   the refused amount
            /// @param currency the currency it was meant for
            /// @return the typed failure
            public static ExcessDigits excessDigits(BigDecimal amount, Currency currency) {
                return FACTORY.apply(amount, currency);
            }
        }

        /// The two amounts are in different currencies.
        record CurrencyMismatch(Currency expected, Currency actual, String message) implements MoneyError {
            static final Fn2<CurrencyMismatch, Currency, Currency> FACTORY = Causes.forTwoValues("Currency mismatch: expected %s, got %s",
                                                                                                 CurrencyMismatch::new);

            /// Create the failure for amounts in different currencies.
            ///
            /// @param expected the currency of the amount operated on
            /// @param actual   the currency of the other amount
            /// @return the typed failure
            public static CurrencyMismatch currencyMismatch(Currency expected, Currency actual) {
                return FACTORY.apply(expected, actual);
            }
        }

        /// The currency is a pseudo-currency (XAU, XXX), which has no fraction digits to fix the scale to.
        record NoMinorUnit(Currency currency, String message) implements MoneyError {
            static final Fn1<NoMinorUnit, Currency> FACTORY = Causes.forOneValue("Currency %s has no minor unit",
                                                                                 NoMinorUnit::new);

            /// Create the failure for a pseudo-currency.
            ///
            /// @param currency the refused currency
            /// @return the typed failure
            public static NoMinorUnit noMinorUnit(Currency currency) {
                return FACTORY.apply(currency);
            }
        }

        /// Fixed-text failures.
        enum General implements MoneyError {
            NUMBER_MISSING("Money amount or factor must not be null"),
            CURRENCY_MISSING("Money currency must not be null"),
            NUMBER_OUT_OF_RANGE("Money amount or factor must not have more than " + DIGIT_LIMIT
                               + " integer or fraction digits");
            private final String message;
            General(String message) {
                this.message = message;
            }
            @Override
            public String message() {
                return message;
            }
        }
    }

    /// Create an amount, without rounding.
    ///
    /// @param amount   the amount; trailing zeros beyond the currency's fraction digits are dropped
    /// @param currency the currency
    /// @return Result containing the Money, or a [MoneyError]
    public static Result<Money> money(BigDecimal amount, Currency currency) {
        return withMinorUnit(currency).flatMap(valid -> exact(amount, valid));
    }

    /// The two-column database mapping: `amount` and `currency`.
    ///
    /// @return the descriptor; reading goes through [Currency#currency(String)] and the factory
    public static ValueMapping<Money, Columns> valueMapping() {
        return ValueMapping.valueMapping(Money::toColumns, Money::fromColumns);
    }

    /// Add an amount in the same currency.
    ///
    /// @param other the amount to add
    /// @return Result containing the sum, or [MoneyError.CurrencyMismatch]
    public Result<Money> add(Money other) {
        return sameCurrency(other).flatMap(same -> money(amount.add(same.amount), currency));
    }

    /// Subtract an amount in the same currency. The result may be negative.
    ///
    /// @param other the amount to subtract
    /// @return Result containing the difference, or [MoneyError.CurrencyMismatch]
    public Result<Money> subtract(Money other) {
        return sameCurrency(other).flatMap(same -> money(amount.subtract(same.amount), currency));
    }

    /// Compare with an amount in the same currency.
    ///
    /// @param other the amount to compare with
    /// @return Result containing a negative, zero or positive number as this amount is less than, equal to or greater
    ///         than the other, or [MoneyError.CurrencyMismatch]
    public Result<Integer> compare(Money other) {
        return sameCurrency(other).map(same -> amount.compareTo(same.amount));
    }

    /// Multiply by a factor and round to the currency's fraction digits.
    ///
    /// @param factor the factor
    /// @param mode   how to round the product
    /// @return Result containing the product, or a [MoneyError]
    public Result<Money> multiply(BigDecimal factor, RoundingMode mode) {
        return scaled(factor, currency, mode);
    }

    /// Convert to another currency: multiply by the rate and round to the target's fraction digits.
    ///
    /// @param target the currency of the result
    /// @param rate   units of `target` for one unit of this currency
    /// @param mode   how to round the result
    /// @return Result containing the amount in `target`, or a [MoneyError]
    public Result<Money> convert(Currency target, BigDecimal rate, RoundingMode mode) {
        return scaled(rate, target, mode);
    }

    private Result<Money> scaled(BigDecimal factor, Currency target, RoundingMode mode) {
        return inRange(factor).flatMap(valid -> rounded(amount.multiply(valid), target, mode));
    }

    private Result<Money> sameCurrency(Money other) {
        return Verify.ensure(other, this::hasCurrencyOf, this::mismatch);
    }

    private boolean hasCurrencyOf(Money other) {
        return currency.equals(other.currency);
    }

    private Cause mismatch(Money other) {
        return MoneyError.CurrencyMismatch.currencyMismatch(currency, other.currency);
    }

    private Columns toColumns() {
        return Columns.columns(amount, currency.code());
    }

    private static Result<Money> fromColumns(Columns columns) {
        return Currency.currency(columns.currency()).flatMap(currency -> money(columns.amount(), currency));
    }

    private static Result<Money> rounded(BigDecimal value, Currency currency, RoundingMode mode) {
        return withMinorUnit(currency).flatMap(valid -> money(round(value, valid, mode), valid));
    }

    // UNNECESSARY leaves the value alone: the factory then refuses it as a typed failure where setScale would throw.
    private static BigDecimal round(BigDecimal value, Currency currency, RoundingMode mode) {
        return mode == RoundingMode.UNNECESSARY
               ? value
               : value.setScale(currency.fractionDigits(), mode);
    }

    private static Result<Money> exact(BigDecimal amount, Currency currency) {
        return inRange(amount).filter(value -> MoneyError.ExcessDigits.excessDigits(value, currency),
                                      value -> fits(value, currency))
                      .map(value -> new Money(value.setScale(currency.fractionDigits()),
                                              currency));
    }

    private static boolean fits(BigDecimal value, Currency currency) {
        return value.stripTrailingZeros()
                    .scale() <= currency.fractionDigits();
    }

    private static Result<Currency> withMinorUnit(Currency currency) {
        return Verify.ensure(currency, Verify.Is::notNull, MoneyError.General.CURRENCY_MISSING).filter(MoneyError.NoMinorUnit::noMinorUnit,
                                                                                                       Money::hasMinorUnit);
    }

    private static boolean hasMinorUnit(Currency currency) {
        return currency.fractionDigits() >= 0;
    }

    private static Result<BigDecimal> inRange(BigDecimal value) {
        return Verify.ensure(value, Verify.Is::notNull, MoneyError.General.NUMBER_MISSING).filter(MoneyError.General.NUMBER_OUT_OF_RANGE,
                                                                                                  Money::withinLimit);
    }

    private static boolean withinLimit(BigDecimal value) {
        return value.scale() <= DIGIT_LIMIT && (long) value.precision() - value.scale() <= DIGIT_LIMIT;
    }
}
