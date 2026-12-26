// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import org.pragmatica.aether.slice.kvstore.AetherKeyWriteRule.Fence;
import org.pragmatica.aether.slice.stream.OwnerEpoch;
import org.pragmatica.cluster.state.kvstore.*;
import org.pragmatica.lang.NullReturn;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.serialization.Deserializer;
import org.pragmatica.serialization.Serializer;
import org.pragmatica.aether.slice.generation.CursorScope;
import org.pragmatica.aether.slice.generation.Epoch;
import org.pragmatica.aether.slice.generation.RewindEpoch;

import io.netty.buffer.ByteBuf;
import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.Test;

import static org.mockito.Mockito.doReturn;
import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;


/// The table of [AetherKeyWriteRule] against the store: every key type is put twice through a [KVStore].
///
/// Keys and values are mocks of the record types, so each carries exactly its type's markers. The stubs make every
/// value fence refuse the second value, so this shows THAT a fenced key is not overwritten, not which of several fences
/// refused it.
class AetherKeyWriteRuleTest {
    private static final Set<Fence> REFUSES_FIRST_PLAIN_PUT = Set.of(Fence.LEADER_ONLY, Fence.BOUND_HOLDER);

    @Test
    void writeRule_givesAReason_exactlyWhenNothingFences() {
        assertThat(keyTypes().filter(AetherKeyWriteRuleTest::contradictsItsFences)).extracting(Class::getSimpleName)
                  .isEmpty();
    }

    private static boolean contradictsItsFences(Class<? extends AetherKey> keyType) {
        var rule = AetherKeyWriteRule.writeRuleOf(mock(keyType));

        return rule.lastWriterWinsReason()
                   .isPresent() != rule.fences()
                                       .isEmpty();
    }

    @Test
    void writeRule_valueTypesGiveTheSameFences() {
        keyTypes().forEach(this::writeRule_valueTypesGiveTheSameFencesFor);
    }

    private void writeRule_valueTypesGiveTheSameFencesFor(Class<? extends AetherKey> keyType) {
        var key = mock(keyType);
        var rule = AetherKeyWriteRule.writeRuleOf(key);

        for (var valueType : rule.valueTypes()) {
            assertThat(Stream.of(Fence.values()).filter(fence -> fence.judges(keyType, valueType))).as(valueType.getSimpleName())
                      .containsExactlyInAnyOrderElementsOf(rule.fences());
        }
    }

    @Test
    void writeRule_declaresTheValueNamedAfterTheKey() {
        keyTypes().forEach(this::writeRule_declaresTheValueNamedAfterTheKeyFor);
    }

    private void writeRule_declaresTheValueNamedAfterTheKeyFor(Class<? extends AetherKey> keyType) {
        var name = keyType.getSimpleName();
        var expected = switch (keyType.getName().substring(keyType.getName().indexOf('$') + 1)) {
            case "DrainLedgerKey" -> List.of("DrainLedger");
            case "NodeIdentityKey" -> List.of("NodeLifecycleValue");
            case "EntityCheckpointKey" -> List.of("EntityFoldCheckpointValue");
            case "ConsumerGroupKey" -> List.of("ConsumerGroupValue", "ConsumerGroupTombstone");
            default -> List.of(name.substring(0,
                                              name.length() - "Key".length()) + "Value");
        };

        assertThat(AetherKeyWriteRule.writeRuleOf(mock(keyType)).valueTypes()).extracting(Class::getSimpleName)
                  .containsExactlyElementsOf(expected);
    }

    @Test
    void writeRule_coversTheBackupFixturePairs() {
        for (var fixture : BackupFixtures.FIXTURES) {
            assertThat(AetherKeyWriteRule.writeRuleOf(fixture.key()).valueTypes()).contains(fixture.value().getClass());
        }
    }

    @Test
    void secondPlainPut_followsTheDeclaredRule() {
        var softly = new SoftAssertions();

        keyTypes().forEach(keyType -> putTwice(softly, keyType));
        softly.assertAll();
    }

    /// #4546: a value of a type the table does not name is not stored, so no write escapes the rule stated for its key.
    @Test
    void plainPut_ofAValueTheTableDoesNotName_isRefused() {
        var softly = new SoftAssertions();

        keyTypes().forEach(keyType -> putForeign(softly, keyType));
        softly.assertAll();
    }

