// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster.fsm2;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.pragmatica.aether.api.ClusterEvent;
import org.pragmatica.aether.api.ClusterEventAggregator;
import org.pragmatica.aether.artifact.ArtifactBase;
import org.pragmatica.aether.deployment.cluster.DeploymentAtomicity;
import org.pragmatica.aether.deployment.cluster.fsm2.ClusterInput.Settlement;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceTargetKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.AppBlueprintValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceTargetValue;
import org.pragmatica.aether.slice.stream.FrameworkStreamPublishers;
import org.pragmatica.aether.slice.stream.SystemStreams;
import org.pragmatica.cluster.state.kvstore.IncarnationTag;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification;
import org.pragmatica.cluster.state.kvstore.LeaderAuthorized;
import org.pragmatica.cluster.state.kvstore.LeaderKey;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.cluster.state.kvstore.ReplicaEntry;
import org.pragmatica.cluster.state.kvstore.StructuredKey;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.hlc.HlcClock;
import org.pragmatica.lang.Option;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.serialization.Deserializer;
import org.pragmatica.serialization.Serializer;

import io.netty.buffer.ByteBuf;

import static org.assertj.core.api.Assertions.assertThat;


/// The interpreter of the cluster FSM for tests: an injected wall and monotonic clock, an injected scheduler (a due-time
/// queue), a mailbox, and the **real `KVStore` applier** that receives every `Submit` and notifies the FSM back.
///
/// Nothing here is a model of the applier: transactions are applied by `KVStore.process`, and the FSM sees only what the
/// applier notifies. A `SettlePolicy` decides what happens to a submission, so lost, late, refused and failed writes can be
/// driven (#2143).
final class FsmHarness {
    static final NodeId SELF = NodeId.nodeId("leader-1").unwrap();
    static final long START_WALL = 1_760_000_000_000L;
    static final long START_MONO = 5_000_000_000L;

    enum SettlePolicy {
        /// Apply the transaction and report the applier's verdict.
        APPLY,
        /// The submission is lost: no application, no settlement.
        LOSE,
        /// The submission is held: no application and no settlement, until `applyHeld` / `settleHeld`.
        HOLD,
        /// The settlement is a failure; the transaction is held and may commit later (`applyHeld`).
        FAIL_AND_HOLD
    }

    record Due(long atNs, long order, TimerId timer, long incarnation) {}

    final ClusterFsm fsm;
    final Settings settings;
    final KVStore<AetherKey, AetherValue> store;
    final MessageRouter.MutableRouter router = MessageRouter.mutable();
    final ArrayDeque<ClusterInput> mailbox = new ArrayDeque<>();

    final PriorityQueue<Due> timers = new PriorityQueue<>(Comparator.comparingLong(Due::atNs).thenComparingLong(Due::order));

    final List<ClusterEffect> log = new ArrayList<>();
    final List<List<ClusterEffect>> steps = new ArrayList<>();
    final Map<String, ClusterEffect.Submit> held = new LinkedHashMap<>();
    final Map<NodeId, Admission> admissions = new HashMap<>();
    long wallMs = START_WALL;
    long monoNs = START_MONO;
    long order;
    int inputs;
    Seams seams = Seams.UNWIRED;
    /// Submission kinds lost whatever the policy (a write that never reaches the applier).
    java.util.Set<ClusterModel.SubmitKind> loseKinds = java.util.Set.of();
    /// Submission kinds held whatever the policy (a write in flight that commits late, via `applyHeld`).
    java.util.Set<ClusterModel.SubmitKind> holdKinds = java.util.Set.of();
    /// Local membership's DEAD set as the next `Rebuild` reads it (C17r).
    ClusterInput.DeadSet dead = ClusterInput.DeadSet.NONE;
    SettlePolicy policy = SettlePolicy.APPLY;
    /// #3085: a family warning is published only once its WARNINGS write commits. Set, the WARNINGS transactions are applied whatever `policy`
    /// does to the other submissions, so a test that holds, loses or fails the decision writes still sees the warnings it asserts.
    boolean warningsCommit;
    ClusterState state = ClusterState.initial();
    boolean notifying = true;
    private boolean planting;
    private final Set<String> onlyRegisteredOwners = new LinkedHashSet<>();
    /// #3203 (CTO ruling 2026-11-20: rule E is a live-apply rule): this node has passed its adoption point, its first `Rebuild`. The store
    /// as seeded before it is the state the node installed or replays (KVStore.restoreSnapshot is silent, and a replayed put reaches the
    /// aggregator while `KVStore::isReplaying` reads true), so the harness reports `!live` as the aggregator's replay bit, the one input of
    /// the real gate it supplies.
    boolean live;
    /// The node's real aggregator, wired as ClusterEventsAssembly wires it: the replay bit, the committed leader read from the store, no
    /// ownership record, and the node-local owner check true (one node; no committed record means this node publishes).
    final ClusterEventAggregator aggregator;

