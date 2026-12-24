// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.util.HashMap;

import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.deployment.membership.committed.DrainCommandMessage;
import org.pragmatica.aether.deployment.membership.committed.NodeDrainGate.DrainInput;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.serialization.FrameworkCodecs;
import org.pragmatica.serialization.SystemTags;

import static org.assertj.core.api.Assertions.assertThat;

/// Membership Wave 1, lane L6b (C-L6B-1): the leader's DrainCommand crosses the cluster network as a direct message, so it needs
/// the pinned tag 3150 of the membership block 3130..3169, registration in the node codec under that pin, and a lossless binary
/// round trip that keeps the core command it carries.
class DrainCommandMessageCodecTest {
    private static final String FQCN = "org.pragmatica.aether.deployment.membership.committed.DrainCommandMessage";
    private static final DrainInput.DrainCommand COMMAND = DrainInput.DrainCommand.drainCommand(NodeId.nodeId("core-4").unwrap(),
                                                                                                0xB1L,
                                                                                                7L,
                                                                                                3L,
                                                                                                5L);
    private static final DrainCommandMessage MESSAGE = DrainCommandMessage.drainCommandMessage(NodeId.nodeId("core-1").unwrap(),
                                                                                              COMMAND);

    @Test
    void drainCommandMessage_hasItsAssignedSystemTag() {
        assertThat(SystemTags.tagFor(FQCN)).isEqualTo(3150);
    }

    @Test
    void drainCommandMessage_isRegisteredInTheNodeCodecUnderItsPin() {
        var tagsByName = new HashMap<String, Integer>();

        NodeCodecs.nodeCodecs(FrameworkCodecs.frameworkCodecs())
                  .registeredTypes()
                  .forEach((type, codec) -> tagsByName.put(type.getCanonicalName(), codec.tag()));

        assertThat(tagsByName).containsEntry(FQCN, 3150);
    }

    @Test
    void drainCommandMessage_roundTrips_andCarriesTheCoreCommand() {
        var codec = NodeCodecs.nodeCodecs(FrameworkCodecs.frameworkCodecs());
        var first = Unpooled.buffer();

        codec.write(first, MESSAGE);
        var encoded = ByteBufUtil.getBytes(first);
        Object decoded = codec.read(first);
        var second = Unpooled.buffer();

        codec.write(second, decoded);

        assertThat(decoded).isEqualTo(MESSAGE);
        assertThat(((DrainCommandMessage) decoded).command()).isEqualTo(COMMAND);
        assertThat(ByteBufUtil.getBytes(second)).isEqualTo(encoded);
        assertThat(first.readableBytes()).as("bytes left after decoding").isZero();
    }
}
