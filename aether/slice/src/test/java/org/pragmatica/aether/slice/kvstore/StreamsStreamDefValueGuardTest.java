// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

import org.pragmatica.aether.slice.ConsistencyMode;
import org.pragmatica.aether.slice.StreamConfigChange;
import org.pragmatica.aether.slice.StreamCompression;
import org.pragmatica.aether.slice.StreamDeclaration;
import org.pragmatica.aether.slice.TruncationDeclaration;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.RetentionCombinator;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.RetentionPolicy;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.StreamDefValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.StreamLifecycleState;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.StreamSettings;
import org.pragmatica.aether.slice.resource.ResourceAddress;
import org.pragmatica.aether.slice.stream.StreamAddress;
import org.pragmatica.lang.Option;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;


/// #1883, durability only increases: `StreamDefValue.admitsFrom` is the one enforcer, so a leader transaction that lowers `rf` or `cf`, changes
/// the partitions or the storage instance, or revives a tombstoned stream is refused by the applier and applies none of its mutations. So is a
/// change of maximum event size, encryption key id or truncation, which are fixed for a stream's life. Every
/// refusal is paired with the legal twin that differs from it in one component.
class StreamsStreamDefValueGuardTest {
    private static final long CREATED = 1_700_000_000_000L;
    private static final long INCARNATION = 7L;

    private StreamsKvHarness kv;
    private StreamAddress address;

    @BeforeEach
    void setUp() {
        kv = new StreamsKvHarness();
        address = StreamAddress.streamAddress("orders:events:1.0.0").unwrap();
    }

    private StreamDefValue def(int partitions, int rf, int cf, String instance, StreamLifecycleState state) {
        return def(partitions, rf, cf, instance, state, 100L);
    }

    private StreamDefValue def(int partitions,
                               int rf,
                               int cf,
                               String instance,
                               StreamLifecycleState state,
                               long maxCount) {
        var retention = RetentionPolicy.retentionPolicy(Option.none(),
                                                        Option.none(),
                                                        Option.some(maxCount),
                                                        false,
                                                        RetentionCombinator.ANY);

        return StreamDefValue.streamDefValue(address,
                                             partitions,
                                             rf,
                                             cf,
                                             instance,
                                             retention,
                                             state,
                                             CREATED,
                                             INCARNATION,
                                             settings(1_048_576L));
    }

    private static StreamSettings settings(long maxEventSizeBytes) {
        return StreamSettings.streamSettings(maxEventSizeBytes,
                                             ConsistencyMode.EVENTUAL,
                                             StreamCompression.NONE,
                                             Option.none(),
                                             Option.none());
    }

    private static StreamSettings encryptedWith(String keyId) {
        return StreamSettings.streamSettings(1_048_576L,
                                             ConsistencyMode.EVENTUAL,
                                             StreamCompression.NONE,
                                             Option.some(keyId),
                                             Option.none());
    }

    /// A declaration with truncation after `groupIdleExpiryMs`, none for none, and the expected ingress, which is not a fixed setting.
    private static StreamSettings declaring(Option<Long> groupIdleExpiryMs, long ingress) {
        var truncation = groupIdleExpiryMs.map(idle -> TruncationDeclaration.truncationDeclaration(Option.none(),
                                                                                                   Option.some(idle)));
        var declaration = StreamDeclaration.streamDeclaration(Option.none(),
                                                              truncation,
                                                              Option.none(),
                                                              Option.some(ingress));

        return StreamSettings.streamSettings(1_048_576L,
                                             ConsistencyMode.EVENTUAL,
                                             StreamCompression.NONE,
                                             Option.none(),
                                             Option.some(declaration));
    }

    private static StreamDefValue with(StreamDefValue from, long incarnation, StreamSettings settings) {
        return StreamDefValue.streamDefValue(from.address(),
                                             from.partitions(),
                                             from.rf(),
                                             from.cf(),
                                             from.storageInstance(),
                                             from.retention(),
                                             from.state(),
                                             from.createdAtMs(),
                                             incarnation,
                                             settings);
    }

    private StreamDefValue active() {
        var value = def(4, 3, 2, "streams", StreamLifecycleState.ACTIVE);

        assertThat(kv.step(Option.none(), value)).as("setup: an active definition commits").isTrue();

        return value;
    }

    /// An active definition holding `settings`, committed by its first write on a store of its own, so that a step from it is judged against it.
    private StreamDefValue activeWith(StreamSettings settings) {
        kv = new StreamsKvHarness();
        var value = with(def(4, 3, 2, "streams", StreamLifecycleState.ACTIVE), INCARNATION, settings);

        assertThat(kv.step(Option.none(), value)).as("setup: a definition with these settings commits").isTrue();

        return value;
    }

    private void assertRefused(StreamDefValue from, StreamDefValue to, String why) {
        assertThat(kv.step(Option.some(from), to)).as(why).isFalse();
        assertThat(kv.sidePresent).as("a refused transaction applies none of its mutations").isFalse();
        assertThat(kv.stored()).as("the committed value is untouched").isEqualTo(from);
    }

    private static void assertRefusedByName(StreamSettings from, StreamSettings to, String key) {
        assertThat(from.refusedChange(to).map(StreamConfigChange::key)).isEqualTo(Option.some(key));
    }

    @Test
    void cfDecrease_isRefused() {
        assertRefused(active(), def(4, 3, 1, "streams", StreamLifecycleState.ACTIVE), "cf 2 -> 1");
    }

