// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import io.netty.buffer.ByteBuf;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.pragmatica.aether.config.cluster.SourceProfile;
import org.pragmatica.aether.environment.*;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVCommand.RefusalKind;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.LeaderKey;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.rabia.ProtocolConfig;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.serialization.Deserializer;
import org.pragmatica.serialization.Serializer;
import org.pragmatica.testing.Pause;

import org.pragmatica.utility.warning.OperatorWarningSink;
import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.testing.PollUntil.pollUntil;

/// #3754 C1, lane (a): a leader-only external effect (terminate, and the create's dispatch) is issued only in the continuation of an
/// accepted leader transaction this node committed for it, and only while ONE accessor, [CapacityControlledLifecycle#activation],
/// still pairs a present leader with the generation read at submit. Every test drives the events in production order: the hook runs
/// inside the `apply` function, exactly where consensus would let the world move between the submit and its continuation.
@Timeout(20)
class CapacityFenceTest {
    private static final NodeId CORE = new NodeId("core");
    private static final NodeId SUCCESSOR = new NodeId("successor");
    private static final LeaderValue LEADER = new LeaderValue(CORE, 1);
    private static final SourceName EAST = SourceName.sourceName("east").unwrap();
    private static final NodeId NODE = new NodeId("first");
    private static final TimeSpan FIVE_SECONDS = TimeSpan.timeSpan(5).seconds();
    private static final long SECOND_NANOS = TimeUnit.SECONDS.toNanos(1);

    private static final String EAST_TOML = """
        config_version = "1.0.0"
        [cluster]
        name = "test"
        version = "1.0.0"
        [source.east]
        type = "forge"
        [source.east.core]
        count = 3
        """;

    private final KVStore<AetherKey, AetherValue> store = new KVStore<>(MessageRouter.mutable(), new Serializer() {
        @Override public <T> void write(ByteBuf buffer, T value) {}
    }, new Deserializer() {
        @Override public <T> T read(ByteBuf buffer) { return null; }
    });
    private final AtomicInteger creates = new AtomicInteger();
    private static final InstanceId INSTANCE = InstanceId.instanceId("i-1").unwrap();

    private final AtomicInteger terminates = new AtomicInteger();
    private final AtomicInteger listings = new AtomicInteger();
    private final AtomicBoolean leading = new AtomicBoolean(true);
    private final AtomicLong nano = new AtomicLong(1_000_000_000L);
    private final AtomicLong epoch = new AtomicLong(1_700_000_000_000L);
    /// Run just before / just after the witness transaction (the empty-mutation leader transaction) is applied, and just after the
    /// reservation of a create is committed.
    private Runnable beforeWitness = () -> {};
    private Runnable afterWitness = () -> {};
    private Runnable afterReserve = () -> {};

    private final NodeLifecycleManager provider = new NodeLifecycleManager() {
        @Override public Promise<InstanceInfo> provisionNode(ProvisionSpec spec) {
            creates.incrementAndGet();
            return Causes.<InstanceInfo>cause("Provider timed out after accepting request").promise();
        }
        @Override public Promise<InstanceInfo> provisionNode(ProvisionSpec spec, String binding) { return provisionNode(spec); }
        @Override public Promise<List<InstanceInfo>> instancesForNode(NodeId node, SourceName source, String binding) { return Promise.success(List.of()); }
        @Override public Promise<List<InstanceInfo>> instancesForNode(NodeId node, SourceName source) { return Promise.success(List.of()); }
        @Override public Promise<Unit> terminateNode(NodeId node, SourceName source, String binding) { return terminateNode(node); }
        @Override public Promise<Unit> terminateNode(NodeId node) {
            terminates.incrementAndGet();
            return Promise.unitPromise();
        }
        @Override public Promise<List<InstanceInfo>> ownInstancesOf(NodeId node, SourceName source, String binding) {
            return Promise.success(List.of(new InstanceInfo(INSTANCE, InstanceStatus.RUNNING, List.of(), InstanceType.ON_DEMAND, Map.of())));
        }
        @Override public Promise<Unit> terminateInstance(InstanceId instance, SourceName source, String binding) { return terminateNode(NODE); }
        @Override public Promise<ActionResult> executeAction(NodeAction action) { return Causes.<ActionResult>cause("unused").promise(); }
        @Override public Result<String> sourceBinding(SourceName source) { return Result.success("binding"); }
        @Override public boolean isCloudManaged() { return true; }
        @Override public Promise<List<InstanceInfo>> listInstances(Map<String, String> tagFilter) {
            listings.incrementAndGet();
            return Promise.success(List.of());
        }
        @Override public Promise<List<InstanceInfo>> listInstances(Map<String, String> filter, SourceName source, String binding) {
            listings.incrementAndGet();
            return Promise.success(List.of());
        }
    };