    @Test
    void valueType_coversExactlyTheValueTypesOfTheRule() {
        keyTypes().forEach(this::valueType_coversTheValueTypesOf);
    }

    private void valueType_coversTheValueTypesOf(Class<? extends AetherKey> keyType) {
        var key = guarded(mock(keyType));
        var declared = key.valueType();
        var listed = AetherKeyWriteRule.writeRuleOf(key).valueTypes();

        if (listed.size() == 1) {
            assertThat(declared).as(keyType.getSimpleName()).isEqualTo(listed.getFirst());
        } else {
            assertThat(declared.getPermittedSubclasses()).as(keyType.getSimpleName())
                      .containsExactlyInAnyOrderElementsOf(listed);
        }
    }

    private void putForeign(SoftAssertions softly, Class<? extends AetherKey> keyType) {
        var key = guarded(mock(keyType));
        // As in putTwice: the store drops every plain put of such a key, and a test run that sends one fails the build (#3885).
        if (AetherKeyWriteRule.writeRuleOf(key).fences().contains(Fence.FENCED_WRITE_ONLY)) {
            return;
        }

        var store = store();
        // A real value type that the table lists for another key only: the drop is decided by the type, not by the class being unknown.
        var foreign = key instanceof AetherKey.QuorumHeartbeatKey
                      ? mock(AetherValue.SpokesmanValue.class)
                      : mock(AetherValue.QuorumHeartbeatValue.class);

        put(store, key, foreign);
        softly.assertThat(store.get(key).isEmpty())
              .as("foreign value stored under %s", keyType.getSimpleName())
              .isTrue();
    }

    private void putTwice(SoftAssertions softly, Class<? extends AetherKey> keyType) {
        var key = guarded(mock(keyType));
        var rule = AetherKeyWriteRule.writeRuleOf(key);

        rule.valueTypes().forEach(valueType -> putTwice(softly, key, valueType, rule.fences()));
    }

    private void putTwice(SoftAssertions softly,
                          AetherKey key,
                          Class<? extends AetherValue> valueType,
                          Set<Fence> fences) {
        // Not put here: the store drops every plain put of such a key, and the build fails a test run that sends one
        // outside the store's own tests (#3885), which are where that refusal is shown.
        if (fences.contains(Fence.FENCED_WRITE_ONLY)) {
            return;
        }

        var store = store();
        var merged = mock(valueType);
        var first = value(valueType, true, merged);
        var second = value(valueType, false, merged);
        var name = valueType.getSimpleName();
        // An assignment-guarded key is written by the holder of the assignment: commit that authority first.
        if (key instanceof AssignmentGuarded assignment) {
            put(store, (AetherKey) assignment.guardKey(), value(AetherValue.ConsumerGroupTombstone.class, true, merged));
        }

        put(store, key, first);
        // A plain put cannot create these: the writer is not the leader, or the guarding record is not there.
        if (fences.stream().anyMatch(REFUSES_FIRST_PLAIN_PUT::contains)) {
            softly.assertThat(store.get(key).isEmpty()).as("first put of %s refused, fences %s", name, fences).isTrue();

            return;
        }

        softly.assertThat(store.get(key).or(second)).as("first put of %s, fences %s", name, fences).isSameAs(first);
        put(store, key, second);
        var stored = store.get(key).or(first);

        if (fences.isEmpty()) {
            softly.assertThat(stored).as(name).isSameAs(second);
        } else if (fences.contains(Fence.MERGE)) {
            softly.assertThat(stored).as(name).isSameAs(merged);
        } else {
            softly.assertThat(stored).as("second put of %s, fences %s", name, fences).isNotSameAs(second);
        }
    }

    private static Stream<Class<? extends AetherKey>> keyTypes() {
        return leaves(AetherKey.class);
    }

    @SuppressWarnings("unchecked")
    private static Stream<Class<? extends AetherKey>> leaves(Class<?> type) {
        return type.isSealed()
               ? Stream.of(type.getPermittedSubclasses()).flatMap(AetherKeyWriteRuleTest::leaves)
               : Stream.of((Class<? extends AetherKey>) type);
    }

