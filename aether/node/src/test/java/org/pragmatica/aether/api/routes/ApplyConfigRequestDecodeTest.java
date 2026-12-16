// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.api.routes;

import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;
import org.pragmatica.aether.api.ManagementApiResponses.ApplyConfigRequest;
import org.pragmatica.http.routing.JsonCodecAdapter;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.type.TypeToken;

import static org.assertj.core.api.Assertions.assertThat;

/// `ApplyConfigRequest.expectedVersion` is the same primitive-`long` fence scale and upgrade carry (#1424): an OMITTED field
/// is refused at decode, never read as the `0` wildcard. Jackson 3.2 changed an absent primitive to read as zero; the
/// mapper builder's `StrictPrimitivesModule` restores the refusal (#3752). The scale and upgrade siblings are
/// `ClusterConfigRoutesScaleFenceTest` and `ClusterConfigRoutesUpgradeFenceTest`; this was the one fence record with no pin.
class ApplyConfigRequestDecodeTest {
    @Test
    void applyConfigRequest_omittedExpectedVersion_isRefusedAtDecode_neverReadAsZero() {
        var decoded = decodeThroughWiredCodec("{\"tomlContent\":\"[cluster]\"}");

        assertThat(decoded.isFailure()).as("an omitted expectedVersion must not decode: " + decoded).isTrue();
    }

    @Test
    void applyConfigRequest_nullExpectedVersion_isRefusedAtDecode_neverReadAsZero() {
        var decoded = decodeThroughWiredCodec("{\"tomlContent\":\"[cluster]\",\"expectedVersion\":null}");

        assertThat(decoded.isFailure()).as("a null expectedVersion must not decode: " + decoded).isTrue();
    }

    @Test
    void applyConfigRequest_explicitExpectedVersion_decodes() {
        var decoded = decodeThroughWiredCodec("{\"tomlContent\":\"[cluster]\",\"expectedVersion\":4}");

        assertThat(decoded.isSuccess()).as(decoded.toString()).isTrue();
        assertThat(decoded.unwrap().expectedVersion()).isEqualTo(4L);
    }

    private static Result<ApplyConfigRequest> decodeThroughWiredCodec(String json) {
        return JsonCodecAdapter.defaultCodec().deserialize(json.getBytes(StandardCharsets.UTF_8),
                                                           TypeToken.typeToken(ApplyConfigRequest.class));
    }
}
