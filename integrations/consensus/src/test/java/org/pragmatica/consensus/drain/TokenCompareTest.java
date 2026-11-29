// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.consensus.drain;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// The three-valued comparison the drain readers use; moved here from aether-deployment with the type (its existing
/// seam test there still exercises it through the new import).
class TokenCompareTest {
    @Test
    void compare_zeroOnEitherSide_isUnknown() {
        assertThat(TokenCompare.compare(0, 7)).isEqualTo(TokenCompare.UNKNOWN);
        assertThat(TokenCompare.compare(7, 0)).isEqualTo(TokenCompare.UNKNOWN);
        assertThat(TokenCompare.compare(0, 0)).isEqualTo(TokenCompare.UNKNOWN);
    }

    @Test
    void compare_nonZero_isEqualOrDifferentByValue() {
        assertThat(TokenCompare.compare(5, 5)).isEqualTo(TokenCompare.KNOWN_EQUAL);
        assertThat(TokenCompare.compare(5, 6)).isEqualTo(TokenCompare.KNOWN_DIFFERENT);
    }
}
