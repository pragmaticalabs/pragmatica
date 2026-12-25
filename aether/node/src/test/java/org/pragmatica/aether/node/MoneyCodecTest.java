// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.math.BigDecimal;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.pragmatica.lang.vo.Currency;
import org.pragmatica.lang.vo.Money;
import org.pragmatica.serialization.FrameworkCodecs;
import org.pragmatica.serialization.SliceCodec;
import org.pragmatica.serialization.SystemTags;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Core [Money] and [Currency] (#3010) on the node codec: pinned tags, a lossless round trip, and a read that goes
/// through the factory, so bytes no factory would have produced fail instead of becoming a `Money`.
class MoneyCodecTest {
    private static final SliceCodec CODEC = NodeCodecs.nodeCodecs(FrameworkCodecs.frameworkCodecs());

    @Test
    void moneyAndCurrency_haveTheirAssignedSystemTags() {
        assertThat(SystemTags.tagFor("org.pragmatica.lang.vo.Currency")).isEqualTo(3370);
        assertThat(SystemTags.tagFor("org.pragmatica.lang.vo.Money")).isEqualTo(3371);
    }

    @ParameterizedTest
    @CsvSource({"10.50, USD", "-10.50, USD", "500, JPY", "1.234, BHD", "0, EUR", "12345678901234567890.12, EUR"})
    void money_roundTrips(String amount, String code) {
        var money = Money.money(new BigDecimal(amount), currency(code)).unwrap();

        assertThat(CODEC.<Money> read(written(money))).isEqualTo(money);
    }

    /// The wire form: Money's tag, the framed amount, then Currency's tag and its code.
    @Test
    void money_isWrittenAsAmountThenCurrencyCode() {
        var expected = Unpooled.buffer();

        SliceCodec.writeCompact(expected, 3371);
        CODEC.write(expected, new BigDecimal("10.50"));
        SliceCodec.writeCompact(expected, 3370);
        SliceCodec.writeString(expected, "USD");

        assertThat(written(Money.money(new BigDecimal("10.50"), currency("USD")).unwrap())).isEqualTo(expected);
    }

    @Test
    void currency_roundTrips() {
        assertThat(CODEC.<Currency> read(written(currency("CHF")))).isEqualTo(currency("CHF"));
    }

    @ParameterizedTest
    @CsvSource({"1.005, USD, more fraction digits", "500.5, JPY, more fraction digits", "1, XAU, no minor unit"})
    void money_decodedAgainstTheInvariant_isRefused(String amount, String code, String reason) {
        var foreign = written(new Money(new BigDecimal(amount), currency(code)));

        assertThatThrownBy(() -> CODEC.read(foreign)).isInstanceOf(IllegalArgumentException.class)
                                                     .hasMessageContaining(reason);
    }

    /// The canonical constructor stands in for a peer that wrote another scale: the read restores the currency's.
    @Test
    void money_decodedWithAnotherScale_getsTheScaleOfItsCurrency() {
        var decoded = CODEC.<Money> read(written(new Money(new BigDecimal("500.00"), currency("JPY"))));

        assertThat(decoded).isEqualTo(Money.money(new BigDecimal("500"), currency("JPY")).unwrap());
    }

    @Test
    void currency_unknownCode_isRefused() {
        var buffer = Unpooled.buffer();

        SliceCodec.writeCompact(buffer, SystemTags.tagFor("org.pragmatica.lang.vo.Currency"));
        SliceCodec.writeString(buffer, "ZZZ");

        assertThatThrownBy(() -> CODEC.read(buffer)).isInstanceOf(IllegalArgumentException.class)
                                                    .hasMessageContaining("ZZZ");
    }

    private static ByteBuf written(Object value) {
        var buffer = Unpooled.buffer();

        CODEC.write(buffer, value);

        return buffer;
    }

    private static Currency currency(String code) {
        return Currency.currency(code).unwrap();
    }
}
