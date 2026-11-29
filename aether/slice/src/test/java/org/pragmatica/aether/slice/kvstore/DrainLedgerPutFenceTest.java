// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;

import org.pragmatica.aether.artifact.ArtifactBase;
import org.pragmatica.aether.slice.kvstore.AetherKey.DrainLedgerKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceTargetKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.DrainLedger;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValuePut;
import org.pragmatica.cluster.state.kvstore.LeaderKey;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.cluster.state.kvstore.StructuredKey;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.drain.AcceptId;
import org.pragmatica.consensus.drain.OpenDrain;
import org.pragmatica.consensus.drain.Origin;
import org.pragmatica.lang.Option;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.serialization.Deserializer;
import org.pragmatica.serialization.Serializer;

import io.netty.buffer.ByteBuf;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;


/// #3413 P5a, r3 Enforcer 1 (value half), red (3) first arm: with a ledger COMMITTED, a bare `Put(DrainLedgerKey, v)` through the real applier
/// leaves the stored value unchanged and publishes no `ValuePut`, because `DrainLedger` is `LeaderAuthorized`. The key-absent arm is
/// `DrainLedgerKeyFenceTest`'s. The in-run control puts a value under a plain key and sees the notification, so the silence is the marker's
/// and not a router that publishes nothing.
class DrainLedgerPutFenceTest {
    private static final NodeId NODE = NodeId.nodeId("core-7").unwrap();
    private static final NodeId TARGET = NodeId.nodeId("core-3").unwrap();
    private static final LeaderValue LEADER = new LeaderValue(NODE, 5L);

    private final List<Object> published = new ArrayList<>();
    private KVStore<StructuredKey, Object> store;

    @BeforeEach
    void setUp() {
        var router = MessageRouter.mutable();

        router.addRoute(ValuePut.class, (Consumer<ValuePut>) published::add);
        store = new KVStore<>(router,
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

    private static DrainLedger ledgerOf(boolean started) {
        var open = OpenDrain.openDrain(TARGET,
                                       AcceptId.acceptId(UUID.randomUUID()),
                                       0L,
                                       Origin.OPERATOR,
                                       started,
                                       Option.none());

        return new DrainLedger(List.of(open), List.of());
    }

    private boolean commit(DrainLedger ledger) {
        var mutation = new KVCommand.Mutation<StructuredKey, Object>(DrainLedgerKey.INSTANCE,
                                                                     Option.none(),
                                                                     Option.option(ledger));
        var command = new KVCommand.LeaderTransaction<StructuredKey, Object>(DrainLedgerKey.INSTANCE,
                                                                             "tx",
                                                                             LEADER,
                                                                             List.of(),
                                                                             List.of(mutation));

        return ((KVCommand.TransactionResult) store.process(store.createBatch(List.of(command)))
                                                   .getFirst()).accepted();
    }

    @Test
    void bareLedgerPut_overACommittedLedger_isDropped_withNoNotification() {
        var committed = ledgerOf(false);
        var plainKey = SliceTargetKey.sliceTargetKey(ArtifactBase.artifactBase("com.example:svc").unwrap());

        apply(new KVCommand.Put<>(plainKey, "control"));
        assertThat(published).as("control: a put under a plain key is published").isNotEmpty();
        assertThat(commit(committed)).as("the ledger commits through the leader transaction").isTrue();
        published.clear();
        apply(new KVCommand.Put<>(DrainLedgerKey.INSTANCE, ledgerOf(true)));
        assertThat(store.get(DrainLedgerKey.INSTANCE).or((Object) null)).as("the committed ledger is unchanged")
                  .isSameAs(committed);
        assertThat(published).as("a dropped put publishes nothing").isEmpty();
    }
}