    @Test
    void rfDecrease_isRefused() {
        assertRefused(active(), def(4, 2, 2, "streams", StreamLifecycleState.ACTIVE), "rf 3 -> 2");
    }

    @Test
    void partitionsChange_isRefused() {
        var from = active();

        assertRefused(from, def(8, 3, 2, "streams", StreamLifecycleState.ACTIVE), "partitions 4 -> 8");
        assertRefused(from, def(2, 3, 2, "streams", StreamLifecycleState.ACTIVE), "partitions 4 -> 2");
    }

    @Test
    void incarnationChange_isRefused() {
        var from = active();

        assertRefused(from, with(from, INCARNATION + 1, from.settings()), "incarnation 7 -> 8");
        assertRefused(from, with(from, INCARNATION - 1, from.settings()), "incarnation 7 -> 6");
    }

    @Test
    void settingsChange_ofTheSameIncarnation_isAdmitted() {
        var from = active();
        var settings = StreamSettings.streamSettings(1_048_576L,
                                                     ConsistencyMode.STRONG,
                                                     StreamCompression.NONE,
                                                     Option.none(),
                                                     Option.none());
        var to = with(from, INCARNATION, settings);

        assertThat(kv.step(Option.some(from), to)).as("consistencyMode EVENTUAL -> STRONG").isTrue();
        assertThat(kv.stored()).as("the new settings are committed").isEqualTo(to);
    }

    @Test
    void maxEventSizeChange_isRefused() {
        var from = active();

        assertRefused(from, with(from, INCARNATION, settings(4_096L)), "maxEventSizeBytes 1048576 -> 4096");
        assertRefused(from, with(from, INCARNATION, settings(2_097_152L)), "maxEventSizeBytes 1048576 -> 2097152");
        assertRefusedByName(from.settings(), settings(4_096L), "max_event_size");
    }

    @Test
    void encryptionKeyIdChange_isRefused() {
        var plain = active();
        var encrypted = with(plain, INCARNATION, encryptedWith("key-1"));

        assertRefused(plain, encrypted, "encryptionKeyId none -> key-1");
        assertRefusedByName(plain.settings(), encrypted.settings(), "encryption_key_id");
        var from = activeWith(encryptedWith("key-1"));

        assertRefused(from, with(from, INCARNATION, settings(1_048_576L)), "encryptionKeyId key-1 -> none");
        assertRefused(from, with(from, INCARNATION, encryptedWith("key-2")), "encryptionKeyId key-1 -> key-2");
    }

    @Test
    void truncationChange_isRefused() {
        var undeclared = active();
        var truncated = with(undeclared, INCARNATION, declaring(Option.some(1_000L), 10L));

        assertRefused(undeclared, truncated, "truncation none -> declared");
        assertRefusedByName(undeclared.settings(), truncated.settings(), "[truncation]");
        var from = activeWith(declaring(Option.some(1_000L), 10L));

        assertRefused(from, with(from, INCARNATION, settings(1_048_576L)), "truncation declared -> none");
        assertRefused(from, with(from, INCARNATION, declaring(Option.some(2_000L), 10L)), "truncation 1000 -> 2000");
    }

    @Test
    void declarationChange_keepingTruncation_isAdmitted() {
        var from = activeWith(declaring(Option.some(1_000L), 10L));
        var to = with(from, INCARNATION, declaring(Option.some(1_000L), 20L));

        assertThat(kv.step(Option.some(from), to)).as("expected ingress 10 -> 20, truncation unchanged").isTrue();
    }

    @Test
    void storageInstanceChange_isRefused() {
        assertRefused(active(), def(4, 3, 2, "memory", StreamLifecycleState.ACTIVE), "storageInstance streams -> memory");
    }

    @Test
    void tombstonedToActive_isRefused() {
        var live = active();
        var tombstoned = def(4, 3, 2, "streams", StreamLifecycleState.TOMBSTONED);

        assertThat(kv.step(Option.some(live), tombstoned)).as("setup: ACTIVE -> TOMBSTONED is legal").isTrue();
        assertRefused(tombstoned, live, "TOMBSTONED -> ACTIVE");
    }

    @Test
    void durabilityRaiseAndRetentionChange_areAdmitted() {
        var from = active();

        assertThat(kv.step(Option.some(from),
                           def(4, 4, 3, "streams", StreamLifecycleState.ACTIVE, 500L))).as("rf 3 -> 4, cf 2 -> 3, retention")
                  .isTrue();
    }

    @Test
    void firstWrite_ofATombstonedStream_isRefused() {
        assertThat(kv.step(Option.none(),
                           def(4, 3, 2, "streams", StreamLifecycleState.TOMBSTONED))).as("a stream is created active")
                  .isFalse();
    }

    @Test
    void removal_isAdmittedOnlyOnceTombstoned() {
        var live = active();

        assertThat(kv.remove(live)).as("an active definition is not deleted from under its stream").isFalse();
        assertThat(kv.stored()).isEqualTo(live);
        var tombstoned = def(4, 3, 2, "streams", StreamLifecycleState.TOMBSTONED);

        assertThat(kv.step(Option.some(live), tombstoned)).isTrue();
        assertThat(kv.remove(tombstoned)).as("a tombstoned definition may be removed").isTrue();
        assertThat(kv.stored()).isNull();
    }
}
