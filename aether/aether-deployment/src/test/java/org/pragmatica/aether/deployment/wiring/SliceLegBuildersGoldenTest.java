// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.wiring;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.artifact.Version;
import org.pragmatica.aether.deployment.node.fsm.NodeDeploymentContext;
import org.pragmatica.aether.deployment.node.fsm.NodeDeploymentState;
import org.pragmatica.aether.deployment.node.machine.LegCommand;
import org.pragmatica.aether.deployment.node.machine.LegCommand.LegKind;
import org.pragmatica.aether.deployment.wiring.RuntimeFixtures.FakeSliceStore;
import org.pragmatica.aether.slice.MethodName;
import org.pragmatica.aether.slice.Slice;
import org.pragmatica.aether.slice.SliceActionConfig;
import org.pragmatica.aether.slice.SliceMethod;
import org.pragmatica.aether.slice.blueprint.BlueprintId;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.BlueprintStreamBindingsKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceNodeKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceTargetKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.StreamRegistryHolderKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.StreamRegistryKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.TopicPublisherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.TopicSubscriptionKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.BlueprintStreamBindingsValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceTargetValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.TopicPublisherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.TopicSubscriptionValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.TopicTier;
import org.pragmatica.aether.slice.resource.ResourceAddress;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.config.ConfigService;
import org.pragmatica.config.ConfigurationProvider;
import org.pragmatica.config.ProviderBasedConfigService;
import org.pragmatica.config.source.TomlConfigSource;
import org.pragmatica.consensus.fsm.ClusterFsmEvent;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.fsm.ClusterFsmEvent.QuorumEstablished;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.net.tcp.NodeAddress;
import org.pragmatica.serialization.SliceCodec;
import org.pragmatica.statemachine.Fsm;
import org.pragmatica.statemachine.FsmTestHarness;
import org.pragmatica.utility.warning.OperatorWarning;
import org.pragmatica.utility.warning.OperatorWarningCode;
import org.pragmatica.utility.warning.OperatorWarningSink;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.deployment.wiring.WiringFixtures.*;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// W-30, the builder-drift golden (phase-3 design 4.3, L3): for the same slice, configuration and committed state, the commands the adapter's
/// builders produce equal the commands the LEGACY `NodeDeploymentState` builders submit. The legacy side is the real private builder methods of
/// `NodeDeploymentState.Active`, driven by reflection (the same bridge the sibling suites use), with a recording cluster that captures what the
/// legacy chain would have sent. The per-holder stream references (#1978, I-36) changed both builders together; a change to one side alone turns
/// this test red.
class SliceLegBuildersGoldenTest {
    private static final Artifact ARTIFACT = ORDERS;
    private static final Artifact BLUEPRINT = Artifact.artifact("org.example:orders-app:1.0.0").unwrap();
    private static final long CLOCK = 1_760_000_000_000L;

    private static final String TOML = """
        [topics.audit]
        topic_name = "audit-events"

        [streams.orders]
        partitions = 4

        [scheduling.sweep]
        interval = "60s"
        cron = ""
        execution_mode = "SINGLE"

        [scheduling.nightly]
        cron = "0 0 * * *"
        execution_mode = "single"

        [undeclared_tier]
        durability = "sometimes"
        """;

    private final KVStore<AetherKey, AetherValue> kv = WiringFixtures.store();
    private final FakeSliceStore sliceStore = new FakeSliceStore();
    private final StubCluster cluster = new StubCluster();
    private final List<OperatorWarning> legacyWarnings = new CopyOnWriteArrayList<>();
    private final List<OperatorWarning> adapterWarnings = new CopyOnWriteArrayList<>();
    private final CountDownLatch resolveReachedPublisher = new CountDownLatch(1);
    private FsmTestHarness<NodeDeploymentState, ClusterFsmEvent> harness;
    private SliceLegBuilders builders;

    @BeforeEach
    void setUp() {
        ConfigService.setInstance(realBinderOver(TOML));
        builders = newBuilders();
        var holder = new AtomicReference<NodeDeploymentContext>();
        Function<Fsm<NodeDeploymentState, ClusterFsmEvent>, NodeDeploymentState> factory = fsm -> context(fsm, holder);

        harness = FsmTestHarness.harness("golden-" + System.nanoTime(), factory);
        holder.get().setOperatorWarningSink(OperatorWarningSink.handingOffTo(legacyWarnings::add));
        harness.dispatch(new QuorumEstablished());
    }

    @AfterEach
    void tearDown() {
        ConfigService.clear();
    }

    /// One sink for the builders, as AetherNode wires one per node: its single FIFO drain is what keeps a pair in raise order.
    private SliceLegBuilders newBuilders() {
        var adapterSink = OperatorWarningSink.handingOffTo(this::publishHoldingTheRaiseUntilTheResolveArrives);

        return new SliceLegBuilders(new SliceLegBuilders.Sources(SELF, sliceStore, kv, () -> cluster, () -> CLOCK, () -> adapterSink));
    }

    /// Forces the hazard #4144 only hit by luck: the first raise of a pair is held until the resolve has reached the publisher (or the bound passes), so a
    /// harness whose sinks do not share one FIFO publishes the resolve first. With one sink the resolve queues behind the held raise and the bound passes.
    private void publishHoldingTheRaiseUntilTheResolveArrives(OperatorWarning warning) {
        if (warning.code() == OperatorWarningCode.STREAM_CONSUMER_REGISTERED_AGAIN) {
            resolveReachedPublisher.countDown();
        } else if (warning.code() == OperatorWarningCode.STREAM_CONSUMER_NOT_REGISTERED) {
            awaitResolveOrBound();
        }
        adapterWarnings.add(warning);
    }

