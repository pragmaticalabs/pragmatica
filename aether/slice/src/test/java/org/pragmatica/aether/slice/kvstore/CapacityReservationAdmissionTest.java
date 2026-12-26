// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.stream.Collectors;

import io.netty.buffer.ByteBuf;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.slice.kvstore.AetherKey.CapacityReservationKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.AdmissionState;
import org.pragmatica.aether.slice.kvstore.AetherValue.CapacityReservationPhase;
import org.pragmatica.aether.slice.kvstore.AetherValue.CapacityReservationValue;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVCommand.Refusal;
import org.pragmatica.cluster.state.kvstore.KVCommand.RefusalKind;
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
import static org.pragmatica.aether.slice.kvstore.AetherValue.AdmissionState.ADMITTED;
import static org.pragmatica.aether.slice.kvstore.AetherValue.AdmissionState.DELETING;
import static org.pragmatica.aether.slice.kvstore.AetherValue.AdmissionState.DRAINED;
import static org.pragmatica.aether.slice.kvstore.AetherValue.AdmissionState.KEPT;
import static org.pragmatica.aether.slice.kvstore.AetherValue.AdmissionState.NOT_ADMITTED;
import static org.pragmatica.aether.slice.kvstore.AetherValue.AdmissionState.UNKNOWN;

/// The admission of a capacity reservation (#4778) through a real `KVStore`.
///
/// Invariant: ADMITTED and DELETING of one reservation exclude each other, whichever is committed first and whichever leader proposes it. Enforcers:
/// the expected value of the mutation for two proposals built from one read, `TransitionFenced` on the reservation for a proposal built after it.
class CapacityReservationAdmissionTest {
    private static final LeaderValue OLD_LEADER = new LeaderValue(NodeId.nodeId("core-1").unwrap(), 5L);
    private static final LeaderValue NEW_LEADER = new LeaderValue(NodeId.nodeId("core-2").unwrap(), 6L);
    private static final CapacityReservationKey KEY = new CapacityReservationKey(NodeId.nodeId("core-9").unwrap());
    private static final CapacityReservationValue RESERVED =
        new CapacityReservationValue("east", "binding", "core", CapacityReservationPhase.DISPATCHED).withAdmission(NOT_ADMITTED);
    /// Every step between two different states that the store accepts.
    private static final Map<AdmissionState, Set<AdmissionState>> STEPS =
        Map.of(NOT_ADMITTED, Set.of(ADMITTED, KEPT, DELETING),
               ADMITTED, Set.of(DRAINED, KEPT, DELETING),
               DRAINED, Set.of(KEPT, DELETING),
               KEPT, Set.of(DELETING),
               DELETING, Set.of(),
               UNKNOWN, Set.of(ADMITTED, DRAINED, KEPT, DELETING));

