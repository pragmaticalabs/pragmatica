// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.stream;

import java.util.List;
import java.util.Random;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// The one text form of a uid (CTO s58: one formatter for the anchor, the refs and the stream KV keys). Invariant: `streamUid(String)` accepts exactly the image
/// of `text`. Enforcer: the canonical pattern in `StreamUid.streamUid(String)`. Failing inputs: uppercase, the short form `1-1-1-1-1`, 35 and 37 characters,
/// a sign, a non-hex digit, whitespace, the empty string. `text` equals `java.util.UUID` rendering, which is what `StreamNames` used before.
class StreamUidTextTest {
    @Test
    void text_isTheCanonicalLowercaseUuidForm() {
        assertThat(StreamUid.streamUid(1L, 1L).text()).isEqualTo("00000000-0000-0001-0000-000000000001");
        assertThat(StreamUid.streamUid(-1L, Long.MIN_VALUE).text()).isEqualTo("ffffffff-ffff-ffff-8000-000000000000");
    }

    @Test
    void parse_ofText_isTheIdentity_overSeededUidsAndTheEdges() {
        var random = new Random(7L);
        var edges = List.of(StreamUid.streamUid(0L, 0L), StreamUid.streamUid(-1L, -1L), StreamUid.streamUid(Long.MIN_VALUE, Long.MAX_VALUE));

        edges.forEach(uid -> assertThat(StreamUid.streamUid(uid.text()).unwrap()).isEqualTo(uid));

        for (var index = 0; index < 2_000; index++) {
            var uid = StreamUid.streamUid(random.nextLong(), random.nextLong());

            assertThat(StreamUid.streamUid(uid.text()).unwrap()).isEqualTo(uid);
            assertThat(uid.text()).isEqualTo(new UUID(uid.high(), uid.low()).toString());
        }
    }

    @Test
    void parse_refusesEveryOtherSpelling() {
        var canonical = "01234567-89ab-cdef-8765-43210fedcba9";
        var bad = List.of(canonical.toUpperCase(),
                          "1-1-1-1-1",
                          canonical.substring(1),
                          canonical + "0",
                          "+1234567-89ab-cdef-8765-43210fedcba9",
                          "0123456g-89ab-cdef-8765-43210fedcba9",
                          canonical.replace('-', '_'),
                          " " + canonical,
                          canonical + "\n",
                          "");

        bad.forEach(text -> assertThat(StreamUid.streamUid(text).isFailure()).as("refused: '" + text + "'").isTrue());
    }
}
