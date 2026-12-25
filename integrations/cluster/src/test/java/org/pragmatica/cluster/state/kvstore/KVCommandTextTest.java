// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.cluster.state.kvstore;

import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.StateMachine.Batch;
import org.pragmatica.consensus.rabia.CorrelationId;
import org.pragmatica.consensus.rabia.Phase;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Synchronous.Decision;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Synchronous.Propose;
import org.pragmatica.consensus.rabia.StateValue;
import org.pragmatica.lang.Option;

import static org.assertj.core.api.Assertions.assertThat;

/// The text of a command, a store notification, or a consensus message holding commands names kind and key, never a
/// value: these texts are what the log lines of the consensus engine print.
class KVCommandTextTest {
    private static final String VALUE = "planted-value";
    private static final Key KEY = new Key("setting-one");
    private static final NodeId NODE = NodeId.nodeId("core-1").unwrap();

    private record Key(String id) implements StructuredKey {}

    @Test
    void commandText_namesKindAndKey_neverTheValue() {
        assertThat(commands()).allSatisfy(command -> assertThat(command.toString()).contains(command.getClass().getSimpleName(), KEY.id())
                                                                                   .doesNotContain(VALUE));
    }

    /// A command kind added later must join the sample above.
    @Test
    void commandText_isCheckedForEveryCommandKind() {
        var checked = commands().stream().map(Object::getClass).collect(Collectors.toSet());

        assertThat(checked).isEqualTo(leafKinds(KVCommand.class).collect(Collectors.toSet()));
    }

    @Test
    void notificationText_namesKindAndKey_neverTheValue() {
        List<KVStoreNotification<Key>> notifications =
            List.of(new KVStoreNotification.ValuePut<>(new KVCommand.Put<>(KEY, VALUE), Option.some(VALUE)),
                    new KVStoreNotification.ValueGet<>(new KVCommand.Get<>(KEY), Option.some(VALUE)),
                    new KVStoreNotification.ValueRemove<>(new KVCommand.Remove<>(KEY), Option.some(VALUE)));

        assertThat(notifications).allSatisfy(item -> assertThat(item.toString()).contains(item.getClass().getSimpleName(), KEY.id())
                                                                                .doesNotContain(VALUE));
    }

    @Test
    void consensusMessageText_namesKeys_neverTheValue() {
        var batch = new Batch<>(Batch.Id.randomId(), List.of(CorrelationId.randomCorrelationId()), 1L, commands());
        var messages = List.of(batch,
                               new Propose<>(NODE, Phase.ZERO, batch),
                               new Decision<>(NODE, Phase.ZERO, StateValue.V1, batch));

        assertThat(messages).allSatisfy(message -> assertThat(message.toString()).contains(KEY.id()).doesNotContain(VALUE));
    }

    private static List<KVCommand<Key>> commands() {
        return List.of(new KVCommand.Put<>(KEY, VALUE),
                       new KVCommand.Get<>(KEY),
                       new KVCommand.Noop<>(KEY),
                       new KVCommand.Remove<>(KEY, Option.some(VALUE)),
                       KVCommand.FencedWrite.fencedWrite(List.of(new KVCommand.Put<>(KEY, VALUE))),
                       new KVCommand.LeaderTransaction<>(KEY,
                                                         "tx-1",
                                                         LeaderValue.leaderValue(NODE, 1),
                                                         List.of(new KVCommand.ReadWitness<>(KEY, Option.some(VALUE))),
                                                         List.of(new KVCommand.Mutation<>(KEY, Option.some(VALUE), Option.some(VALUE)))));
    }

    private static Stream<Class<?>> leafKinds(Class<?> kind) {
        return Option.option(kind.getPermittedSubclasses())
                     .map(kinds -> Arrays.stream(kinds).<Class<?>> flatMap(KVCommandTextTest::leafKinds))
                     .or(() -> Stream.of(kind));
    }
}