    private KVStore<StructuredKey, Object> store;
    private int sequence;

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
        elect(OLD_LEADER);
    }

    private void elect(LeaderValue leader) {
        store.process(store.createBatch(List.of(new KVCommand.Put<StructuredKey, Object>(LeaderKey.INSTANCE, leader))));
        assertThat(store.get(LeaderKey.INSTANCE)).isEqualTo(Option.some(leader));
    }

    private Option<RefusalKind> propose(LeaderValue leader, Option<CapacityReservationValue> read, Option<CapacityReservationValue> next) {
        var mutation = new KVCommand.Mutation<StructuredKey, Object>(KEY, read.map(Object.class::cast), next.map(Object.class::cast));
        var command = new KVCommand.LeaderTransaction<StructuredKey, Object>(KEY, "tx-" + sequence++, leader, List.of(), List.of(mutation));

        return ((KVCommand.TransactionResult) store.process(store.createBatch(List.of(command))).getFirst()).refusal().map(Refusal::kind);
    }

    private Option<RefusalKind> step(LeaderValue leader, CapacityReservationValue read, AdmissionState next) {
        return propose(leader, Option.some(read), Option.some(read.withAdmission(next)));
    }

    /// Commits a reservation in `state` by accepted steps only.
    private CapacityReservationValue committed(AdmissionState state) {
        var first = RESERVED.withAdmission(state == NOT_ADMITTED ? NOT_ADMITTED : UNKNOWN);

        assertThat(propose(OLD_LEADER, Option.none(), Option.some(first))).isEqualTo(Option.none());
        assertThat(step(OLD_LEADER, first, state)).isEqualTo(Option.none());

        return first.withAdmission(state);
    }

    private void inEveryState(Consumer<AdmissionState> check) {
        for (var state : AdmissionState.values()) {
            setUp();
            check.accept(state);
        }
    }

    private AdmissionState admission() {
        return ((CapacityReservationValue) store.get(KEY).unwrap()).admission();
    }

    @Test
    void theStoreAcceptsExactlyTheStepsOfTheTable() {
        inEveryState(this::assertAcceptedSteps);
    }

    private void assertAcceptedSteps(AdmissionState from) {
        var accepted = Arrays.stream(AdmissionState.values())
                             .filter(next -> next != from)
                             .filter(next -> acceptedFrom(from, next))
                             .collect(Collectors.toSet());

        assertThat(accepted).as("steps from %s", from).isEqualTo(STEPS.get(from));
    }

    private boolean acceptedFrom(AdmissionState from, AdmissionState next) {
        setUp();

        return step(OLD_LEADER, committed(from), next).isEmpty();
    }

    @Test
    void aRewriteThatKeepsTheAdmission_isAccepted() {
        inEveryState(this::assertRewriteAccepted);
    }

    private void assertRewriteAccepted(AdmissionState state) {
        var before = committed(state);
        var after = before.withPhase(CapacityReservationPhase.OBSERVED).withInstanceId("i-1");

        assertThat(propose(OLD_LEADER, Option.some(before), Option.some(after))).isEqualTo(Option.none());
        assertThat(admission()).isEqualTo(state);
    }

    @Test
    void aFirstWrite_recordsOnlyAStateNoStepLeadsTo_orAnAdmittedNode() {
        var accepted = Arrays.stream(AdmissionState.values())
                             .filter(this::acceptedFirst)
                             .collect(Collectors.toSet());

        assertThat(accepted).isEqualTo(Set.of(NOT_ADMITTED, ADMITTED, UNKNOWN));
    }

    private boolean acceptedFirst(AdmissionState state) {
        setUp();

        return propose(OLD_LEADER, Option.none(), Option.some(RESERVED.withAdmission(state))).isEmpty();
    }

    @Test
    void admittedFirst_theDeletionReadBeforeIt_isRefused() {
        var read = committed(NOT_ADMITTED);

        assertThat(step(OLD_LEADER, read, ADMITTED)).isEqualTo(Option.none());
        assertThat(step(OLD_LEADER, read, DELETING)).isEqualTo(Option.some(RefusalKind.EXPECTED));
        assertThat(admission()).isEqualTo(ADMITTED);
    }

    @Test
    void deletingFirst_theAdmissionReadBeforeIt_isRefused() {
        var read = committed(NOT_ADMITTED);

        assertThat(step(OLD_LEADER, read, DELETING)).isEqualTo(Option.none());
        assertThat(step(OLD_LEADER, read, ADMITTED)).isEqualTo(Option.some(RefusalKind.EXPECTED));
        assertThat(admission()).isEqualTo(DELETING);
    }

    /// The new leader reads the committed DELETING, so its expected value matches: only the step rule of the value refuses it.
    @Test
    void deletingByTheOldLeader_theAdmissionOfTheNewLeader_isRefusedAtCommit() {
        assertThat(step(OLD_LEADER, committed(NOT_ADMITTED), DELETING)).isEqualTo(Option.none());

        elect(NEW_LEADER);

        assertThat(step(NEW_LEADER, RESERVED.withAdmission(DELETING), ADMITTED)).isEqualTo(Option.some(RefusalKind.ARM));
        assertThat(admission()).isEqualTo(DELETING);
    }

    @Test
    void admittedByTheOldLeader_theDeletionTheOldLeaderStillHolds_isRefusedAfterTheChange() {
        var read = committed(NOT_ADMITTED);

        elect(NEW_LEADER);

        assertThat(step(OLD_LEADER, read, DELETING)).isEqualTo(Option.some(RefusalKind.LEADER));
        assertThat(step(NEW_LEADER, read, ADMITTED)).isEqualTo(Option.none());
        assertThat(step(NEW_LEADER, read, DELETING)).isEqualTo(Option.some(RefusalKind.EXPECTED));
        assertThat(admission()).isEqualTo(ADMITTED);
    }

    @Test
    void anAutomaticDeletion_isBuiltOnlyFromAMachineNeverAdmittedOrDrained_anOperatorsFromAny() {
        assertThat(deletableBy(DeletionRequester.AUTOMATIC)).isEqualTo(Set.of(NOT_ADMITTED, DRAINED));
        assertThat(deletableBy(DeletionRequester.OPERATOR)).isEqualTo(Set.of(AdmissionState.values()));
    }

    private static Set<AdmissionState> deletableBy(DeletionRequester requester) {
        return Arrays.stream(AdmissionState.values())
                     .filter(state -> RESERVED.withAdmission(state).deleting(requester).filter(next -> next.admission() == DELETING).isPresent())
                     .collect(Collectors.toSet());
    }

    @Test
    void onlyAnAdmittedOrUnrecordedNode_takesWork() {
        var idle = Arrays.stream(AdmissionState.values())
                         .filter(state -> !state.takesWork())
                         .collect(Collectors.toSet());

        assertThat(idle).isEqualTo(Set.of(NOT_ADMITTED, DRAINED, KEPT, DELETING));
    }

    @Test
    void aReservationBuiltWithoutAnAdmission_isUnknown_andTakesWork() {
        var unrecorded = new CapacityReservationValue("east", "binding", "core", CapacityReservationPhase.OBSERVED);

        assertThat(unrecorded.admission()).isEqualTo(UNKNOWN);
        assertThat(unrecorded.admission().takesWork()).isTrue();
    }

    @Test
    void aReservationIsRemovedInAnyAdmission() {
        inEveryState(this::assertRemovable);
    }

    private void assertRemovable(AdmissionState state) {
        assertThat(propose(OLD_LEADER, Option.some(committed(state)), Option.none())).isEqualTo(Option.none());
        assertThat(store.get(KEY).isEmpty()).isTrue();
    }
}