    private void awaitResolveOrBound() {
        try {
            resolveReachedPublisher.await(300, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private NodeDeploymentState context(Fsm<NodeDeploymentState, ClusterFsmEvent> fsm, AtomicReference<NodeDeploymentContext> holder) {
        var context = new NodeDeploymentContext(fsm,
                                                SELF,
                                                new NodeAddress("localhost", 9000),
                                                sliceStore,
                                                SliceActionConfig.sliceActionConfig(),
                                                SliceCodec.sliceCodec(List.of()),
                                                cluster,
                                                kv,
                                                new RuntimeFixtures.RecordingInvocationHandler(),
                                                MessageRouter.mutable(),
                                                Option.none(),
                                                Option.none(),
                                                timeSpan(120_000).millis(),
                                                timeSpan(2_000).millis(),
                                                () -> CLOCK,
                                                Option::none);

        holder.set(context);

        return context.dormant();
    }

    private static ConfigService realBinderOver(String toml) {
        return ProviderBasedConfigService.providerBasedConfigService(ConfigurationProvider.builder().withSource(TomlConfigSource.tomlConfigSource(toml).unwrap()).build());
    }

    // -- the legacy side ---------------------------------------------------------------------------------------------------
    private NodeDeploymentState.Active legacyState() {
        return (NodeDeploymentState.Active) harness.state();
    }

    /// What the legacy builder `method` submits for `slice`: the commands of every `apply` it made, in order.
    private List<KVCommand<AetherKey>> legacyCommands(String method, Slice slice) throws Exception {
        cluster.applied.clear();
        Method builder = NodeDeploymentState.Active.class.getDeclaredMethod(method, Artifact.class, Slice.class);

        builder.setAccessible(true);
        ((Promise<?>) builder.invoke(legacyState(), ARTIFACT, slice)).await();

        return cluster.applied.stream().flatMap(List::stream).toList();
    }

    private Promise<?> legacyPublish(String method, Slice slice) throws Exception {
        Method builder = NodeDeploymentState.Active.class.getDeclaredMethod(method, Artifact.class, Slice.class);

        builder.setAccessible(true);
        cluster.applied.clear();

        return ((Promise<?>) builder.invoke(legacyState(), ARTIFACT, slice));
    }

    private List<KVCommand<AetherKey>> legacyStreamRefs(Slice slice) throws Exception {
        return legacyStreamRefs(slice, "ACQUIRE");
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private List<KVCommand<AetherKey>> legacyStreamRefs(Slice slice, String actionName) throws Exception {
        sliceStore.withLoaded(ARTIFACT, slice);
        var action = Class.forName(NodeDeploymentState.Active.class.getName() + "$RefcountAction");
        Method builder = NodeDeploymentState.Active.class.getDeclaredMethod("buildStreamRefCommands", SliceNodeKey.class, action);

        builder.setAccessible(true);

        return (List<KVCommand<AetherKey>>) builder.invoke(legacyState(), new SliceNodeKey(ARTIFACT, SELF), Enum.valueOf((Class<Enum>) action, actionName));
    }

    // -- the adapter side --------------------------------------------------------------------------------------------------
    private List<KVCommand<AetherKey>> legs(Slice slice, LegKind kind) {
        return builders.legs(ARTIFACT, slice).unwrap().stream().filter(leg -> leg.kind() == kind).map(LegCommand::command).toList();
    }

    /// The operator-warning sink hands warnings to a drain thread, so they arrive after the call that raised them.
    private void awaitWarnings(int count) {
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(5)).until(() -> adapterWarnings.size() >= count && legacyWarnings.size() >= count);
    }

    private static List<String> warningLines(List<OperatorWarning> warnings) {
        return warnings.stream().map(w -> w.code() + "|" + w.subject() + "|" + w.message()).toList();
    }

    private void owned(BlueprintId blueprint) {
        kv.process(kv.createBatch(List.of(new KVCommand.Put<>(SliceTargetKey.sliceTargetKey(ARTIFACT.base()),
                                                              SliceTargetValue.sliceTargetValue(ARTIFACT.version(), 1, Option.some(blueprint))))));
    }

    // -- the golden comparisons ---------------------------------------------------------------------------------------------
    @Test
    void topicSubscriptions_equalTheLegacyBuilders_underTheOwningBlueprintsNamespace() throws Exception {
        owned(BlueprintId.blueprintId(BLUEPRINT));
        var slice = new RuntimeFixtures.TopicSlice();

        var legacy = legacyCommands("doPublishTopicSubscriptions", slice);
        var adapter = legs(slice, LegKind.TOPIC_SUBSCRIPTION);

        assertThat(legacy).as("the legacy builders resolved both subscriptions, so the comparison is not vacuous").hasSize(2);
        assertThat(adapter).isEqualTo(legacy);
        assertThat(((AetherKey.TopicSubscriptionKey) ((KVCommand.Put<?, ?>) adapter.getFirst()).key()).nodeId()).as("#1448: scoped to this node").isEqualTo(SELF);
    }

    @Test
    void streamRegistrations_equalTheLegacyBuilders_andRaiseTheSameWarnings() throws Exception {
        var slice = new RuntimeFixtures.StreamSlice();

        var legacy = legacyCommands("doPublishStreamSubscriptions", slice);
        var adapter = legs(slice, LegKind.STREAM_REGISTRATION);

        assertThat(legacy).as("the declared consumer registered, the ghost one did not").hasSize(1);
        assertThat(adapter).isEqualTo(legacy);
        awaitWarnings(1);
        assertThat(warningLines(adapterWarnings)).isNotEmpty().isEqualTo(warningLines(legacyWarnings));
        assertThat(adapterWarnings.getFirst().message()).contains("could NOT be registered").contains("streams.ghost");
    }

    @Test
    void aStreamConsumerThatRegistersAfterBeingRaised_raisesTheResolvedWarning_likeLegacy() throws Exception {
        var slice = new RuntimeFixtures.StreamSlice();

        legacyCommands("doPublishStreamSubscriptions", slice);
        legs(slice, LegKind.STREAM_REGISTRATION);
        ConfigService.setInstance(realBinderOver(TOML + "\n[streams.ghost]\npartitions = 2\n"));
        legacyCommands("doPublishStreamSubscriptions", slice);
        legs(slice, LegKind.STREAM_REGISTRATION);

        awaitWarnings(2);
        assertThat(warningLines(adapterWarnings)).hasSize(2).isEqualTo(warningLines(legacyWarnings));
    }

    @Test
    void scheduledTasks_equalTheLegacyBuilders() throws Exception {
        var slice = new RuntimeFixtures.ScheduledSlice();

        var legacy = legacyCommands("doPublishScheduledTasks", slice);
        var adapter = legs(slice, LegKind.SCHEDULED_TASK);

        assertThat(legacy).hasSize(2);
        assertThat(adapter).isEqualTo(legacy);
    }

    @Test
    void anInvalidSchedule_failsWithTheLegacyMessage() throws Exception {
        ConfigService.setInstance(realBinderOver("""
                                                 [scheduling.sweep]
                                                 interval = "every now and then"
                                                 [scheduling.nightly]
                                                 cron = "nonsense"
                                                 """));
        var slice = new RuntimeFixtures.ScheduledSlice();

        var legacy = legacyPublish("doPublishScheduledTasks", slice);
        var legacyFailure = legacy.await().fold(cause -> cause.message(), _ -> "no failure");
        var adapterFailure = builders.legs(ARTIFACT, slice).fold(cause -> cause.message(), _ -> "no failure");

        assertThat(legacyFailure).contains("every now and then").contains("nonsense");
        assertThat(adapterFailure).isEqualTo(legacyFailure);
    }

    /// The legs ride in one ACTIVE batch; their order is the legacy chain's (topics, then streams, then scheduled tasks), not the manifest's.
    @Test
    void theLegsOfAMixedSlice_areInTheLegacyChainsOrder() throws Exception {
        var slice = new RuntimeFixtures.MixedSlice();
        var expected = new ArrayList<KVCommand<AetherKey>>();

        expected.addAll(legacyCommands("doPublishTopicSubscriptions", slice));
        expected.addAll(legacyCommands("doPublishStreamSubscriptions", slice));
        expected.addAll(legacyCommands("doPublishScheduledTasks", slice));

        var adapter = builders.legs(ARTIFACT, slice).unwrap().stream().map(LegCommand::command).toList();

        assertThat(expected).hasSize(3);
        assertThat(adapter).isEqualTo(expected);
        assertThat(builders.legs(ARTIFACT, slice).unwrap()).extracting(LegCommand::kind)
                                                          .containsExactly(LegKind.TOPIC_SUBSCRIPTION, LegKind.STREAM_REGISTRATION, LegKind.SCHEDULED_TASK);
    }

    @Test
    void streamReferences_equalTheLegacyAcquireCommands() throws Exception {
        var blueprint = BlueprintId.blueprintId(BLUEPRINT);
        var events = ResourceAddress.resourceAddress("ticketing", "events", "1.0.0").unwrap();
        var audit = ResourceAddress.resourceAddress("ticketing", "audit", "1.0.0").unwrap();

        owned(blueprint);
        kv.process(kv.createBatch(List.of(new KVCommand.Put<>(BlueprintStreamBindingsKey.blueprintStreamBindingsKey(blueprint),
                                                              BlueprintStreamBindingsValue.blueprintStreamBindingsValue(List.of(BlueprintStreamBindingsValue.NamedAddress.namedAddress("events", events),
                                                                                                                                BlueprintStreamBindingsValue.NamedAddress.namedAddress("audit", audit)))))));
        var slice = new RuntimeFixtures.StreamRoleSlice();

        var legacy = legacyStreamRefs(slice);
        var adapter = builders.streamReferences(ARTIFACT, slice);

        assertThat(legacy).as("two declared roles, each the entry's template record and the holder's own key").hasSize(4);
        assertThat(adapter).extracting(LegCommand::kind).containsOnly(LegKind.STREAM_REF);
        assertThat(adapter.stream().map(LegCommand::command).toList()).isEqualTo(legacy);
    }

    /// #1978 (I-36): a reference is this node's own holder key `(stream, SELF, artifact, attempt 0)`, never a count read from the committed
    /// entry. Two builds before a commit agree; a build after the commit puts the SAME key again (no template record, the entry exists), so a
    /// rebuilt activation cannot add a second reference. Red when the adapter names another node, artifact or attempt, or still writes a count.
    @Test
    void streamReferences_areThisNodesHolderKey_andARebuildAfterTheCommitPutsTheSameKey() {
        var blueprint = BlueprintId.blueprintId(BLUEPRINT);
        var events = ResourceAddress.resourceAddress("ticketing", "events", "1.0.0").unwrap();
        var holder = StreamRegistryHolderKey.streamRegistryHolderKey(events, SELF, ARTIFACT, 0L);

        owned(blueprint);
        kv.process(kv.createBatch(List.of(new KVCommand.Put<>(BlueprintStreamBindingsKey.blueprintStreamBindingsKey(blueprint),
                                                              BlueprintStreamBindingsValue.blueprintStreamBindingsValue(List.of(BlueprintStreamBindingsValue.NamedAddress.namedAddress("events", events)))))));
        var slice = new RuntimeFixtures.StreamRoleSlice();

        var first = commandsOf(builders.streamReferences(ARTIFACT, slice));

        assertThat(first).as("two builds before either commits agree").isEqualTo(commandsOf(builders.streamReferences(ARTIFACT, slice)));
        assertThat(first).extracting(KVCommand::key).containsExactly(StreamRegistryKey.streamRegistryKey(events), holder);

        kv.process(kv.createBatch(first));

        assertThat(commandsOf(builders.streamReferences(ARTIFACT, slice))).as("a build after the commit puts the same holder key, nothing else")
                                                                         .extracting(KVCommand::key)
                                                                         .containsExactly(holder);
    }

    private static List<KVCommand<AetherKey>> commandsOf(List<LegCommand> legs) {
        return legs.stream().map(LegCommand::command).toList();
    }

    @Test
    void streamReferences_areEmpty_whenTheSliceHasNoOwningBlueprint_likeLegacy() throws Exception {
        var slice = new RuntimeFixtures.StreamRoleSlice();

        assertThat(legacyStreamRefs(slice)).isEmpty();
        assertThat(builders.streamReferences(ARTIFACT, slice)).isEmpty();
    }

    @Test
    void aSliceWithoutManifests_hasNoLegs_andNoReferences() throws Exception {
        var slice = new RuntimeFixtures.BareSlice();

        assertThat(builders.legs(ARTIFACT, slice).unwrap()).isEmpty();
        assertThat(builders.streamReferences(ARTIFACT, slice)).isEmpty();
        assertThat(legacyCommands("doPublishTopicSubscriptions", slice)).isEmpty();
    }

    // -- teardown (PREPARE_TEARDOWN, phase-3 design 4.3 step map; N13, N16) ----------------------------------------------------------
    private List<KVCommand<AetherKey>> teardown(Slice slice, LegKind kind) {
        return builders.teardown(ARTIFACT, slice).stream().filter(leg -> leg.kind() == kind).map(LegCommand::command).toList();
    }

    @Test
    void topicRemovals_equalTheLegacyBuilders_scopedToThisNode() throws Exception {
        owned(BlueprintId.blueprintId(BLUEPRINT));
        var slice = new RuntimeFixtures.TopicSlice();

        var legacy = legacyCommands("doUnpublishTopicSubscriptions", slice);
        var adapter = teardown(slice, LegKind.TOPIC_SUBSCRIPTION);

        assertThat(legacy).as("the legacy builders resolved both subscriptions, so the comparison is not vacuous").hasSize(2);
        assertThat(legacy).allMatch(command -> command instanceof KVCommand.Remove<?>);
        assertThat(adapter).isEqualTo(legacy);
        assertThat(((AetherKey.TopicSubscriptionKey) ((KVCommand.Remove<?>) adapter.getFirst()).key()).nodeId()).as("#1448: this node's row only").isEqualTo(SELF);
    }

    @Test
    void streamRemovals_equalTheLegacyBuilders_andRaiseNoWarning() throws Exception {
        var slice = new RuntimeFixtures.StreamSlice();

        var legacy = legacyCommands("doUnpublishStreamSubscriptions", slice);
        var adapter = teardown(slice, LegKind.STREAM_REGISTRATION);

        assertThat(legacy).as("the declared consumer resolved, the ghost one did not").hasSize(1);
        assertThat(legacy).allMatch(command -> command instanceof KVCommand.Remove<?>);
        assertThat(adapter).isEqualTo(legacy);
        org.awaitility.Awaitility.await().during(java.time.Duration.ofMillis(300)).atMost(java.time.Duration.ofSeconds(5)).until(() -> adapterWarnings.isEmpty() && legacyWarnings.isEmpty());
    }

    /// Removal of a consumer that never resolved clears its "not registered" mark, so a later registration of the same consumer after its slice
    /// was removed raises nothing (legacy `logUnresolvedOnRemoval`: "or one whose slice was removed in between, raises nothing").
    @Test
    void aStreamConsumerRemovedWhileUnresolved_raisesNoResolvedWarningWhenItLaterRegisters_likeLegacy() throws Exception {
        var slice = new RuntimeFixtures.StreamSlice();

        legacyCommands("doPublishStreamSubscriptions", slice);
        legs(slice, LegKind.STREAM_REGISTRATION);
        legacyCommands("doUnpublishStreamSubscriptions", slice);
        teardown(slice, LegKind.STREAM_REGISTRATION);
        ConfigService.setInstance(realBinderOver(TOML + "\n[streams.ghost]\npartitions = 2\n"));
        legacyCommands("doPublishStreamSubscriptions", slice);
        legs(slice, LegKind.STREAM_REGISTRATION);

        awaitWarnings(1);
        org.awaitility.Awaitility.await().during(java.time.Duration.ofMillis(300)).atMost(java.time.Duration.ofSeconds(5)).until(() -> adapterWarnings.size() == 1 && legacyWarnings.size() == 1);
        assertThat(warningLines(adapterWarnings)).as("only the first 'could NOT be registered'; no 'registered again'").hasSize(1).isEqualTo(warningLines(legacyWarnings));
    }

    @Test
    void scheduledRemovals_equalTheLegacyBuilders_taskAndPauseKey() throws Exception {
        var slice = new RuntimeFixtures.ScheduledSlice();

        var legacy = legacyCommands("doUnpublishScheduledTasks", slice);
        var adapter = teardown(slice, LegKind.SCHEDULED_TASK);

        assertThat(legacy).as("two tasks, each a task key and a pause key").hasSize(4);
        assertThat(legacy).allMatch(command -> command instanceof KVCommand.Remove<?>);
        assertThat(adapter).isEqualTo(legacy);
    }

    @Test
    void streamReferenceReleases_equalTheLegacyReleaseCommands() throws Exception {
        bindTwoStreamRoles();
        var slice = new RuntimeFixtures.StreamRoleSlice();

        kv.process(kv.createBatch(builders.streamReferences(ARTIFACT, slice).stream().map(LegCommand::command).toList()));
        var legacy = legacyStreamRefs(slice, "RELEASE");
        var adapter = builders.teardown(ARTIFACT, slice).stream().filter(leg -> leg.kind() == LegKind.STREAM_REF).toList();

        assertThat(legacy).as("two acquired roles, two releases").hasSize(2);
        assertThat(adapter.stream().map(LegCommand::command).toList()).isEqualTo(legacy);
        assertThat(adapter).extracting(LegCommand::command)
                           .extracting(KVCommand::key)
                           .as("#1978: each release removes this node's own holder key and nothing else")
                           .containsExactly(StreamRegistryHolderKey.streamRegistryHolderKey(EVENTS, SELF, ARTIFACT, 0L),
                                            StreamRegistryHolderKey.streamRegistryHolderKey(AUDIT, SELF, ARTIFACT, 0L));
        assertThat(adapter).extracting(LegCommand::command)
                           .as("#2505 F4: each release is witnessed by the value its acquire committed, so a late one cannot remove a re-acquire")
                           .allSatisfy(command -> assertThat(((KVCommand.Remove<AetherKey>) command).witness()).isEqualTo(kv.get(command.key())
                                                                                                                           .map(Object.class::cast)))
                           .allSatisfy(command -> assertThat(((KVCommand.Remove<AetherKey>) command).witness().isPresent()).isTrue());
    }

    /// #1978: removing a holder key that is not held is a no-op, so a release is built without reading whether the acquire committed, and
    /// without reaching for the cluster. Red when the release reads the registry (it would see no holder and build nothing).
    @Test
    void streamReferenceReleases_areBuiltWhenNothingWasAcquired_withoutReachingForTheCluster_likeLegacy() throws Exception {
        bindTwoStreamRoles();
        var slice = new RuntimeFixtures.StreamRoleSlice();
        var untouched = new SliceLegBuilders(new SliceLegBuilders.Sources(SELF,
                                                                         sliceStore,
                                                                         kv,
                                                                         () -> {
                                                                             throw new AssertionError("the cluster was read for a release");
                                                                         },
                                                                         () -> CLOCK,
                                                                         () -> OperatorWarningSink.handingOffTo(adapterWarnings::add)));
        var legacy = legacyStreamRefs(slice, "RELEASE");

        assertThat(legacy).as("legacy builds both releases with nothing acquired").hasSize(2);
        assertThat(untouched.teardown(ARTIFACT, slice).stream().map(LegCommand::command).toList()).isEqualTo(legacy);
    }

    /// Nothing bound to release means nothing to read the registry for: a slice without a blueprint's stream bindings leaves the cluster untouched.
    @Test
    void streamReferenceReleases_withoutBindings_doNotReachForTheCluster() throws Exception {
        var untouched = new SliceLegBuilders(new SliceLegBuilders.Sources(SELF,
                                                                         sliceStore,
                                                                         kv,
                                                                         () -> {
                                                                             throw new AssertionError("the cluster was read for a release nobody bound");
                                                                         },
                                                                         () -> CLOCK,
                                                                         () -> OperatorWarningSink.handingOffTo(adapterWarnings::add)));

        assertThat(untouched.teardown(ARTIFACT, new RuntimeFixtures.StreamRoleSlice())).isEmpty();
    }

    private static final ResourceAddress EVENTS = ResourceAddress.resourceAddress("ticketing", "events", "1.0.0").unwrap();
    private static final ResourceAddress AUDIT = ResourceAddress.resourceAddress("ticketing", "audit", "1.0.0").unwrap();

    private void bindTwoStreamRoles() {
        var blueprint = BlueprintId.blueprintId(BLUEPRINT);
        var events = EVENTS;
        var audit = AUDIT;

        owned(blueprint);
        kv.process(kv.createBatch(List.of(new KVCommand.Put<>(BlueprintStreamBindingsKey.blueprintStreamBindingsKey(blueprint),
                                                              BlueprintStreamBindingsValue.blueprintStreamBindingsValue(List.of(BlueprintStreamBindingsValue.NamedAddress.namedAddress("events", events),
                                                                                                                                BlueprintStreamBindingsValue.NamedAddress.namedAddress("audit", audit)))))));
    }

    /// The teardown batch of a mixed slice is in the legacy chain's order (topics, streams, releases, scheduled tasks); the FSM filters it by kind
    /// (R-3.4.5), the builder does not.
    @Test
    void theTeardownOfAMixedSlice_isInTheLegacyChainsOrder() throws Exception {
        var slice = new RuntimeFixtures.MixedSlice();
        var expected = new ArrayList<KVCommand<AetherKey>>();

        expected.addAll(legacyCommands("doUnpublishTopicSubscriptions", slice));
        expected.addAll(legacyCommands("doUnpublishStreamSubscriptions", slice));
        expected.addAll(legacyCommands("doUnpublishScheduledTasks", slice));

        var adapter = builders.teardown(ARTIFACT, slice);

        assertThat(expected).as("one topic, one stream, one scheduled task with its pause key").hasSize(4);
        assertThat(adapter.stream().map(LegCommand::command).toList()).isEqualTo(expected);
        assertThat(adapter).extracting(LegCommand::kind)
                           .containsExactly(LegKind.TOPIC_SUBSCRIPTION, LegKind.STREAM_REGISTRATION, LegKind.SCHEDULED_TASK, LegKind.SCHEDULED_TASK);
    }

    @Test
    void aSliceWithoutManifests_hasNoTeardown() throws Exception {
        var slice = new RuntimeFixtures.BareSlice();

        assertThat(builders.teardown(ARTIFACT, slice)).isEmpty();
        assertThat(legacyCommands("doUnpublishTopicSubscriptions", slice)).isEmpty();
    }

    // -- R-CF.22 (#2394, NT-155): the config-update sections, the [json] settings section included ------------------------------------
    /// The sections the legacy reader registers for `slice`, read through its private `readConfigUpdateEntriesFromManifest`.
    @SuppressWarnings("unchecked")
    private List<String> legacyConfigSections(Slice slice) throws Exception {
        Method reader = NodeDeploymentState.Active.class.getDeclaredMethod("readConfigUpdateEntriesFromManifest", Artifact.class, Slice.class);

        reader.setAccessible(true);
        var entries = (List<Object>) reader.invoke(legacyState(), ARTIFACT, slice);
        var sections = new ArrayList<String>();

        for (var entry : entries) {
            Method section = entry.getClass().getDeclaredMethod("configSection");

            section.setAccessible(true);
            sections.add((String) section.invoke(entry));
        }

        return sections;
    }

    /// Red when: the FSM2 builders drop the manifest's `json.settings.section`, which legacy registers since #2394.
    @Test
    void configUpdateSections_equalTheLegacyReader_withTheJsonSettingsSection() throws Exception {
        var slice = new ConfigCarryForwardChainTest.JsonRoutedSlice();

        var legacy = legacyConfigSections(slice);
        var adapter = builders.configUpdates(ARTIFACT, slice);

        assertThat(legacy).as("the legacy reader registers the binding and the json section, so the comparison is not vacuous")
                          .containsExactly("database", "json");
        assertThat(adapter.sections()).isEqualTo(legacy);
        assertThat(adapter.factoryClassName()).isEqualTo(ConfigCarryForwardChainTest.JsonProbe.class.getName());
    }

    /// The control: a slice whose manifest names a factory and no section registers nothing, under both readers.
    @Test
    void configUpdateSections_ofASliceWithoutSections_areEmpty_likeLegacy() throws Exception {
        var slice = new ConfigCarryForwardChainTest.UnroutedSlice();

        assertThat(legacyConfigSections(slice)).isEmpty();
        assertThat(builders.configUpdates(ARTIFACT, slice).isEmpty()).isTrue();
    }

    // -- #1337 parity (CUTOVER-BLOCKER) -------------------------------------------------------------------------------------
    // rc5 #1337 gave the LEGACY topic pass a tier on the subscription row, a TopicPublisher row and a deploy-time refusal of a tier conflict
    // in both orders. The FSM2 legs build all three (R-CF.12..14); each parity test compares them with the legacy builders on the same inputs.
    private static final String PARITY = "#1337 parity: required before the FSM2 cutover";
    private static final Artifact OTHER_PUBLISHER = Artifact.artifact("org.example:other-publisher:1.0.0").unwrap();
    private static final NodeId OTHER_NODE = NodeId.nodeId("core-9").unwrap();

    /// A slice that only publishes `orders`; its manifest is `PublisherSlice.manifest` (absent `orders` section: the ephemeral tier).
    interface PublisherSlice extends Slice {}

    /// A slice that publishes `orders` under a section that cannot be bound; its manifest is `F2bUndeclaredTierPublisherSlice.manifest`.
    interface F2bUndeclaredTierPublisherSlice extends Slice {}

    static final class UndeclaredTierPublisherSlice implements F2bUndeclaredTierPublisherSlice {
        @Override
        public List<SliceMethod<?, ?>> methods() {
            return List.of();
        }
    }

    /// A slice whose `orders` handler takes a MessageContext (`context=message`); its manifest is `ContextSubscriberSlice.manifest`.
    interface ContextSubscriberSlice extends Slice {}

    static final class PublisherOnlySlice implements PublisherSlice {
        @Override
        public List<SliceMethod<?, ?>> methods() {
            return List.of();
        }
    }

    static final class DurableSubscriberSlice implements ContextSubscriberSlice {
        @Override
        public List<SliceMethod<?, ?>> methods() {
            return List.of();
        }
    }

    private List<KVCommand<AetherKey>> allLegs(Slice slice) {
        return builders.legs(ARTIFACT, slice).unwrap().stream().map(LegCommand::command).toList();
    }

    private static boolean isPublisherPut(KVCommand<AetherKey> command) {
        return command instanceof KVCommand.Put<?, ?> put && put.key() instanceof TopicPublisherKey;
    }

    /// Seeds an ephemeral publisher row of another slice on another node at the address the durable subscriber resolves to.
    private void seedConflictingEphemeralPublisher(Slice durableSubscriber) throws Exception {
        var subscription = (KVCommand.Put<?, ?>) legacyCommands("doPublishTopicSubscriptions", durableSubscriber).getFirst();
        var address = ((TopicSubscriptionKey) subscription.key()).address();

        kv.process(kv.createBatch(List.of(new KVCommand.Put<AetherKey, AetherValue>(TopicPublisherKey.topicPublisherKey(address, OTHER_PUBLISHER, OTHER_NODE),
                                                                                    TopicPublisherValue.topicPublisherValue(OTHER_NODE, TopicTier.EPHEMERAL)))));
    }

    @Test
    void aContextSubscriber_recordsTheDurableTier_likeLegacy() throws Exception {
        var slice = new DurableSubscriberSlice();

        var legacy = legacyCommands("doPublishTopicSubscriptions", slice);
        var adapter = legs(slice, LegKind.TOPIC_SUBSCRIPTION);

        assertThat(legacy).as("the legacy builders resolved the subscription, so the comparison is not vacuous").hasSize(1);
        assertThat(adapter).isEqualTo(legacy);
        assertThat(((TopicSubscriptionValue) ((KVCommand.Put<?, ?>) adapter.getFirst()).value()).tier()).isEqualTo(TopicTier.DURABLE);
    }

    @Test
    void parity_fsm2WritesTheTopicPublisherRow_likeLegacy() throws Exception {
        var slice = new PublisherOnlySlice();

        var legacy = legacyCommands("doPublishTopicSubscriptions", slice);

        assertThat(allLegs(slice)).as(PARITY + ": the FSM2 legs must write the TopicPublisher row the legacy topic pass writes").isEqualTo(legacy);
    }

    /// R-CF.12, the durable branch: a publisher whose own section declares `durability = "durable"` writes a DURABLE row, as legacy does.
    @Test
    void aDurablePublisher_recordsTheDurableTier_likeLegacy() throws Exception {
        ConfigService.setInstance(realBinderOver(TOML + "\n[orders]\ntopic_name = \"orders\"\ndurability = \"durable\"\n"));
        var slice = new PublisherOnlySlice();

        var legacy = legacyCommands("doPublishTopicSubscriptions", slice);

        assertThat(legacy).as("the legacy builders wrote the publisher row, so the comparison is not vacuous").hasSize(1);
        assertThat(allLegs(slice)).isEqualTo(legacy);
        assertThat(((TopicPublisherValue) ((KVCommand.Put<?, ?>) legacy.getFirst()).value()).tier()).isEqualTo(TopicTier.DURABLE);
    }

    /// R-CF.12: a publisher whose tier cannot be read writes no row (nothing is refused on a guess), and its teardown still removes the key,
    /// as legacy does.
    @Test
    void anUndeclaredTierPublisher_writesNoRow_butItsTeardownRemovesTheKey_likeLegacy() throws Exception {
        var slice = new UndeclaredTierPublisherSlice();

        var legacyPublish = legacyCommands("doPublishTopicSubscriptions", slice);
        var legacyUnpublish = legacyCommands("doUnpublishTopicSubscriptions", slice);

        assertThat(legacyPublish).as("legacy writes no row for an UNDECLARED tier").isEmpty();
        assertThat(legacyUnpublish).as("but removes the key, so the comparison is not vacuous").hasSize(1);
        assertThat(allLegs(slice)).isEqualTo(legacyPublish);
        assertThat(teardown(slice, LegKind.TOPIC_SUBSCRIPTION)).isEqualTo(legacyUnpublish);
    }

    /// R-CF.12, the unload half: the teardown removes this node's TopicPublisher row, as the legacy unpublish pass does.
    @Test
    void parity_fsm2TeardownRemovesTheTopicPublisherRow_likeLegacy() throws Exception {
        var slice = new PublisherOnlySlice();

        var legacy = legacyCommands("doUnpublishTopicSubscriptions", slice);
        var adapter = teardown(slice, LegKind.TOPIC_SUBSCRIPTION);

        assertThat(legacy).as("the legacy unpublish removed the publisher row, so the comparison is not vacuous")
                          .anyMatch(command -> command instanceof KVCommand.Remove<?> remove && remove.key() instanceof TopicPublisherKey);
        assertThat(adapter).isEqualTo(legacy);
    }

    /// The controls of R-CF.13/14: a conflicting row of the SAME slice at another version is an upgrade, not a conflict, and refuses nothing.
    @Test
    void aConflictingRowOfTheSameSliceAtAnotherVersion_refusesNothing_likeLegacy() throws Exception {
        var slice = new DurableSubscriberSlice();
        var subscription = (KVCommand.Put<?, ?>) legacyCommands("doPublishTopicSubscriptions", slice).getFirst();
        var address = ((TopicSubscriptionKey) subscription.key()).address();
        var previous = ARTIFACT.base().withVersion(Version.version("0.9.0").unwrap());

        kv.process(kv.createBatch(List.of(new KVCommand.Put<AetherKey, AetherValue>(TopicPublisherKey.topicPublisherKey(address, previous, OTHER_NODE),
                                                                                    TopicPublisherValue.topicPublisherValue(OTHER_NODE, TopicTier.EPHEMERAL)))));
        var legacyFailure = legacyPublish("doPublishTopicSubscriptions", slice).await().fold(cause -> cause.message(), _ -> "no failure");
        var adapterFailure = builders.legs(ARTIFACT, slice).fold(cause -> cause.message(), _ -> "no failure");

        assertThat(legacyFailure).as("control: legacy refuses nothing").isEqualTo("no failure");
        assertThat(adapterFailure).isEqualTo("no failure");
    }

    /// The controls of R-CF.13/14: a row whose tier does not conflict (a DURABLE publisher at the subscriber's topic) and a conflicting row at
    /// another topic each refuse nothing, under legacy and FSM2 alike.
    @Test
    void aNonConflictingTier_andAConflictAtAnotherTopic_refuseNothing_likeLegacy() throws Exception {
        var slice = new DurableSubscriberSlice();
        var subscription = (KVCommand.Put<?, ?>) legacyCommands("doPublishTopicSubscriptions", slice).getFirst();
        var address = ((TopicSubscriptionKey) subscription.key()).address();
        var parts = address.asString().split(":");
        var elsewhere = ResourceAddress.resourceAddress(parts[0], "elsewhere", parts[2]).unwrap();

        kv.process(kv.createBatch(List.of(new KVCommand.Put<AetherKey, AetherValue>(TopicPublisherKey.topicPublisherKey(address, OTHER_PUBLISHER, OTHER_NODE),
                                                                                    TopicPublisherValue.topicPublisherValue(OTHER_NODE, TopicTier.DURABLE)),
                                          new KVCommand.Put<AetherKey, AetherValue>(TopicPublisherKey.topicPublisherKey(elsewhere, OTHER_PUBLISHER, OTHER_NODE),
                                                                                    TopicPublisherValue.topicPublisherValue(OTHER_NODE, TopicTier.EPHEMERAL)))));
        var legacyFailure = legacyPublish("doPublishTopicSubscriptions", slice).await().fold(cause -> cause.message(), _ -> "no failure");
        var adapterFailure = builders.legs(ARTIFACT, slice).fold(cause -> cause.message(), _ -> "no failure");

        assertThat(legacyFailure).as("control: legacy refuses nothing").isEqualTo("no failure");
        assertThat(adapterFailure).isEqualTo("no failure");
    }

    @Test
    void parity_fsm2RefusesATierConflict_likeLegacy() throws Exception {
        var slice = new DurableSubscriberSlice();

        seedConflictingEphemeralPublisher(slice);
        var legacyFailure = legacyPublish("doPublishTopicSubscriptions", slice).await().fold(cause -> cause.message(), _ -> "no failure");
        var adapterFailure = builders.legs(ARTIFACT, slice).fold(cause -> cause.message(), _ -> "no failure");

        assertThat(adapterFailure).as(PARITY + ": the FSM2 legs must refuse the tier conflict the legacy topic pass refuses").isEqualTo(legacyFailure);
    }

    /// Seeds two durable subscriber rows (two handlers) of another slice on another node at the address the publisher resolves to: the refusal
    /// names that slice once, as legacy's does.
    private void seedConflictingDurableSubscriber(Slice publisher) throws Exception {
        var row = (KVCommand.Put<?, ?>) legacyCommands("doPublishTopicSubscriptions", publisher).getFirst();
        var address = ((TopicPublisherKey) row.key()).address();

        kv.process(kv.createBatch(List.of(new KVCommand.Put<AetherKey, AetherValue>(TopicSubscriptionKey.topicSubscriptionKey(address,
                                                                                                                              OTHER_PUBLISHER,
                                                                                                                              MethodName.methodName("onMessage").unwrap(),
                                                                                                                              OTHER_NODE),
                                                                                    TopicSubscriptionValue.topicSubscriptionValue(OTHER_NODE, TopicTier.DURABLE)),
                                          new KVCommand.Put<AetherKey, AetherValue>(TopicSubscriptionKey.topicSubscriptionKey(address,
                                                                                                                              OTHER_PUBLISHER,
                                                                                                                              MethodName.methodName("onReplay").unwrap(),
                                                                                                                              OTHER_NODE),
                                                                                    TopicSubscriptionValue.topicSubscriptionValue(OTHER_NODE, TopicTier.DURABLE)))));
    }

    @Test
    void parity_fsm2RefusesAnEphemeralPublisher_likeLegacy() throws Exception {
        var slice = new PublisherOnlySlice();

        seedConflictingDurableSubscriber(slice);
        var legacyFailure = legacyPublish("doPublishTopicSubscriptions", slice).await().fold(cause -> cause.message(), _ -> "no failure");
        var adapterFailure = builders.legs(ARTIFACT, slice).fold(cause -> cause.message(), _ -> "no failure");

        assertThat(adapterFailure).as(PARITY + ": the FSM2 legs must refuse the ephemeral publisher the legacy topic pass refuses").isEqualTo(legacyFailure);
    }
}
