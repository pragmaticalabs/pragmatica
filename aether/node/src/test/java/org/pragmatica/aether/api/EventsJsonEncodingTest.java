// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.api;

import java.util.List;
import java.util.Map;

import org.pragmatica.aether.api.ClusterEvent.Severity;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.hlc.HlcTimestamp;
import org.pragmatica.json.JsonMapper;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;


/// #4064: every string field of the `/ws/events` payload parses back to the string that was written, control characters included.
class EventsJsonEncodingTest {
    private static final JsonMapper MAPPER = JsonMapper.defaultJsonMapper();
    private static final String HOSTILE = "line one\nline two\r\t\u0001 \"quoted\" back\\slash";

    @Test
    void eventsJson_controlCharactersInEveryStringField_parseBackUnchanged() {
        var at = new HlcTimestamp(HlcTimestamp.pack(1_756_800_000_000L, 0), new NodeId("node-1"));
        var event = new ClusterEvent.NodeJoined(at, Severity.INFO, HOSTILE, Map.of(HOSTILE, HOSTILE));

        var parsed = MAPPER.readTree(ManagementServerImpl.buildEventsJson(List.of(event)));

        assertThat(parsed.isSuccess()).as("the payload is valid JSON").isTrue();
        parsed.onSuccess(tree -> {
            var written = tree.get(0);

            assertThat(written.get("summary").asString()).isEqualTo(HOSTILE);
            assertThat(written.get("details").get(HOSTILE).asString()).isEqualTo(HOSTILE);
        });
    }
}