    private CapacityControlledLifecycle lifecycle = lifecycleWith(FIVE_SECONDS);

    private CapacityControlledLifecycle lifecycleWith(TimeSpan applyTimeout) {
        return CapacityControlledLifecycle.capacityControlledLifecycle(provider, CORE, store, this::apply, leading::get, () -> 5,
            SourceProfile.DEFAULT_REPLACEMENT_CEILING, epoch::get, nano::get, applyTimeout);
    }

    private Promise<List<Object>> apply(List<KVCommand<AetherKey>> commands) {
        var witness = commands.stream().anyMatch(CapacityFenceTest::isWitness);
        var reserves = commands.stream().anyMatch(CapacityFenceTest::reservesCapacity);

        if (witness) {
            beforeWitness.run();
        }
        var results = store.process(store.createBatch(commands));

        if (witness) {
            afterWitness.run();
        }

        if (reserves) {
            afterReserve.run();
        }
        return Promise.success(results);
    }

    private static boolean isWitness(KVCommand<?> command) {
        return command instanceof KVCommand.LeaderTransaction<?, ?> transaction && transaction.mutations().isEmpty();
    }

    private static boolean reservesCapacity(KVCommand<?> command) {
        return command instanceof KVCommand.LeaderTransaction<?, ?> transaction
               && transaction.mutations().stream().anyMatch(mutation -> mutation.key() instanceof AetherKey.CapacityReservationKey);
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private void seed(KVCommand command) { store.process(store.createBatch(List.of(command))); }

    private void initialize(int allocated) {
        seed(new KVCommand.Put<>(LeaderKey.INSTANCE, LEADER));
        seed(new KVCommand.Put<>(AetherKey.ClusterConfigKey.CURRENT,
            new AetherValue.ClusterConfigValue(Option.some(EAST_TOML), "test", "1.0.0", List.of(), 3, 3, "forge", 1, 0)));
        seed(new KVCommand.LeaderTransaction<>(AetherKey.CapacityLedgerKey.INSTANCE, UUID.randomUUID().toString(), LEADER, List.of(), List.of(
            new KVCommand.Mutation<AetherKey, AetherValue>(AetherKey.CapacityLedgerKey.INSTANCE, Option.none(),
                Option.some(new AetherValue.CapacityLedgerValue(allocated, 1, true))))));
    }

    private AetherValue.CapacityReservationValue observedReservation() {
        return new AetherValue.CapacityReservationValue("east", "binding", "worker", AetherValue.CapacityReservationPhase.OBSERVED);
    }

    /// A terminable node: initialized fleet, one OBSERVED reservation of `NODE`.
    private void terminable() {
        initialize(1);
        observeNode();
    }

    /// A terminable node with ledger room for two releases: a successful terminate releases the reservation and one ledger slot, so a test
    /// that terminates twice starts here and re-arms the reservation with [#observeNode()] before the second call.
    private void terminableTwice() {
        initialize(2);
        observeNode();
    }

    /// Seeds the OBSERVED reservation of `NODE`.
    private void observeNode() {
        var key = new AetherKey.CapacityReservationKey(NODE);

        seed(new KVCommand.LeaderTransaction<>(key, UUID.randomUUID().toString(), LEADER, List.of(), List.of(
            new KVCommand.Mutation<AetherKey, AetherValue>(key, Option.none(), Option.some(observedReservation())))));
    }

    private void releaseReservation() {
        var key = new AetherKey.CapacityReservationKey(NODE);

        seed(new KVCommand.LeaderTransaction<>(key, "released", LEADER, List.of(), List.of(
            new KVCommand.Mutation<AetherKey, AetherValue>(key, Option.some(observedReservation()), Option.none()))));
    }

    private void replaceLeader(LeaderValue next) { seed(new KVCommand.Put<>(LeaderKey.INSTANCE, next)); }

    /// What the instance observes when leadership is lost and regained between two of its own reads of the accessor.
    private void observedLossAndRegain() {
        leading.set(false);
        lifecycle.activation();
        leading.set(true);
        lifecycle.activation();
    }

    private ProvisionSpec spec(String node) {
        return ProvisionSpec.provisionSpec(InstanceType.ON_DEMAND, "size", "worker",
            ProvisionContext.forBootstrap(ClusterName.clusterName("test").unwrap(), "worker", EAST, node)).unwrap();
    }

    private AetherValue.CapacityLedgerValue ledger() {
        return store.getTyped(AetherKey.CapacityLedgerKey.INSTANCE, AetherValue.CapacityLedgerValue.class).unwrap();
    }

    private Option<AetherValue> reservation() {
        return store.get(new AetherKey.CapacityReservationKey(NODE));
    }

    /// The reservation before the terminate, with the control that there is one to keep (an absent-equals-absent check would be vacuous).
    private Option<AetherValue> reservationToKeep() {
        var reservation = reservation();

        assertThat(reservation.isPresent()).as("control: there is a reservation to keep").isTrue();
        return reservation;
    }

    /// F5: a refusal mutates nothing (the witness carries an empty mutation list): the reservation and the ledger, with its version, are
    /// exactly what they were before the terminate.
    private void assertRefusalLeftTheStoreUntouched(Option<AetherValue> reservationBefore, AetherValue.CapacityLedgerValue ledgerBefore) {
        assertThat(reservation()).as("the reservation is as it was before the refusal").isEqualTo(reservationBefore);
        assertThat(ledger()).as("the ledger and its version are unchanged after the refusal").isEqualTo(ledgerBefore);
    }

    /// A lifecycle whose witness transaction is answered by `answer` (given the witness's transaction id) instead of by the store; every
    /// other command goes to the store as usual.
    private CapacityControlledLifecycle answeringWitnessWith(Function<String, List<Object>> answer) {
        return CapacityControlledLifecycle.capacityControlledLifecycle(provider, CORE, store, commands -> commands.stream().filter(CapacityFenceTest::isWitness)
                                                                                                                  .findFirst()
                                                                                                                  .map(witness -> Promise.success(answer.apply(((KVCommand.LeaderTransaction<?, ?>) witness).transactionId())))
                                                                                                                  .orElseGet(() -> apply(commands)),
            leading::get, () -> 5, SourceProfile.DEFAULT_REPLACEMENT_CEILING, epoch::get, nano::get, FIVE_SECONDS);
    }

    private static void assertRefusedAs(Result<Unit> outcome, RefusalKind kind) {
        assertFailsWith(outcome, FenceFailure.LeadershipNotWitnessed.class);
        outcome.onFailure(cause -> assertThat(cause).isEqualTo(FenceFailure.LeadershipNotWitnessed.leadershipNotWitnessed(kind)));
    }

    private Result<Unit> terminate() {
        return lifecycle.terminateNode(NODE, EAST, "binding").await();
    }

    private static void assertFailsWith(Result<Unit> outcome, Class<? extends FenceFailure> type) {
        assertThat(outcome.isFailure()).as("the terminate failed: %s", outcome).isTrue();
        outcome.onFailure(cause -> assertThat(cause).isInstanceOf(type));
    }

    // ---- TA1, TA1p, TA1w, TA1g: the terminate ----

    /// TA1: the store names another leader when the witness is applied: the applier refuses it with LEADER, the provider is never asked,
    /// and the terminate FAILS with the typed cause.
    @Test
    void terminate_underAStoreNamingAnotherLeader_failsWithLeaderRefusal_andCallsNoProvider() {
        terminable();
        var reservationBefore = reservationToKeep();
        var ledgerBefore = ledger();
        beforeWitness = () -> replaceLeader(new LeaderValue(SUCCESSOR, 2));

        var outcome = terminate();

        assertFailsWith(outcome, FenceFailure.LeadershipNotWitnessed.class);
        outcome.onFailure(cause -> assertThat(cause).isEqualTo(FenceFailure.LeadershipNotWitnessed.leadershipNotWitnessed(RefusalKind.LEADER)));
        assertThat(terminates.get()).as("no provider call").isZero();
        assertRefusalLeftTheStoreUntouched(reservationBefore, ledgerBefore);
    }

    /// TA1p: stored leader, unchanged reservation: exactly ONE provider call, and the guard (the reservation exactly as `records()` read it)
    /// is accepted, which pins that `records().reservation` is the stored value the witness names.
    @Test
    void terminate_underTheStoredLeader_withAnUnchangedReservation_callsTheProviderExactlyOnce() {
        terminable();

        var outcome = terminate();

        assertThat(outcome.isSuccess()).as("terminate: %s", outcome).isTrue();
        assertThat(terminates.get()).as("exactly one provider call").isEqualTo(1);
    }

    /// TA1w: a release committed between the read and the witness: the guard is unequal, the applier refuses with WITNESS, zero calls.
    @Test
    void terminate_whenTheReservationIsReleasedBetweenTheReadAndTheWitness_failsWithWitnessRefusal_andCallsNoProvider() {
        terminable();
        reservationToKeep();
        var ledgerBefore = ledger();
        beforeWitness = this::releaseReservation;

        var outcome = terminate();

        assertFailsWith(outcome, FenceFailure.LeadershipNotWitnessed.class);
        outcome.onFailure(cause -> assertThat(cause).isEqualTo(FenceFailure.LeadershipNotWitnessed.leadershipNotWitnessed(RefusalKind.WITNESS)));
        assertThat(terminates.get()).as("no provider call").isZero();
        // the release is the competing writer's: the refusal leaves the reservation released and the ledger as it was
        assertRefusalLeftTheStoreUntouched(Option.none(), ledgerBefore);
    }

    /// TA1g: leadership lost and regained (both observed) between the submit and the accept: the witness is accepted, the continuation
    /// re-reads the accessor, sees another generation, and refuses with ActivationChanged: zero calls.
    @Test
    void terminate_whenLeadershipIsLostAndRegainedBetweenSubmitAndAccept_failsWithActivationChanged_andCallsNoProvider() {
        terminable();
        var reservationBefore = reservationToKeep();
        var ledgerBefore = ledger();
        afterWitness = this::observedLossAndRegain;

        var outcome = terminate();

        assertFailsWith(outcome, FenceFailure.ActivationChanged.class);
        assertThat(terminates.get()).as("no provider call").isZero();
        assertRefusalLeftTheStoreUntouched(reservationBefore, ledgerBefore);
    }

    // ---- TA1t, TA1c: the elapsed check ----

    /// TA1t: an injected monotonic clock advanced past the configured `applyTimeout` (5 s) between submit and the continuation.
    @Test
    void terminate_whenTheElapsedTimeExceedsTheConfiguredApplyTimeout_failsWithWitnessExpired_andCallsNoProvider() {
        terminable();
        var reservationBefore = reservationToKeep();
        var ledgerBefore = ledger();
        afterWitness = () -> nano.addAndGet(6 * SECOND_NANOS);

        var outcome = terminate();

        assertFailsWith(outcome, FenceFailure.WitnessExpired.class);
        assertThat(terminates.get()).as("no provider call").isZero();
        assertRefusalLeftTheStoreUntouched(reservationBefore, ledgerBefore);
    }

    /// TA1t, second case: the timeout is read from configuration, not a constant. With the default (30 s) a 6 s delay is healthy; with 5 s
    /// the same 6 s is refused (above), and 31 s is refused under the default.
    @Test
    void terminate_underTheDefaultApplyTimeout_acceptsSixSeconds_andRefusesThirtyOne() {
        terminableTwice();
        lifecycle = lifecycleWith(ProtocolConfig.DEFAULT_APPLY_TIMEOUT);
        afterWitness = () -> nano.addAndGet(6 * SECOND_NANOS);

        assertThat(terminate().isSuccess()).as("6 s under a 30 s timeout").isTrue();
        assertThat(terminates.get()).isEqualTo(1);

        observeNode();
        afterWitness = () -> nano.addAndGet(31 * SECOND_NANOS);
        var late = terminate();

        assertFailsWith(late, FenceFailure.WitnessExpired.class);
        assertThat(terminates.get()).as("the late witness issued nothing").isEqualTo(1);
    }

    /// TA1t, control: inside the timeout, and exactly at it (the check is a strict `>`), the effect proceeds: the check is not a refusal
    /// that always fires.
    @Test
    void terminate_whenTheElapsedTimeIsWithinOrExactlyAtTheApplyTimeout_callsTheProvider() {
        terminableTwice();
        afterWitness = () -> nano.addAndGet(4 * SECOND_NANOS);
        assertThat(terminate().isSuccess()).as("4 s of 5 s").isTrue();
        assertThat(terminates.get()).isEqualTo(1);

        observeNode();
        afterWitness = () -> nano.addAndGet(5 * SECOND_NANOS);
        assertThat(terminate().isSuccess()).as("exactly 5 s of 5 s").isTrue();
        assertThat(terminates.get()).isEqualTo(2);
    }

    /// TA1c: the epoch clock (`clock`) stepped backwards by an hour while the monotonic clock passes the timeout: the check still refuses.
    @Test
    void elapsedCheck_ignoresTheEpochClockSteppedBackwards() {
        terminable();
        afterWitness = () -> {
            epoch.addAndGet(-TimeUnit.HOURS.toMillis(1));
            nano.addAndGet(6 * SECOND_NANOS);
        };

        var outcome = terminate();

        assertFailsWith(outcome, FenceFailure.WitnessExpired.class);
        assertThat(terminates.get()).as("no provider call").isZero();
    }

    /// TA1c, the other direction: the epoch clock stepped forwards by an hour while no monotonic time passes: the effect is not refused.
    @Test
    void elapsedCheck_ignoresTheEpochClockSteppedForwards() {
        terminable();
        afterWitness = () -> epoch.addAndGet(TimeUnit.HOURS.toMillis(1));

        var outcome = terminate();

        assertThat(outcome.isSuccess()).as("terminate: %s", outcome).isTrue();
        assertThat(terminates.get()).isEqualTo(1);
    }

    // ---- the witness answer, the port's own entry, the defaults (lane b gaps k12 k41 k19 k26 k33 k35 k36 k38) ----

    /// k12: an accepted answer that carries ANOTHER transaction's id is not this witness's answer: the witness is refused (UNKNOWN: no
    /// result of this transaction), the provider is never asked.
    @Test
    void terminate_whenTheAnswerCarriesAnotherTransactionId_refusesTheWitness_andCallsNoProvider() {
        terminable();
        lifecycle = answeringWitnessWith(_ -> List.of(new KVCommand.TransactionResult("another-transaction", true)));

        var outcome = terminate();

        assertRefusedAs(outcome, RefusalKind.UNKNOWN);
        assertThat(terminates.get()).as("no provider call").isZero();
    }

    /// k41: an answer without the transaction (and, as the second case, a refused one that carries no kind) gives the UNKNOWN kind, not
    /// a guessed LEADER.
    @Test
    void terminate_whenTheAnswerLacksTheTransactionOrItsRefusalKind_refusesWithUnknown() {
        terminable();
        lifecycle = answeringWitnessWith(_ -> List.of());
        assertRefusedAs(terminate(), RefusalKind.UNKNOWN);

        lifecycle = answeringWitnessWith(id -> List.of(new KVCommand.TransactionResult(id, false)));
        assertRefusedAs(terminate(), RefusalKind.UNKNOWN);
        assertThat(terminates.get()).as("no provider call").isZero();
    }

    /// k19: the stored leader at SUBMIT is another node: the port itself answers NotLeader and the effect never runs. The store accepts
    /// a witness that names the stored leader, so only the submit-time `equals(self)` stands between the effect and a leader that is not
    /// this node.
    @Test
    void fenced_whenTheStoreNamesAnotherLeaderAtSubmit_failsWithNotLeader_andRunsNoEffect() {
        terminable();
        replaceLeader(new LeaderValue(SUCCESSOR, 2));
        var ran = new AtomicInteger();

        var outcome = lifecycle.fenced(List.of(), () -> {
            ran.incrementAndGet();
            return Promise.success("ran");
        }).await();

        assertThat(outcome.isFailure()).as("fenced: %s", outcome).isTrue();
        outcome.onFailure(cause -> assertThat(cause).isEqualTo(FenceFailure.NotLeader.notLeader()));
        assertThat(ran.get()).as("the effect did not run").isZero();
    }

    /// k26: the public port with NO guards still witnesses the leader: the leader replaced before the witness is applied refuses, and the
    /// effect does not run. (`terminate` always passes one guard, so only this entry covers an empty guard list.)
    @Test
    void fenced_withNoGuards_stillWitnessesTheLeader_andRunsNoEffectWhenItWasReplaced() {
        terminable();
        beforeWitness = () -> replaceLeader(new LeaderValue(SUCCESSOR, 2));
        var ran = new AtomicInteger();

        var outcome = lifecycle.fenced(List.of(), () -> {
            ran.incrementAndGet();
            return Promise.success("ran");
        }).await();

        assertThat(outcome.isFailure()).as("fenced: %s", outcome).isTrue();
        outcome.onFailure(cause -> assertThat(cause).isEqualTo(FenceFailure.LeadershipNotWitnessed.leadershipNotWitnessed(RefusalKind.LEADER)));
        assertThat(ran.get()).as("the effect did not run").isZero();
    }

    /// k33: the continuation's documented order is the elapsed check first, the activation re-read second: with BOTH the timeout passed
    /// and the activation changed, the refusal is WitnessExpired.
    @Test
    void terminate_whenBothTheTimeoutPassedAndTheActivationChanged_failsWithWitnessExpired() {
        terminable();
        afterWitness = () -> {
            observedLossAndRegain();
            nano.addAndGet(6 * SECOND_NANOS);
        };

        var outcome = terminate();

        assertFailsWith(outcome, FenceFailure.WitnessExpired.class);
        assertThat(terminates.get()).as("no provider call").isZero();
    }

    /// k35: the shorter factories take the engine's default apply timeout (30 s), not another value; the "default" behaviour test above
    /// passes it explicitly, so only this reads the factories' own default.
    @Test
    void theShorterFactories_defaultTheApplyTimeoutToTheEnginesDefault() {
        var sixArgument = CapacityControlledLifecycle.capacityControlledLifecycle(provider, CORE, store, this::apply, leading::get, () -> 5);
        var sevenArgument = CapacityControlledLifecycle.capacityControlledLifecycle(provider, CORE, store, this::apply, leading::get, () -> 5,
            SourceProfile.DEFAULT_REPLACEMENT_CEILING);
        var eightArgument = CapacityControlledLifecycle.capacityControlledLifecycle(provider, CORE, store, this::apply, leading::get, () -> 5,
            SourceProfile.DEFAULT_REPLACEMENT_CEILING, epoch::get);

        assertThat(sixArgument.applyTimeout()).isEqualTo(ProtocolConfig.DEFAULT_APPLY_TIMEOUT);
        assertThat(sevenArgument.applyTimeout()).isEqualTo(ProtocolConfig.DEFAULT_APPLY_TIMEOUT);
        assertThat(eightArgument.applyTimeout()).isEqualTo(ProtocolConfig.DEFAULT_APPLY_TIMEOUT);
    }

    /// k36: the default monotonic clock is `System.nanoTime`: a REAL delay over the apply timeout (20 ms timeout, 150 ms delay between
    /// submit and the continuation) is refused through the default factory. A default of epoch milliseconds would read the delay as 150
    /// "nanoseconds" and let it pass.
    @Test
    void terminate_throughTheDefaultFactory_refusesARealDelayOverTheApplyTimeout() {
        terminable();
        lifecycle = CapacityControlledLifecycle.capacityControlledLifecycle(provider, CORE, store, this::apply, leading::get, () -> 5,
            SourceProfile.DEFAULT_REPLACEMENT_CEILING, epoch::get).withApplyTimeout(TimeSpan.timeSpan(20).millis());
        afterWitness = () -> Pause.pause(Duration.ofMillis(150));

        var outcome = terminate();

        assertFailsWith(outcome, FenceFailure.WitnessExpired.class);
        assertThat(terminates.get()).as("no provider call").isZero();
    }

    /// k38: `withApplyTimeout` keeps the injected monotonic clock (the golden covers only the timeout): the copy refuses a 3 s elapsed
    /// on the injected clock under its own 2 s timeout, and accepts 1 s. A copy that took the epoch clock as its monotonic one would see no time pass.
    @Test
    void withApplyTimeout_keepsTheInjectedMonotonicClock() {
        terminableTwice();
        lifecycle = lifecycle.withApplyTimeout(TimeSpan.timeSpan(2).seconds());
        afterWitness = () -> nano.addAndGet(SECOND_NANOS);
        assertThat(terminate().isSuccess()).as("1 s of the copy's 2 s").isTrue();

        observeNode();
        afterWitness = () -> nano.addAndGet(3 * SECOND_NANOS);
        var late = terminate();

        assertFailsWith(late, FenceFailure.WitnessExpired.class);
        assertThat(terminates.get()).as("the late witness issued nothing").isEqualTo(1);
    }

    // ---- #4761: the drain gate ----

    /// Holds `NODE` while the flag stands; asked of another node it would answer false.
    private static ClusterTopologyManager.OrderedDrains holding(AtomicBoolean mayStillRun) {
        return new ClusterTopologyManager.OrderedDrains() {
            @Override public boolean mayStillRun(NodeId node) { return node.equals(NODE) && mayStillRun.get(); }
            @Override public void forget(NodeId node) {}

            @Override
            public void leftUnfinished(NodeId node) {}
        };
    }

    /// The gate is set on the lifecycle and must hold on the copy the node assembly makes with the engine's timeout.
    @Test
    void terminate_whileTheDrainMayStillRun_failsWithDrainMayStillRun_andTerminatesOnceItEnded() {
        var mayStillRun = new AtomicBoolean(true);

        terminableTwice();
        lifecycle.setOrderedDrains(holding(mayStillRun));
        lifecycle = lifecycle.withApplyTimeout(FIVE_SECONDS);
        assertFailsWith(terminate(), FenceFailure.DrainMayStillRun.class);
        assertThat(terminates.get()).as("no provider call").isZero();
        assertThat(reservation().isPresent()).as("the reservation is kept").isTrue();

        mayStillRun.set(false);
        assertThat(terminate().isSuccess()).isTrue();
        assertThat(terminates.get()).isEqualTo(1);
    }

    /// A hold does not spend the ticket: the same one is issued once the drain ended.
    @Test
    void ticketedTerminate_whileTheDrainMayStillRun_failsWithDrainMayStillRun_andTheTicketStaysGood() {
        var mayStillRun = new AtomicBoolean(true);
        var ticket = IncarnationGate.incarnationGate(nano::get, (_, _) -> {}, OperatorWarningSink::logOnly).decide(NODE, Option.none());

        terminableTwice();
        lifecycle.setOrderedDrains(holding(mayStillRun));
        assertFailsWith(lifecycle.terminateNode(ticket, EAST).await(), FenceFailure.DrainMayStillRun.class);
        assertThat(terminates.get()).as("no provider call").isZero();

        mayStillRun.set(false);
        assertThat(lifecycle.terminateNode(ticket, EAST).await().isSuccess()).isTrue();
        assertThat(terminates.get()).isEqualTo(1);
    }

    // ---- TA6, TA6c, TA7: the create's dispatch ----

    /// TA6: leadership lost and regained (both observed) between the reservation commit and the dispatch: the provider is never asked, and
    /// the reservation, which is committed, is released through the refusal path once reconciled.
    @Test
    void create_whenLeadershipIsRegainedBetweenReserveAndDispatch_abandonsTheDispatch_andReleasesTheReservation() {
        initialize(0);
        afterReserve = this::observedLossAndRegain;
        var key = new AetherKey.CapacityReservationKey(NODE);

        var outcome = lifecycle.provisionNode(spec("first")).await();

        assertThat(outcome.isFailure()).isTrue();
        assertThat(creates.get()).as("no provider create").isZero();
        lifecycle.reconcileInventory().await().unwrap();
        lifecycle.reconcileRefusals().await().unwrap();
        assertThat(store.get(key).isEmpty()).as("the reservation is released by the refusal path").isTrue();
        assertThat(ledger().allocated()).isZero();
        assertThat(lifecycle.allocatedNodes("worker")).isEmpty();
    }

    /// TA6c: the first create after a regain, with the inventory cached and no earlier read of the accessor since the regain: the
    /// reservation commit's own read observes the regain, so the generation it carries is the new one and the create PROCEEDS.
    @Test
    void create_firstAfterARegain_withTheInventoryCached_proceedsWithOneProviderCreate() {
        initialize(0);
        lifecycle.provisionNode(spec("warm")).await();
        var listed = listings.get();
        assertThat(creates.get()).as("the warm-up create").isEqualTo(1);
        leading.set(false);
        lifecycle.activation();
        leading.set(true);

        lifecycle.provisionNode(spec("first")).await();

        assertThat(listings.get()).as("control: the inventory was cached, no listing was taken").isEqualTo(listed);
        assertThat(creates.get()).as("one more provider create").isEqualTo(2);
    }

    /// TA7: a same-leader re-commit (a new view sequence, no lost leadership) between the reservation and the dispatch is not a change of
    /// activation: the create proceeds.
    @Test
    void create_whenTheSameLeaderIsRecommittedBetweenReserveAndDispatch_proceeds() {
        initialize(0);
        afterReserve = () -> replaceLeader(new LeaderValue(CORE, 2));

        lifecycle.provisionNode(spec("first")).await();

        assertThat(creates.get()).as("one provider create").isEqualTo(1);
    }

    // ---- TA9: the accessor is one monitor step ----

    /// The absence counts the gain starts afresh: the first `clear()` (the last effect of the gain edge, inside the accessor) parks the
    /// observing thread, so a second reader meets the accessor with the gain half done.
    private static final class ParkingMisses extends ConcurrentHashMap<NodeId, AtomicInteger> {
        final CountDownLatch parked = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicBoolean parkOnce = new AtomicBoolean();

        @Override
        public void clear() {
            super.clear();

            if (parkOnce.compareAndSet(false, true)) {
                parked.countDown();
                awaitQuietly(release);
            }
        }

        /// An upper bound far above the test's own wait: the test always releases, so the park never ends by itself first.
        private static void awaitQuietly(CountDownLatch latch) {
            try {
                latch.await(15, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private CapacityControlledLifecycle withMisses(CapacityControlledLifecycle base, ConcurrentHashMap<NodeId, AtomicInteger> misses) {
        return new CapacityControlledLifecycle(base.delegate(), base.self(), base.store(), base.apply(), base.activeLeader(), base.limit(),
            base.initializing(), base.inventoried(), base.inventoryReconciling(), base.activeSources(), base.inventoryCursors(),
            base.undispatched(), base.dispatchStamps(), misses, base.unmatchedSince(), base.leading(), base.leadershipGeneration(),
            base.monitor(), base.warningSink(), base.orderedDrains(), base.clock(), base.ceiling(), base.nanoClock(), base.applyTimeout());
    }

    /// Waits for the EVENT that decides the interleaving: `thread` is blocked (on a monitor) or has finished. A bounded poll of the
    /// thread's own state, so no assertion rests on a sleep.
    private static void awaitBlockedOrDone(Thread thread, CountDownLatch done) {
        pollUntil(thread::getState, state -> state == Thread.State.BLOCKED || done.getCount() == 0, Duration.ofSeconds(5));
    }

    /// TA9, deterministic interleaving: thread A takes the lose-to-gain edge and is parked inside the accessor, after the gain is counted
    /// and before the absence counts are cleared. Thread B then reads the accessor. `activation()` is ONE monitor step, so B cannot finish
    /// while A is parked inside it; B's answer, when it arrives, pairs "present" with a generation that includes A's gain. Without the
    /// monitor B finishes while A is parked, with the gain half done. B's "has not finished" is asserted only once B is BLOCKED on the
    /// monitor (the event), and A's park ends only when the test releases it, so no timer races the assertion.
    @Test
    void activation_isOneMonitorStep_aReaderNeverPairsPresentWithAGenerationOlderThanTheGainItFollows() throws Exception {
        initialize(0);
        var misses = new ParkingMisses();
        var parking = withMisses(lifecycle, misses);
        var second = new AtomicReference<Option<Activation>>(Option.none());
        var secondDone = new CountDownLatch(1);
        var first = Thread.ofPlatform().start(parking::activation);

        assertThat(misses.parked.await(5, TimeUnit.SECONDS)).as("thread A is parked on the gain edge").isTrue();
        var reader = Thread.ofPlatform().start(() -> {
            second.set(parking.activation());
            secondDone.countDown();
        });

        awaitBlockedOrDone(reader, secondDone);
        var stateWhileParked = reader.getState();
        var finishedWhileParked = secondDone.getCount() == 0;
        misses.release.countDown();
        first.join(5_000);
        reader.join(5_000);

        assertThat(stateWhileParked).as("B is blocked on the monitor while A is parked inside the step").isEqualTo(Thread.State.BLOCKED);
        assertThat(finishedWhileParked).as("B must wait for A's whole step").isFalse();
        assertThat(second.get().isPresent()).isTrue();
        assertThat(second.get().map(Activation::generation).or(-1L)).as("present is never paired with a generation older than the gain").isGreaterThanOrEqualTo(1L);
    }

    /// F3: the copy `withApplyTimeout` returns shares the original's monitor, so an original and its copy over one store cannot both be
    /// inside the accessor. `activeLeader` runs inside the accessor under the monitor: it counts the callers inside and parks the first.
    @Test
    void anOriginalAndItsApplyTimeoutCopy_serialiseOnOneMonitor() throws Exception {
        initialize(0);
        var inside = new AtomicInteger();
        var mostInside = new AtomicInteger();
        var parked = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var firstCall = new AtomicBoolean();
        var original = CapacityControlledLifecycle.capacityControlledLifecycle(provider, CORE, store, this::apply, () -> {
            mostInside.accumulateAndGet(inside.incrementAndGet(), Math::max);

            if (firstCall.compareAndSet(false, true)) {
                parked.countDown();
                ParkingMisses.awaitQuietly(release);
            }
            inside.decrementAndGet();
            return true;
        }, () -> 5, SourceProfile.DEFAULT_REPLACEMENT_CEILING, epoch::get, nano::get, FIVE_SECONDS);
        var copy = original.withApplyTimeout(TimeSpan.timeSpan(7).seconds());
        var copyDone = new CountDownLatch(1);
        var first = Thread.ofPlatform().start(original::activation);

        assertThat(parked.await(5, TimeUnit.SECONDS)).as("the original is parked inside the accessor").isTrue();
        var second = Thread.ofPlatform().start(() -> {
            copy.activation();
            copyDone.countDown();
        });

        awaitBlockedOrDone(second, copyDone);
        var stateWhileParked = second.getState();
        var mostWhileParked = mostInside.get();
        release.countDown();
        first.join(5_000);
        second.join(5_000);

        assertThat(stateWhileParked).as("the copy is blocked on the shared monitor").isEqualTo(Thread.State.BLOCKED);
        assertThat(mostWhileParked).as("one caller inside the accessor at a time, across the original and its copy").isEqualTo(1);
    }

    /// TA9, smoke: a bounded randomized run (not the evidence; the deterministic test above is). One thread flips the leadership flag, the
    /// other reads the accessor: a present answer always carries a generation of at least 1, because every present follows a gain edge.
    @Test
    void activation_underConcurrentFlipping_neverAnswersPresentWithGenerationZero() throws Exception {
        initialize(0);
        var bad = new AtomicInteger();
        var flipper = Thread.ofPlatform().start(() -> {
            for (var round = 0; round < 20_000; round++) {
                leading.set(round % 2 == 0);
            }
        });
        var reader = Thread.ofPlatform().start(() -> {
            for (var round = 0; round < 20_000; round++) {
                lifecycle.activation().onPresent(activation -> {
                    if (activation.generation() < 1) {
                        bad.incrementAndGet();
                    }
                });
            }
        });

        flipper.join(15_000);
        reader.join(15_000);

        assertThat(bad.get()).as("present answers carrying a generation older than the gain").isZero();
    }
}
