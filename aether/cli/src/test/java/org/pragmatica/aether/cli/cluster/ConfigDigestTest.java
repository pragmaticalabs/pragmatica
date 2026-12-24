// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.cli.cluster;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// TimeSpan PR0 (#4059), R-INV: the identity is a digest of the committed bytes, never of what they parse to.
class ConfigDigestTest {

    /// Pairs that a parse would identify (an integer and its quoted string; one inline-table string vs two keys) must keep
    /// distinct identities, because the identity is taken over the bytes.
    @Test
    void configDigest_distinguishesBytesThatParseAlike() {
        assertThat(ConfigDigest.configDigest("x = 1")).isNotEqualTo(ConfigDigest.configDigest("x = \"1\""));
        assertThat(ConfigDigest.configDigest("{a=\"b,c=d\"}")).isNotEqualTo(ConfigDigest.configDigest("{a=\"b\", c=\"d\"}"));
    }

    /// The wire format is pinned: `b1:` + hex SHA-256 of the UTF-8 text, computed once with
    /// `printf '%s' 'x = 1' | shasum -a 256`.
    @Test
    void configDigest_fixture_equalsPinnedHex() {
        assertThat(ConfigDigest.configDigest("x = 1")).isEqualTo("b1:8ff436def1451285599a1b1ad70800493b8dcafde2912e1a38345633054e4c26");
    }
}