    /// Gives a guarding key something to be guarded by, which the empty store does not hold.
    private static <K extends AetherKey> K guarded(K key) {
        doCallRealMethod().when(key).valueType();

        if (key instanceof HolderGuarded holder) {
            var guard = mock(StructuredKey.class);

            when(holder.holderKey()).thenReturn(some(guard));
        }

        if (key instanceof PresenceGuarded presence) {
            var required = mock(StructuredKey.class);

            when(presence.requiredKey()).thenReturn(required);
        }

        if (key instanceof AssignmentGuarded assignment) {
            var authority = mock(AetherKey.SliceTargetKey.class);

            // The seeded authority is a tombstone, so the mocked key declares that type.
            doReturn(AetherValue.ConsumerGroupTombstone.class).when(authority).valueType();

            when(assignment.guardKey()).thenReturn(authority);
        }

        return key;
    }

    /// A value of `valueType` whose fences admit it over nothing and refuse the second one over the first.
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static AetherValue value(Class<? extends AetherValue> valueType, boolean first, AetherValue merged) {
        AetherValue value = mock(valueType);
        long number = first
                      ? 2L
                      : 1L;
        var name = first
                   ? "a"
                   : "b";

        if (value instanceof AssignmentTokenBearing claim) {
            when(claim.guardToken()).thenReturn("token");
        }

        if (value instanceof VersionFenced version) {
            when(version.fenceVersion()).thenReturn(1L);
        }

        if (value instanceof HolderFenced holder) {
            when(holder.fenceHolder()).thenReturn(name);
        }

        if (value instanceof HolderBound bound) {
            when(bound.boundHolder()).thenReturn(some(name));
        }

        if (value instanceof MonotonicFenced monotonic) {
            when(monotonic.fenceWatermark()).thenReturn(number);
        }

        if (value instanceof IncarnationFenced incarnation) {
            when(incarnation.fenceIncarnation()).thenReturn(number);
        }

        if (value instanceof CommunityFenced community) {
            when(community.fenceCommunity()).thenReturn(name);
        }

        if (value instanceof TransitionFenced transition) {
            when(transition.admitsFrom(none())).thenReturn(first);
        }

        if (value instanceof EpochBearing epoch) {
            var type = returnType(valueType, "fenceEpoch");

            when(epoch.fenceEpoch()).thenReturn(ordered(type, number));
            when(epoch.fenceKind()).thenReturn((Class) type);
        }

        if (value instanceof OwnerFenced owner) {
            var node = mock(returnType(valueType, "fenceOwner"));

            when(owner.fenceOwner()).thenReturn(node);
        }

        if (value instanceof ScopedMonotonic scoped) {
            when(scoped.scope()).thenReturn(ordered(returnType(valueType, "scope"), 1L));
            when(scoped.watermark()).thenReturn(number);
        }

        if (value instanceof GrowOnlyMergeable mergeable) {
            when(mergeable.mergeInto((GrowOnlyMergeable) any())).thenReturn((GrowOnlyMergeable) merged);
        }

        return value;
    }

    private static Class<?> returnType(Class<?> valueType, String method) {
        return Stream.of(valueType.getMethods())
                     .filter(candidate -> candidate.getName()
                                                   .equals(method) && !candidate.isBridge())
                     .toList()
                     .getFirst()
                     .getReturnType();
    }

    /// The `number`-th element of an ordered type a fence compares.
    private static Comparable<?> ordered(Class<?> type, long number) {
        if (type == Epoch.class) {
            return Epoch.epoch(number, number, number);
        }

        if (type == RewindEpoch.class) {
            return RewindEpoch.rewindEpoch(number, number, number);
        }

        if (type == OwnerEpoch.class) {
            return OwnerEpoch.ownerEpoch(number, number).unwrap();
        }

        return type == CursorScope.class
               ? CursorScope.cursorScope(RewindEpoch.rewindEpoch(number, number, number),
                                         Epoch.epoch(number, number, number))
               : number;
    }

    private static KVStore<AetherKey, AetherValue> store() {
        return new KVStore<>(MessageRouter.mutable(),
                             new Serializer() {
                                 @Override
                                 public <T> void write(ByteBuf buffer, T value) {}
                             },
                             new Deserializer() {
                                 @NullReturn
                                 @Override
                                 public <T> T read(ByteBuf buffer) {
                                     return null;
                                 }
                             });
    }

    private static void put(KVStore<AetherKey, AetherValue> store, AetherKey key, AetherValue value) {
        KVCommand<AetherKey> command = new KVCommand.Put<>(key, value);

        store.process(store.createBatch(List.of(command)));
    }
}
