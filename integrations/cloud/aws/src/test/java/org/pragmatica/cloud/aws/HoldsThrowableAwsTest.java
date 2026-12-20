// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.cloud.aws;

import org.junit.jupiter.api.Test;
import org.pragmatica.lang.Option;

import static org.assertj.core.api.Assertions.assertThat;


/// #4081 (O-1219-4081): a signing failure that carries a Throwable keeps its details in `message()` for logs and hides them from `clientMessage()`.
class HoldsThrowableAwsTest {
    private static final String SENTINEL = "SENTINEL-4081-aws-exception-text";

    @Test
    void signingError_clientMessageNeverCarriesTheThrowableText() {
        var error = new AwsError.SigningError(SENTINEL, Option.some(new IllegalStateException(SENTINEL)));

        assertThat(error.message()).contains(SENTINEL);
        assertThat(error.clientMessage()).doesNotContain(SENTINEL);
    }
}
