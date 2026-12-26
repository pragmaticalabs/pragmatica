// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

import java.util.List;

import io.netty.buffer.ByteBuf;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.slice.kvstore.AetherKey.NodeLeaseKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.NodeRecordKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeLeaseValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeRecordValue;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.LeaderKey;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.cluster.state.kvstore.StructuredKey;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.serialization.Deserializer;
import org.pragmatica.serialization.Serializer;

import static org.assertj.core.api.Assertions.assertThat;

/// Tripwire for invariant NoLeaseForDepartedNode (membership plan lane L2, flips in L10). Today the lease fence is inert: a lease put for a
/// node whose committed record is DEPARTED is ACCEPTED. The enabled test pins that behaviour; the real assertion (refused) sits beside it,
/// `@Disabled`, and L10 enables it and deletes the enabled half.
class LeaseAfterDepartedAcceptedTripwireTest {
    private static final NodeId NODE = NodeId.nodeId("core-7").unwrap();
    private static final LeaderValue LEADER = new LeaderValue(NODE, 5L);

    private KVStore<StructuredKey, Object> store;

    @BeforeEach
    void setUp() {
        store = new KVStore<>(MessageRouter.mutable(),
                              new Serializer() {
                                  @Override
                                  public <T> void write(ByteBuf buffer, T value) {}
                              },
                              new Deserializer() {
                                  @Override
                                  public <T> T read(ByteBuf buffer) {
                                      return null;
                                  }
                              });
        apply(new KVCommand.Put<>(LeaderKey.INSTANCE, LEADER));
    }

    private void apply(KVCommand<StructuredKey> command) {
        store.process(store.createBatch(List.of(command)));
    }

    private boolean commitDeparted() {
        var key = NodeRecordKey.nodeRecordKey(NODE);
        var departed = NodeRecordValue.nodeRecordValue(1L,
                                                       NodePhase.DEPARTED,
                                                       NodeRecordRole.CORE,
                                                       Option.none(),
                                                       Option.none(),
                                                       Option.none(),
                                                       Option.none(),
                                                       Option.none(),
                                                       Option.none(),
                                                       Option.none(),
                                                       0L,
                                                       0,
                                                       Option.none());
        var mutation = new KVCommand.Mutation<StructuredKey, Object>(key, Option.none(), Option.option(departed));
        var command = new KVCommand.LeaderTransaction<StructuredKey, Object>(key, "tx", LEADER, List.of(), List.of(mutation));

        return ((KVCommand.TransactionResult) store.process(store.createBatch(List.of(command))).getFirst()).accepted();
    }

    @Test
    void leasePut_afterTheNodeIsDeparted_isAccepted_today() {
        var lease = NodeLeaseKey.nodeLeaseKey(NODE);

        assertThat(commitDeparted()).as("precondition: the DEPARTED record is committed").isTrue();
        apply(new KVCommand.Put<>(lease, NodeLeaseValue.nodeLeaseValue(1)));

        assertThat(store.get(lease).isPresent()).as("flip in L10: enable NoLeaseForDepartedNode (a lease put for a DEPARTED node is refused)").isTrue();
    }

    @Disabled("#4776: enable when a lease write for a departed node is refused, and delete leasePut_afterTheNodeIsDeparted_isAccepted_today")
    @Test
    void leasePut_afterTheNodeIsDeparted_isRefused() {
        var lease = NodeLeaseKey.nodeLeaseKey(NODE);

        assertThat(commitDeparted()).as("precondition: the DEPARTED record is committed").isTrue();
        apply(new KVCommand.Put<>(lease, NodeLeaseValue.nodeLeaseValue(1)));

        assertThat(store.get(lease).isPresent()).as("NoLeaseForDepartedNode: a lease put for a DEPARTED node is refused").isFalse();
    }
}
