// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.environment;

import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;


/// #2108 (C-2108-1): each environment failure built from a caught throwable keeps that throwable's text in `message()`
/// (for the log) and answers a FIXED client text naming the failure class. The throwable's message is a sentinel.
class FixedClientTextEnvironmentTest {
    private static final String SENTINEL = "SECRET-/etc/x";
    private static final Throwable FAILURE = new RuntimeException(SENTINEL);

    @Test
    void provisionFailed_clientMessageNeverCarriesTheThrowableText() {
        assertHidesSentinel(new EnvironmentError.ProvisionFailed(Option.some("cx22"), Option.some("fsn1"), FAILURE));
    }

    @Test
    void terminateFailed_clientMessageNeverCarriesTheThrowableText() {
        assertHidesSentinel(new EnvironmentError.TerminateFailed(new InstanceId("i-1"), FAILURE));
    }

    @Test
    void capacityUnavailable_clientMessageNeverCarriesTheThrowableText() {
        assertHidesSentinel(new EnvironmentError.CapacityUnavailable("eu-1a", FAILURE));
    }

    @Test
    void listInstancesFailed_clientMessageNeverCarriesTheThrowableText() {
        assertHidesSentinel(new EnvironmentError.ListInstancesFailed(FAILURE));
    }

    @Test
    void secretResolutionFailed_clientMessageNeverCarriesTheThrowableText() {
        assertHidesSentinel(new EnvironmentError.SecretResolutionFailed("secret/path", FAILURE));
    }

    @Test
    void discoveryFailed_clientMessageNeverCarriesTheThrowableText() {
        assertHidesSentinel(new EnvironmentError.DiscoveryFailed("peers", FAILURE));
    }

    private static void assertHidesSentinel(Cause cause) {
        assertThat(cause.message()).contains(SENTINEL);
        assertThat(cause.clientMessage()).doesNotContain(SENTINEL);
    }
}