    FsmHarness(Settings settings) {
        this.settings = settings;
        this.fsm = ClusterFsm.clusterFsm(settings, () -> wallMs, () -> monoNs);
        this.store = new KVStore<>(router,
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
        this.aggregator = ClusterEventAggregator.clusterEventAggregator(() -> FrameworkStreamPublishers.<ClusterEvent>testPublisher(SystemStreams.CLUSTER_EVENTS,
                                                                                                                                   this::onPublished)
                                                                                                         .unwrap(),
                                                                        () -> null,
                                                                        () -> true,
                                                                        SELF,
                                                                        HlcClock.hlcClock(SELF),
                                                                        () -> 1,
                                                                        () -> !live,
                                                                        () -> true,
                                                                        () -> true);
        aggregator.bindCommittedOwnerSources(Option::none, () -> committedLeader().map(LeaderValue::leader));
        router.addRoute(KVStoreNotification.ValuePut.class, this::onPut);
        router.addRoute(KVStoreNotification.ValueRemove.class, this::onRemove);
    }

    static FsmHarness harness() {
        return new FsmHarness(Settings.settings(SELF, DeploymentAtomicity.ALL_OR_NOTHING, Set.of(), Fixtures.bounds()));
    }

    // -- the applier ---------------------------------------------------------------------------------------------
    @SuppressWarnings({"unchecked", "rawtypes"})
    private void onPut(KVStoreNotification.ValuePut put) {
        recordOnlyRegisteredOwners(put.cause().key());
        published(put);
        if (!notifying) {
            return;
        }

        var key = put.cause().key();
        var value = put.cause().value();

        if (key instanceof AetherKey aetherKey && value instanceof AetherValue aetherValue) {
            mailbox.addLast(new ClusterInput.KvPut(aetherKey, aetherValue));
        } else if (key instanceof LeaderKey && value instanceof LeaderValue leader) {
            mailbox.addLast(new ClusterInput.LeaderObserved(leader));
        }
    }

    /// #3203 (ruling B, refined 2026-11-20): the node publishes a family warning from the committed put through production's own path,
    /// [ClusterEventAggregator#onFsmWarningPut] and its committed gate (emitCommitted: dropped while the store replays; with no ownership
    /// record, the committed leader names the one publisher of an index). The harness re-implements neither: it hands the aggregator every
    /// committed put, as AetherNode routes it, and logs each event the aggregator publishes as the `Warn` this node sends the operator, so
    /// `warns` reads this node's published stream.
    @SuppressWarnings({"unchecked", "rawtypes"})
    private void published(KVStoreNotification.ValuePut put) {
        aggregator.onLeaderCommitted(put);
        if (put.cause().key() instanceof AetherKey.FsmWarningKey && put.cause().value() instanceof AetherValue.FsmWarningValue) {
            aggregator.onFsmWarningPut(put);
        }
    }

    /// A published operator-warning event, as the `Warn` it carries: the code and subject from its details, the message as its summary.
    private void onPublished(ClusterEvent event) {
        if (event instanceof ClusterEvent.OperatorWarning warning) {
            log.add(new ClusterEffect.Warn(warning.details().get("code"), warning.details().get("subject"), warning.summary()));
        }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private void onRemove(KVStoreNotification.ValueRemove remove) {
        if (notifying && remove.cause().key() instanceof AetherKey key) {
            mailbox.addLast(new ClusterInput.KvRemove(key));
        }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    Object applyCommand(KVCommand command) {
        return ((KVStore) store).process(((KVStore) store).createBatch(List.of(command)))
                                .getFirst();
    }

    /// Commit the leader value (the applier fences a `LeaderKey` write by `viewSequence`).
    void commitLeader(NodeId leader, long viewSequence) {
        applyCommand(new KVCommand.Put<StructuredKey, Object>(LeaderKey.INSTANCE, new LeaderValue(leader, viewSequence)));
    }

    /// Takes the committed leader away, as during an election; answers the leader committed after that. The applier admits the removal only with
    /// a witness of a newer view.
    Option<LeaderValue> removeLeader() {
        applyCommand(new KVCommand.Remove<StructuredKey>(LeaderKey.INSTANCE,
                                                         committedLeader().map(leader -> (Object) newerView(leader))));

        return committedLeader();
    }

    private static LeaderValue newerView(LeaderValue committed) {
        return new LeaderValue(committed.leader(), committed.viewSequence() + 1);
    }

    Option<LeaderValue> committedLeader() {
        return ((KVStore<StructuredKey, Object>)(KVStore) store).get(LeaderKey.INSTANCE)
                                                                .filter(LeaderValue.class::isInstance)
                                                                .map(LeaderValue.class::cast);
    }

    /// What `BlueprintService` records in the apply record: the stored target of every slice that `value` or `previous` declares, `none` where
    /// there is no target.
    Map<ArtifactBase, Option<SliceTargetValue>> targetsBefore(AppBlueprintValue value, Option<AppBlueprintValue> previous) {
        return Stream.concat(Stream.of(value), previous.stream())
                     .flatMap(row -> row.blueprint().loadOrder().stream())
                     .map(slice -> slice.artifact().base())
                     .distinct()
                     .collect(Collectors.toMap(base -> base, this::storedTarget));
    }

    private Option<SliceTargetValue> storedTarget(ArtifactBase base) {
        return store.get(new SliceTargetKey(base))
                    .filter(SliceTargetValue.class::isInstance)
                    .map(SliceTargetValue.class::cast);
    }

    /// Write a value as a test fixture, as the right writer would: a bare Put for an unmarked value, a one-mutation
    /// `LeaderTransaction` for a `LeaderAuthorized` one. Notifications are delivered to the FSM like any other.
    void seed(AetherKey key, AetherValue value) {
        planting = true;
        plant(key, value);
        planting = false;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private void plant(AetherKey key, AetherValue value) {
        if (value instanceof AetherValue.SliceTargetValue target && target.owningBlueprint().equals(Fixtures.TARGET_OWNER)) {
            registerTargetOwner();
        }

        if (key instanceof AetherKey.DirectiveReceiptKey) {
            plantEffect(new KVCommand.Put<AetherKey, AetherValue>(key, value));
        } else if (value instanceof LeaderAuthorized) {
            var leader = committedLeader().or(new LeaderValue(SELF, 1L));
            var expected = store.get(key);
            var mutation = new KVCommand.Mutation<AetherKey, AetherValue>(key, expected, Option.some(value));

            applyCommand(new KVCommand.LeaderTransaction<AetherKey, AetherValue>(key,
                                                                                 "seed",
                                                                                 leader,
                                                                                 List.of(),
                                                                                 List.of(mutation)));
        } else {
            applyCommand(new KVCommand.Put<AetherKey, AetherValue>(key, value));
        }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    void seedRemove(AetherKey key) {
        var current = store.get(key);

        if (key instanceof AetherKey.DirectiveReceiptKey) {
            plantEffect(new KVCommand.Remove<AetherKey>(key, current.map(v -> (Object) v)));
        } else if (current.isPresent() && current.or((AetherValue) null) instanceof LeaderAuthorized) {
            var leader = committedLeader().or(new LeaderValue(SELF, 1L));
            var mutation = new KVCommand.Mutation<AetherKey, AetherValue>(key, current, Option.none());

            applyCommand(new KVCommand.LeaderTransaction<AetherKey, AetherValue>(key,
                                                                                 "seed-remove",
                                                                                 leader,
                                                                                 List.of(),
                                                                                 List.of(mutation)));
        } else {
            applyCommand(new KVCommand.Remove<AetherKey>(key, current.map(v -> (Object) v)));
        }
    }

    /// Planted through applyEffects (the replica's plain-effect writer, which notifies like a commit): the applier admits a receipt put only paired with
    /// its directive's issue, and refuses a lone receipt removal by design (#3860), so a fixture that stands a receipt without the join that
    /// issued it cannot reach the state any other way.
    @SuppressWarnings({"unchecked", "rawtypes"})
    private void plantEffect(KVCommand effect) {
        var raw = (KVStore) store;
        var revision = raw.committedRevision();

        raw.applyEffects(new ReplicaEntry(IncarnationTag.NONE, revision, revision, "plant", List.of(effect)));
    }

    /// The target of an owner that is not published is removed as an orphan.
    void registerTargetOwner() {
        var key = new AetherKey.AppBlueprintKey(Fixtures.TARGET_OWNER);

        if (store.get(key).isEmpty()) {
            applyCommand(new KVCommand.Put<AetherKey, AetherValue>(key,
                                                                   Fixtures.blueprint(Fixtures.TARGET_OWNER.asString(), true, "owner")));
        }
    }

    /// Seed without telling the FSM (state that already existed before it was activated).
    void seedQuietly(AetherKey key, AetherValue value) {
        notifying = false;
        seed(key, value);
        notifying = true;
    }

    // -- the mailbox ---------------------------------------------------------------------------------------------
    ClusterInput.Snapshot snapshot() {
        var entries = new ArrayList<ClusterInput.KvPut>();

        ((KVStore<StructuredKey, Object>)(KVStore) store).snapshot()
                                                         .forEach((key, value) -> {
                                                                      if (key instanceof AetherKey aetherKey && value instanceof AetherValue aetherValue) {
                                                                      entries.add(new ClusterInput.KvPut(aetherKey,
                                                                                                         aetherValue));
                                                                  }
                                                                  });
        entries.sort(Comparator.comparing(entry -> entry.key()
                                                        .toString()));

        return ClusterInput.Snapshot.snapshot(entries, seams, admissions, committedLeader(), dead);
    }

    /// Deliver one input and run the mailbox until it is empty.
    FsmHarness deliver(ClusterInput input) {
        mailbox.addLast(input);

        return drain();
    }

    FsmHarness drain() {
        var guard = 0;

        while (!mailbox.isEmpty()) {
            if (++guard > 20_000) {
                throw new AssertionError("the mailbox did not drain: the FSM keeps queueing work for itself");
            }

            step(mailbox.pollFirst());
        }

        return this;
    }

    /// Deliver `inputs` in one drain: they are all queued before any is handled, so the end-of-drain flush sees them all.
    FsmHarness deliverTogether(ClusterInput... inputs) {
        for (var input : inputs) {
            mailbox.addLast(input);
        }

        return drain();
    }

    void step(ClusterInput input) {
        inputs++;
        live = live || input instanceof ClusterInput.Rebuild;
        var result = fsm.step(state, input);

        state = result.state();
        steps.add(result.effects());
        result.effects().forEach(this::perform);
    }

    private void perform(ClusterEffect effect) {
        log.add(effect);
        switch (effect) {
            case ClusterEffect.Enqueue enqueue -> mailbox.addLast(enqueue.input());
            case ClusterEffect.RequestRebuild _ -> mailbox.addFirst(new ClusterInput.Rebuild(snapshot()));
            case ClusterEffect.Schedule schedule -> timers.add(new Due(monoNs + schedule.delayMs() * 1_000_000L,
                                                                       order++,
                                                                       schedule.timer(),
                                                                       schedule.incarnation()));
            case ClusterEffect.Cancel cancel -> timers.removeIf(due -> due.timer()
                                                                          .equals(cancel.timer()));
            case ClusterEffect.Submit submit -> submitted(submit);
            default -> {}
        }
    }

    /// Issue pairing (#3828, design 4.2): in every transaction the FSM builds, the node ids whose `ActivationDirectiveKey` is put are exactly the
    /// node ids whose `DirectiveReceiptKey` is put, and each receipt put expects the receipt absent. The ONE place every FSM test's transaction
    /// passes before it is applied or lost, so a directive put without its receipt (or a receipt put alone) fails here by name, whichever
    /// builder shape produced it. Receipt removals are not constrained here (the retirement unit's). Fixture receipts are written through
    /// `seed`, never through a `Submit`.
    private static void assertIssuePaired(ClusterEffect.Submit submit) {
        var mutations = submit.transaction().mutations();

        assertThat(putNodes(mutations, AetherKey.DirectiveReceiptKey.class)).as("issue pairing: a %s transaction puts receipts for exactly the nodes whose directive it puts",
                                                                                submit.kind())
                  .isEqualTo(putNodes(mutations, AetherKey.ActivationDirectiveKey.class));
        mutations.stream()
                 .filter(mutation -> mutation.key() instanceof AetherKey.DirectiveReceiptKey && mutation.replacement()
                                                                                                        .isPresent())
                 .forEach(mutation -> assertThat(mutation.expected().isEmpty()).as("issue pairing: the receipt put %s of a %s transaction expects the receipt absent",
                                                                                   mutation.key(),
                                                                                   submit.kind())
                                                .isTrue());
    }

    private static Set<NodeId> putNodes(List<KVCommand.Mutation<AetherKey, AetherValue>> mutations,
                                        Class<? extends AetherKey> keyType) {
        return mutations.stream()
                        .filter(mutation -> keyType.isInstance(mutation.key()) && mutation.replacement()
                                                                                          .isPresent())
                        .map(mutation -> nodeOf(mutation.key()))
                        .collect(Collectors.toSet());
    }

    private static NodeId nodeOf(AetherKey key) {
        return key instanceof AetherKey.ActivationDirectiveKey directive
               ? directive.nodeId()
               : ((AetherKey.DirectiveReceiptKey) key).nodeId();
    }

    private void submitted(ClusterEffect.Submit submit) {
        assertIssuePaired(submit);

        var effective = loseKinds.contains(submit.kind())
                        ? SettlePolicy.LOSE
                        : holdKinds.contains(submit.kind())
                          ? SettlePolicy.HOLD
                          : warningsCommit && submit.kind() == ClusterModel.SubmitKind.WARNINGS
                          ? SettlePolicy.APPLY
                          : policy;

        switch (effective) {
            case APPLY -> settle(submit, applyTransaction(submit));
            case LOSE -> {}
            case HOLD -> held.put(submit.correlationId(), submit);
            case FAIL_AND_HOLD -> {
                held.put(submit.correlationId(), submit);
                mailbox.addLast(new ClusterInput.WriteSettled(submit.correlationId(),
                                                              submit.incarnation(),
                                                              new Settlement.Failed("injected")));
            }
        }
    }

    /// Apply the transaction with the real applier; the verdict is the applier's.
    Settlement applyTransaction(ClusterEffect.Submit submit) {
        var result = (KVCommand.TransactionResult) applyCommand(submit.transaction());

        return result.accepted()
               ? new Settlement.Accepted()
               : refused(submit);
    }

    Settlement refused(ClusterEffect.Submit submit) {
        var values = new HashMap<AetherKey, Option<AetherValue>>();

        submit.transaction().mutations().forEach(mutation -> values.put(mutation.key(),
                                                                        store.get(mutation.key())));
        submit.transaction().guards().forEach(guard -> values.put(guard.key(),
                                                                  store.get(guard.key())));

        return new Settlement.Refused(committedLeader(), values);
    }

    void settle(ClusterEffect.Submit submit, Settlement settlement) {
        mailbox.addLast(new ClusterInput.WriteSettled(submit.correlationId(), submit.incarnation(), settlement));
    }

    /// A held transaction commits now (a late commit), without any settlement.
    Settlement applyHeld(String correlation) {
        var submit = held.remove(correlation);

        return applyTransaction(submit);
    }

    /// Report a held transaction as settled with `settlement`.
    FsmHarness settleHeld(ClusterEffect.Submit submit, Settlement settlement) {
        settle(submit, settlement);

        return drain();
    }

    // -- time ----------------------------------------------------------------------------------------------------
    /// Advance both clocks and fire the timers that fall due, in order, each followed by a full drain.
    FsmHarness advance(long ms) {
        var target = monoNs + ms * 1_000_000L;

        while (!timers.isEmpty() && timers.peek().atNs() <= target) {
            var due = timers.poll();

            wallMs += (due.atNs() - monoNs) / 1_000_000L;
            monoNs = due.atNs();
            deliver(new ClusterInput.Timer(due.timer(), due.incarnation()));
        }

        wallMs += (target - monoNs) / 1_000_000L;
        monoNs = target;

        return this;
    }

    /// Advance one second at a time (lets time-driven judgments see each boundary).
    FsmHarness advanceBySeconds(long seconds) {
        for (var i = 0L; i < seconds; i++) {
            advance(1_000L);
        }

        return this;
    }

    // -- lifecycle -----------------------------------------------------------------------------------------------
    FsmHarness activate() {
        return deliver(new ClusterInput.Activate());
    }

    ClusterModel model() {
        return ((ClusterState.Active) state).model();
    }

    boolean isActive() {
        return state instanceof ClusterState.Active;
    }

    /// A version that is only registered runs nothing, so after no commit a blueprint row that owns a slice target is `registerOnly`.
    void assertNoTargetOwnerIsOnlyRegistered() {
        assertThat(onlyRegisteredOwners).as("target owners that were only registered after a commit").isEmpty();
    }

    /// The store applies a whole transaction before it notifies, so this reads the rows as the commit left them.
    private void recordOnlyRegisteredOwners(Object written) {
        if (planting || !(written instanceof AetherKey.SliceTargetKey || written instanceof AetherKey.AppBlueprintKey)) {
            return;
        }

        store.forEach(AetherKey.SliceTargetKey.class,
                      AetherValue.SliceTargetValue.class,
                      (_, target) -> store.getTyped(new AetherKey.AppBlueprintKey(target.owningBlueprint()),
                                                    AetherValue.AppBlueprintValue.class)
                                          .filter(AetherValue.AppBlueprintValue::registerOnly)
                                          .onPresent(owner -> onlyRegisteredOwners.add(owner.blueprint().id().asString())));
    }

    // -- observation ---------------------------------------------------------------------------------------------
    <T extends ClusterEffect> List<T> effects(Class<T> type) {
        return log.stream()
                  .filter(type::isInstance)
                  .map(type::cast)
                  .toList();
    }

    List<ClusterEffect.Submit> submits() {
        return effects(ClusterEffect.Submit.class);
    }

    List<ClusterEffect.Submit> submits(ClusterModel.SubmitKind kind) {
        return submits().stream()
                      .filter(submit -> submit.kind() == kind)
                      .toList();
    }

    /// Every submission except those of one kind (the WARNINGS transaction rides beside the decision that raised the warning).
    List<ClusterEffect.Submit> submitsBesides(ClusterModel.SubmitKind kind) {
        return submits().stream()
                      .filter(submit -> submit.kind() != kind)
                      .toList();
    }

    /// The keys the WARNINGS transactions put (an opened warning), in submission order; removals are not listed.
    List<AetherKey> warningPuts() {
        return submits(ClusterModel.SubmitKind.WARNINGS).stream()
                      .flatMap(submit -> submit.transaction()
                                               .mutations()
                                               .stream())
                      .filter(mutation -> mutation.replacement()
                                                  .isPresent())
                      .map(mutation -> (AetherKey) mutation.key())
                      .toList();
    }

    List<ClusterEffect.Warn> warns(String code) {
        return effects(ClusterEffect.Warn.class).stream()
                      .filter(warn -> warn.code()
                                          .equals(code))
                      .toList();
    }

    long metricTotal(String name, Predicate<Map<String, String>> tags) {
        return effects(ClusterEffect.Metric.class).stream()
                      .filter(metric -> metric.name()
                                              .equals(name) && tags.test(metric.tags()))
                      .mapToLong(ClusterEffect.Metric::delta)
                      .sum();
    }

    List<KVCommand.Mutation<AetherKey, AetherValue>> mutations(Class<? extends AetherKey> keyType) {
        return submits().stream()
                      .flatMap(submit -> submit.transaction()
                                               .mutations()
                                               .stream())
                      .filter(mutation -> keyType.isInstance(mutation.key()))
                      .toList();
    }

    /// Forget everything logged so far (to assert on what happens next).
    FsmHarness clearLog() {
        log.clear();
        steps.clear();

        return this;
    }
}
