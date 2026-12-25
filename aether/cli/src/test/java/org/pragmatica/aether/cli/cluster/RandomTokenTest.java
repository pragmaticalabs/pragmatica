// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.cli.cluster;

import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;


class RandomTokenTest {
    /// A first byte of `0xF8` encodes to a leading `-` (#4734).
    private static final byte DASH_LEADING = (byte) 0xF8;

    @Test
    void randomToken_drawBeginningWithDash_isDrawnAgain() {
        var draws = new ArrayDeque<>(List.of(DASH_LEADING, (byte) 0));
        var token = RandomToken.randomToken(bytes -> Arrays.fill(bytes, draws.pop()));

        assertThat(token).isEqualTo("A".repeat(43));
        assertThat(draws).isEmpty();
    }
}
