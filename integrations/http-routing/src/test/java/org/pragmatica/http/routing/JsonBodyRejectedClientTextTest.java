// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.http.routing;

import org.pragmatica.lang.Cause;
import org.pragmatica.lang.type.TypeToken;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;


/// #2108: the 400 a refused JSON body answers states the decoder's client text, never its `message()`, which may carry
/// text a client must not read. The decoder's cause here has a sentinel in `message()` and a fixed `clientMessage()`.
class JsonBodyRejectedClientTextTest {
    private static final String SENTINEL = "SECRET-/etc/x";

    private record Decoder(String message, String clientMessage) implements Cause {}

    @Test
    void jsonBodyRejected_statesTheDecodersClientTextNotItsMessage() {
        var rejected = JsonBodyRejected.jsonBodyRejected("Order", new Decoder(SENTINEL, "field 'id' is missing"));

        assertThat(rejected.message()).contains("Order").contains("field 'id' is missing").doesNotContain(SENTINEL);
        assertThat(rejected.origin().message()).contains(SENTINEL);
    }

    @Test
    void clientMessage_keepsTheTypeName_whenTheDecoderHidesItsMessage() {
        var rejected = JsonBodyRejected.jsonBodyRejected("Order", new Decoder(SENTINEL, "field 'id' is missing"));

        assertThat(rejected.clientMessage()).isEqualTo("Invalid JSON body for Order: field 'id' is missing");
    }

    @Test
    void jsonBodyRejected_namesTheElementType_ofACollectionBody() {
        var rejected = JsonBodyRejected.jsonBodyRejected(new TypeToken<List<Order>>() {}, new Decoder(SENTINEL, "bad"));

        assertThat(rejected.type()).isEqualTo("List<Order>");
    }

    record Order(String id) {}
}
