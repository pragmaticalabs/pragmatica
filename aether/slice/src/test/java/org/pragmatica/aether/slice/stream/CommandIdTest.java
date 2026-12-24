// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.stream;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.pragmatica.aether.slice.stream.StreamIdentityCodecs.CODEC;
import static org.pragmatica.aether.slice.stream.StreamIdentityCodecs.commandBytes;
import static org.pragmatica.aether.slice.stream.StreamIdentityCodecs.roundTrip;

/// A `CommandId` is non-blank, at most 128 characters, all ASCII; refused on the Java path and on the codec decode path.
class CommandIdTest {
    private static final String LONGEST = "a".repeat(128);
    private static final String TOO_LONG = "a".repeat(129);
    private static final List<String> BLANK_OR_NON_ASCII = List.of("", " ", "   ", "caf\u00e9", "\u043a\u043e\u043c\u0430");

    @Nested
    class JavaPath {
        @Test
        void commandId_refusesBlankAndNonAscii() {
            for (var value : BLANK_OR_NON_ASCII) {
                assertThat(CommandId.commandId(value).isFailure()).as("factory '%s'", value).isTrue();
                assertThatThrownBy(() -> new CommandId(value)).as("constructor '%s'", value)
                                                              .isInstanceOf(IllegalArgumentException.class);
            }
        }

        @Test
        void commandId_refusesMoreThan128Characters() {
            assertThat(CommandId.commandId(TOO_LONG).isFailure()).isTrue();
            assertThatThrownBy(() -> new CommandId(TOO_LONG)).isInstanceOf(IllegalArgumentException.class);
        }

        @Test
        void commandId_accepts128AsciiCharacters() {
            assertThat(CommandId.commandId(LONGEST).unwrap().value()).isEqualTo(LONGEST);
        }
    }

    @Nested
    class CodecPath {
        @Test
        void decode_roundTripsAValidId() {
            var original = CommandId.commandId(LONGEST).unwrap();

            assertThat(roundTrip(original)).isEqualTo(original);
        }

        @Test
        void decode_acceptsForgedBytesCarryingAValidId() {
            assertThat((CommandId) CODEC.read(commandBytes("order-17"))).isEqualTo(CommandId.commandId("order-17").unwrap());
        }

        @Test
        void decode_refusesBlankAndNonAscii() {
            for (var value : BLANK_OR_NON_ASCII) {
                assertThatThrownBy(() -> CODEC.read(commandBytes(value))).as("wire bytes '%s'", value)
                                                                         .satisfies(thrown -> assertThat(rootCause(thrown)).isInstanceOf(IllegalArgumentException.class));
            }
        }

        @Test
        void decode_refusesMoreThan128Characters() {
            assertThatThrownBy(() -> CODEC.read(commandBytes(TOO_LONG))).satisfies(thrown -> assertThat(rootCause(thrown)).isInstanceOf(IllegalArgumentException.class));
        }
    }

    private static Throwable rootCause(Throwable thrown) {
        return thrown.getCause() == null
               ? thrown
               : rootCause(thrown.getCause());
    }
}
