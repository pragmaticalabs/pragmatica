// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.lang;

import org.junit.jupiter.api.Test;
import org.pragmatica.lang.io.CoreError;

import static org.assertj.core.api.Assertions.assertThat;

/// #4081 (O-1219-4081): a cause that carries an exception keeps the exception's text in `message()` for logs; its client text
/// never carries it. Must-fail: a response for an exception-carrying error must not contain the exception's message.
class HoldsThrowableTest {
    private static final String SENTINEL = "SENTINEL-4081-core-exception-text";

    @Test
    void coreErrorException_clientMessageNeverCarriesTheExceptionMessage() {
        var cause = new CoreError.Exception(new IllegalStateException(SENTINEL));

        assertThat(cause.message()).contains(SENTINEL);
        assertThat(cause.clientMessage()).doesNotContain(SENTINEL);
    }

    @Test
    void clientMessage_isTheFixedTextNamingOnlyTheFailureClass() {
        var cause = new CoreError.Exception(new IllegalStateException(SENTINEL));

        assertThat(cause.clientMessage()).isEqualTo("Internal error: Exception");
    }

    record Wrapper(Cause origin) implements Cause.Wrapped {
        @Override
        public String message() {
            return "wrapped: " + origin.message();
        }
    }

    @Test
    void wrapperOverAHoldingCause_derivesItsClientTextFromTheHoldersClientText() {
        var wrapper = new Wrapper(new CoreError.Exception(new IllegalStateException(SENTINEL)));

        assertThat(wrapper.message()).contains(SENTINEL);
        assertThat(wrapper.clientMessage()).isEqualTo("Internal error: Exception");
    }
}
