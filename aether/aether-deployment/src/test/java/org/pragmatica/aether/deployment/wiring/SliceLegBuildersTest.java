// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.wiring;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.apache.logging.log4j.Level;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.artifact.Version;
import org.pragmatica.aether.deployment.node.machine.LegCommand;
import org.pragmatica.aether.deployment.node.machine.LegCommand.LegKind;
import org.pragmatica.aether.deployment.wiring.RuntimeFixtures.FakeSliceStore;
import org.pragmatica.aether.slice.ExecutionMode;
import org.pragmatica.aether.slice.MethodName;
import org.pragmatica.aether.slice.Slice;
import org.pragmatica.aether.slice.SliceMethod;
import org.pragmatica.aether.slice.blueprint.BlueprintId;
import org.pragmatica.aether.slice.blueprint.OwningBlueprintResolver;
import org.pragmatica.aether.slice.blueprint.TopicAddressResolver;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.BlueprintStreamBindingsKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ScheduledTaskKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceTargetKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.StreamRegistryHolderKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.StreamRegistryKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.TopicPublisherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.TopicSubscriptionKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.BlueprintStreamBindingsValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ScheduledTaskValue;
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
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;
import org.pragmatica.testlogging.LogCapture;
import org.pragmatica.utility.warning.OperatorWarning;
import org.pragmatica.utility.warning.OperatorWarningCode;
import org.pragmatica.utility.warning.OperatorWarningSink;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.deployment.wiring.WiringFixtures.*;

/// W-30, the builder golden (phase-3 design 4.3, L3): for a given slice, configuration and committed state, the commands the adapter's builders
/// produce. Each test pins the FSM2 builder's own output (the command kinds, keys, tiers, order and warnings); the legacy `NodeDeploymentState`
/// builders this suite once compared against are gone (#2768), so no expectation here is derived from a second implementation. The per-holder
/// stream references (#1978, I-36) are pinned by key.
class SliceLegBuildersTest {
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
    private final List<OperatorWarning> adapterWarnings = new CopyOnWriteArrayList<>();
    private final CountDownLatch resolveReachedPublisher = new CountDownLatch(1);
    private SliceLegBuilders builders;

    @BeforeEach
    void setUp() {
        ConfigService.setInstance(realBinderOver(TOML));
        builders = newBuilders();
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

    private static ConfigService realBinderOver(String toml) {
        return ProviderBasedConfigService.providerBasedConfigService(ConfigurationProvider.builder().withSource(TomlConfigSource.tomlConfigSource(toml).unwrap()).build());
    }

    // -- the builders ------------------------------------------------------------------------------------------------------
    private List<KVCommand<AetherKey>> legs(Slice slice, LegKind kind) {
        return builders.legs(ARTIFACT, slice).unwrap().stream().filter(leg -> leg.kind() == kind).map(LegCommand::command).toList();
    }

    /// The operator-warning sink hands warnings to a drain thread, so they arrive after the call that raised them.
    private void awaitWarnings(int count) {
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(5)).until(() -> adapterWarnings.size() >= count);
    }

    private static final String NO_FAILURE = "no failure";

    private String failureOf(Slice slice) {
        return builders.legs(ARTIFACT, slice).fold(cause -> cause.message(), _ -> NO_FAILURE);
    }

    private void owned(BlueprintId blueprint) {
        kv.process(kv.createBatch(List.of(new KVCommand.Put<>(SliceTargetKey.sliceTargetKey(ARTIFACT.base()),
                                                              SliceTargetValue.sliceTargetValue(ARTIFACT.version(), 1, Option.some(blueprint))))));
    }

    private static List<KVCommand<AetherKey>> commandsOf(List<LegCommand> legs) {
        return legs.stream().map(LegCommand::command).toList();
    }

    private List<KVCommand<AetherKey>> teardown(Slice slice, LegKind kind) {
        return builders.teardown(ARTIFACT, slice).stream().filter(leg -> leg.kind() == kind).map(LegCommand::command).toList();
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

    // -- publish legs ------------------------------------------------------------------------------------------------------
    @Test
    void topicSubscriptions_areScopedToThisNode_underTheOwningBlueprintsNamespace() {
        owned(BlueprintId.blueprintId(BLUEPRINT));
        var slice = new RuntimeFixtures.TopicSlice();

        var adapter = legs(slice, LegKind.TOPIC_SUBSCRIPTION);
        var ordersAddress = TopicAddressResolver.resolve(OwningBlueprintResolver.owningBlueprintOf(kv, ARTIFACT), ARTIFACT, "orders").unwrap();

        assertThat(adapter).as("both declared subscriptions resolved").hasSize(2);
        assertThat(adapter).allMatch(command -> command instanceof KVCommand.Put<?, ?>);
        assertThat(adapter).extracting(command -> ((TopicSubscriptionKey) command.key()).nodeId()).as("#1448: scoped to this node").containsOnly(SELF);
        assertThat(adapter).extracting(command -> ((TopicSubscriptionKey) command.key()).address())
                           .as("the manifest's topic name is namespaced by the owning blueprint")
                           .contains(ordersAddress);
    }

    @Test
    void streamRegistrations_registerTheDeclaredConsumer_andRaiseTheNotRegisteredWarningForTheGhostOne() {
        var slice = new RuntimeFixtures.StreamSlice();

        var adapter = legs(slice, LegKind.STREAM_REGISTRATION);

        assertThat(adapter).as("the declared consumer registered, the ghost one did not").hasSize(1);
        assertThat(adapter).allMatch(command -> command instanceof KVCommand.Put<?, ?>);
        awaitWarnings(1);
        assertThat(adapterWarnings.getFirst().message()).contains("could NOT be registered").contains("streams.ghost");
    }

    @Test
    void aStreamConsumerThatRegistersAfterBeingRaised_raisesTheResolvedWarning() {
        var slice = new RuntimeFixtures.StreamSlice();

        legs(slice, LegKind.STREAM_REGISTRATION);
        ConfigService.setInstance(realBinderOver(TOML + "\n[streams.ghost]\npartitions = 2\n"));
        legs(slice, LegKind.STREAM_REGISTRATION);

        legs(slice, LegKind.STREAM_REGISTRATION);

        awaitWarnings(2);
        org.awaitility.Awaitility.await().during(java.time.Duration.ofMillis(300)).atMost(java.time.Duration.ofSeconds(5)).until(() -> adapterWarnings.size() == 2);
        assertThat(adapterWarnings.getFirst().message()).contains("could NOT be registered");
        assertThat(adapterWarnings.get(1).message()).contains("is registered again");
        assertThat(adapterWarnings).extracting(OperatorWarning::code)
                                   .containsExactly(OperatorWarningCode.STREAM_CONSUMER_NOT_REGISTERED,
                                                    OperatorWarningCode.STREAM_CONSUMER_REGISTERED_AGAIN);
        assertThat(adapterWarnings).extracting(OperatorWarning::subject)
                                   .containsOnly(ARTIFACT + ".onGhost[streams.ghost]");
    }

    @Test
    void scheduledTasks_publishOnePutPerTask() {
        var slice = new RuntimeFixtures.ScheduledSlice();

        var adapter = legs(slice, LegKind.SCHEDULED_TASK);

        assertThat(adapter).hasSize(2);
        assertThat(adapter).allMatch(command -> command instanceof KVCommand.Put<?, ?>);
    }

    @Test
    void anInvalidSchedule_failsNamingTheOffendingSchedules() {
        ConfigService.setInstance(realBinderOver("""
                                                 [scheduling.sweep]
                                                 interval = "every now and then"
                                                 [scheduling.nightly]
                                                 cron = "nonsense"
                                                 """));

        assertThat(failureOf(new RuntimeFixtures.ScheduledSlice())).contains("every now and then",
                                                                             "nonsense",
                                                                             "scheduling.sweep.sweep",
                                                                             "scheduling.nightly.nightly",
                                                                             "Invalid interval format",
                                                                             "exactly 5 fields");
    }

    /// Red when: a publish is written under another key, or loses the schedule text, the execution mode or the registering node.
    @Test
    void scheduledTasks_publishTheScheduleModeAndNodeUnderTheTaskKey() {
        ConfigService.setInstance(realBinderOver("""
                                                 [scheduling.sweep]
                                                 interval = "60s"
                                                 execution_mode = "ALL"
                                                 [scheduling.nightly]
                                                 cron = "0 0 * * *"
                                                 """));

        assertThat(legs(new RuntimeFixtures.ScheduledSlice(),
                        LegKind.SCHEDULED_TASK)).containsExactly(new KVCommand.Put<>(taskKey("scheduling.sweep", "sweep"),
                                                                                     ScheduledTaskValue.intervalTask(SELF,
                                                                                                                     "60s",
                                                                                                                     ExecutionMode.ALL)),
                                                                 new KVCommand.Put<>(taskKey("scheduling.nightly", "nightly"),
                                                                                     ScheduledTaskValue.cronTask(SELF,
                                                                                                                 "0 0 * * *",
                                                                                                                 ExecutionMode.SINGLE)));
    }

    /// Red when: a section that sets neither interval nor cron is skipped or published instead of failing the activation.
    @Test
    void aScheduleSectionWithNeitherIntervalNorCron_failsTheLegs() {
        ConfigService.setInstance(realBinderOver("""
                                                 [scheduling.sweep]
                                                 execution_mode = "SINGLE"
                                                 [scheduling.nightly]
                                                 cron = "0 0 * * *"
                                                 """));

        assertThat(failureOf(new RuntimeFixtures.ScheduledSlice())).contains("scheduling.sweep.sweep");
    }

    private static ScheduledTaskKey taskKey(String section, String method) {
        return ScheduledTaskKey.scheduledTaskKey(section, ARTIFACT, MethodName.methodName(method).unwrap());
    }

    /// The legs ride in one ACTIVE batch; their order is topics, then streams, then scheduled tasks, not the manifest's.
    @Test
    void theLegsOfAMixedSlice_areInTheTopicsStreamsScheduledOrder() {
        var slice = new RuntimeFixtures.MixedSlice();

        assertThat(builders.legs(ARTIFACT, slice).unwrap()).extracting(LegCommand::kind)
                                                          .containsExactly(LegKind.TOPIC_SUBSCRIPTION, LegKind.STREAM_REGISTRATION, LegKind.SCHEDULED_TASK);
    }

    @Test
    void streamReferences_ofTwoDeclaredRoles_areTheEntryTemplateAndTheHoldersOwnKeyEach() {
        var blueprint = BlueprintId.blueprintId(BLUEPRINT);
        var events = ResourceAddress.resourceAddress("ticketing", "events", "1.0.0").unwrap();
        var audit = ResourceAddress.resourceAddress("ticketing", "audit", "1.0.0").unwrap();

        owned(blueprint);
        kv.process(kv.createBatch(List.of(new KVCommand.Put<>(BlueprintStreamBindingsKey.blueprintStreamBindingsKey(blueprint),
                                                              BlueprintStreamBindingsValue.blueprintStreamBindingsValue(List.of(BlueprintStreamBindingsValue.NamedAddress.namedAddress("events", events),
                                                                                                                                BlueprintStreamBindingsValue.NamedAddress.namedAddress("audit", audit)))))));
        var slice = new RuntimeFixtures.StreamRoleSlice();

        var adapter = builders.streamReferences(ARTIFACT, slice);

        assertThat(adapter).as("two declared roles, each the entry's template record and the holder's own key").hasSize(4);
        assertThat(adapter).extracting(LegCommand::kind).containsOnly(LegKind.STREAM_REF);
        assertThat(commandsOf(adapter)).extracting(KVCommand::key)
                                       .contains(StreamRegistryHolderKey.streamRegistryHolderKey(events, SELF, ARTIFACT, 0L),
                                                 StreamRegistryHolderKey.streamRegistryHolderKey(audit, SELF, ARTIFACT, 0L));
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

    @Test
    void streamReferences_areEmpty_whenTheSliceHasNoOwningBlueprint() {
        assertThat(builders.streamReferences(ARTIFACT, new RuntimeFixtures.StreamRoleSlice())).isEmpty();
    }

    @Test
    void aSliceWithoutManifests_hasNoLegs_andNoReferences() {
        var slice = new RuntimeFixtures.BareSlice();

        assertThat(builders.legs(ARTIFACT, slice).unwrap()).isEmpty();
        assertThat(builders.streamReferences(ARTIFACT, slice)).isEmpty();
    }

    /// Red when: an unreadable manifest is silent or fails the legs, or an absent one is warned about.
    @Test
    void anUnreadableManifest_isWarnedAndSkipped_whileAnAbsentOneIsSilent() {
        try (var warnings = LogCapture.capture(SliceLegBuilders.class, Level.WARN, false)) {
            assertThat(builders.legs(ARTIFACT, new RuntimeFixtures.BareSlice()).unwrap()).isEmpty();
            assertThat(warnings.messages()).isEmpty();

            assertThat(builders.legs(ARTIFACT, new RuntimeFixtures.BrokenManifestSlice()).unwrap()).isEmpty();
            assertThat(warnings.messages()).isNotEmpty()
                                           .allSatisfy(message -> assertThat(message).contains("Could not read manifest",
                                                                                               ARTIFACT.asString(),
                                                                                               "Malformed"));
        }
    }

    // -- teardown (PREPARE_TEARDOWN, phase-3 design 4.3 step map; N13, N16) ----------------------------------------------------------
    @Test
    void topicRemovals_removeThisNodesSubscriptionRowsOnly() {
        owned(BlueprintId.blueprintId(BLUEPRINT));
        var adapter = teardown(new RuntimeFixtures.TopicSlice(), LegKind.TOPIC_SUBSCRIPTION);

        assertThat(adapter).as("both subscriptions resolved").hasSize(2);
        assertThat(adapter).allMatch(command -> command instanceof KVCommand.Remove<?>);
        assertThat(adapter).extracting(command -> ((TopicSubscriptionKey) command.key()).nodeId()).as("#1448: this node's row only").containsOnly(SELF);
    }

    @Test
    void streamRemovals_removeTheResolvedConsumer_andRaiseNoWarning() {
        var adapter = teardown(new RuntimeFixtures.StreamSlice(), LegKind.STREAM_REGISTRATION);

        assertThat(adapter).as("the declared consumer resolved, the ghost one did not").hasSize(1);
        assertThat(adapter).allMatch(command -> command instanceof KVCommand.Remove<?>);
        org.awaitility.Awaitility.await().during(java.time.Duration.ofMillis(300)).atMost(java.time.Duration.ofSeconds(5)).until(adapterWarnings::isEmpty);
    }

    /// Removal of a consumer that never resolved clears its "not registered" mark, so a later registration of the same consumer after its slice
    /// was removed raises nothing ("or one whose slice was removed in between, raises nothing").
    @Test
    void aStreamConsumerRemovedWhileUnresolved_raisesNoResolvedWarningWhenItLaterRegisters() {
        var slice = new RuntimeFixtures.StreamSlice();

        legs(slice, LegKind.STREAM_REGISTRATION);
        teardown(slice, LegKind.STREAM_REGISTRATION);
        ConfigService.setInstance(realBinderOver(TOML + "\n[streams.ghost]\npartitions = 2\n"));
        legs(slice, LegKind.STREAM_REGISTRATION);

        awaitWarnings(1);
        org.awaitility.Awaitility.await().during(java.time.Duration.ofMillis(300)).atMost(java.time.Duration.ofSeconds(5)).until(() -> adapterWarnings.size() == 1);
        assertThat(adapterWarnings.getFirst().message()).as("only the first 'could NOT be registered'; no 'registered again'").contains("could NOT be registered");
    }

    @Test
    void scheduledRemovals_removeTheTaskAndPauseKeyOfEachTask() {
        var adapter = teardown(new RuntimeFixtures.ScheduledSlice(), LegKind.SCHEDULED_TASK);

        assertThat(adapter).as("two tasks, each a task key and a pause key").hasSize(4);
        assertThat(adapter).allMatch(command -> command instanceof KVCommand.Remove<?>);
    }

    @Test
    void streamReferenceReleases_removeThisNodesHolderKeys_witnessedByTheAcquiredValue() {
        bindTwoStreamRoles();
        var slice = new RuntimeFixtures.StreamRoleSlice();

        kv.process(kv.createBatch(builders.streamReferences(ARTIFACT, slice).stream().map(LegCommand::command).toList()));
        var adapter = builders.teardown(ARTIFACT, slice).stream().filter(leg -> leg.kind() == LegKind.STREAM_REF).toList();

        assertThat(adapter).as("two acquired roles, two releases").hasSize(2);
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
    void streamReferenceReleases_areBuiltWhenNothingWasAcquired_withoutReachingForTheCluster() {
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

        var releases = untouched.teardown(ARTIFACT, slice);

        assertThat(releases).as("both releases are built with nothing acquired").hasSize(2);
        assertThat(releases).extracting(LegCommand::kind).containsOnly(LegKind.STREAM_REF);
        assertThat(releases).extracting(LegCommand::command)
                            .extracting(KVCommand::key)
                            .containsExactly(StreamRegistryHolderKey.streamRegistryHolderKey(EVENTS, SELF, ARTIFACT, 0L),
                                             StreamRegistryHolderKey.streamRegistryHolderKey(AUDIT, SELF, ARTIFACT, 0L));
    }

    /// Nothing bound to release means nothing to read the registry for: a slice without a blueprint's stream bindings leaves the cluster untouched.
    @Test
    void streamReferenceReleases_withoutBindings_doNotReachForTheCluster() {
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

    /// The teardown batch of a mixed slice is in the order topics, streams, scheduled tasks; the FSM filters it by kind (R-3.4.5), the builder does not.
    @Test
    void theTeardownOfAMixedSlice_isInTheTopicsStreamsScheduledOrder() {
        var adapter = builders.teardown(ARTIFACT, new RuntimeFixtures.MixedSlice());

        assertThat(adapter).as("one topic, one stream, one scheduled task with its pause key").hasSize(4);
        assertThat(adapter).allMatch(leg -> leg.command() instanceof KVCommand.Remove<?>);
        assertThat(adapter).extracting(LegCommand::kind)
                           .containsExactly(LegKind.TOPIC_SUBSCRIPTION, LegKind.STREAM_REGISTRATION, LegKind.SCHEDULED_TASK, LegKind.SCHEDULED_TASK);
    }

    @Test
    void aSliceWithoutManifests_hasNoTeardown() {
        assertThat(builders.teardown(ARTIFACT, new RuntimeFixtures.BareSlice())).isEmpty();
    }

    // -- R-CF.22 (#2394, NT-155): the config-update sections, the [json] settings section included ------------------------------------
    /// Red when: the FSM2 builders drop the manifest's `json.settings.section`, which is registered since #2394.
    @Test
    void configUpdateSections_includeTheJsonSettingsSection() {
        var slice = new ConfigCarryForwardChainTest.JsonRoutedSlice();

        var adapter = builders.configUpdates(ARTIFACT, slice);

        assertThat(adapter.sections()).as("the binding and the json section").containsExactly("database", "json");
        assertThat(adapter.factoryClassName()).isEqualTo(ConfigCarryForwardChainTest.JsonProbe.class.getName());
    }

    /// The control: a slice whose manifest names a factory and no section registers nothing.
    @Test
    void configUpdateSections_ofASliceWithoutSections_areEmpty() {
        assertThat(builders.configUpdates(ARTIFACT, new ConfigCarryForwardChainTest.UnroutedSlice()).isEmpty()).isTrue();
    }

    // -- #1337: topic tiers, publisher rows and the deploy-time tier refusal (R-CF.12..14) --------------------------------------------
    private static TopicTier publisherTier(KVCommand<AetherKey> command) {
        return ((TopicPublisherValue) ((KVCommand.Put<?, ?>) command).value()).tier();
    }

    /// Seeds an ephemeral publisher row of another slice on another node at the address the durable subscriber resolves to.
    private void seedConflictingEphemeralPublisher(Slice durableSubscriber) {
        var subscription = (KVCommand.Put<?, ?>) legs(durableSubscriber, LegKind.TOPIC_SUBSCRIPTION).getFirst();
        var address = ((TopicSubscriptionKey) subscription.key()).address();

        kv.process(kv.createBatch(List.of(new KVCommand.Put<AetherKey, AetherValue>(TopicPublisherKey.topicPublisherKey(address, OTHER_PUBLISHER, OTHER_NODE),
                                                                                    TopicPublisherValue.topicPublisherValue(OTHER_NODE, TopicTier.EPHEMERAL)))));
    }

    @Test
    void aContextSubscriber_recordsTheDurableTier() {
        var adapter = legs(new DurableSubscriberSlice(), LegKind.TOPIC_SUBSCRIPTION);

        assertThat(adapter).as("the subscription resolved").hasSize(1);
        assertThat(((TopicSubscriptionValue) ((KVCommand.Put<?, ?>) adapter.getFirst()).value()).tier()).isEqualTo(TopicTier.DURABLE);
    }

    @Test
    void aPublisher_writesTheTopicPublisherRow_onTheEphemeralTierByDefault() {
        var publisherRows = allLegs(new PublisherOnlySlice()).stream().filter(SliceLegBuildersTest::isPublisherPut).toList();

        assertThat(publisherRows).as("the FSM2 legs write the TopicPublisher row").hasSize(1);
        assertThat(publisherTier(publisherRows.getFirst())).isEqualTo(TopicTier.EPHEMERAL);
    }

    /// R-CF.12, the durable branch: a publisher whose own section declares `durability = "durable"` writes a DURABLE row.
    @Test
    void aDurablePublisher_recordsTheDurableTier() {
        ConfigService.setInstance(realBinderOver(TOML + "\n[orders]\ntopic_name = \"orders\"\ndurability = \"durable\"\n"));

        var publisherRows = allLegs(new PublisherOnlySlice()).stream().filter(SliceLegBuildersTest::isPublisherPut).toList();

        assertThat(publisherRows).as("the publisher row is written").hasSize(1);
        assertThat(publisherTier(publisherRows.getFirst())).isEqualTo(TopicTier.DURABLE);
    }

    /// R-CF.12: a publisher whose tier cannot be read writes no row (nothing is refused on a guess), and its teardown still removes the key.
    @Test
    void anUndeclaredTierPublisher_writesNoRow_butItsTeardownRemovesTheKey() {
        var slice = new UndeclaredTierPublisherSlice();
        var removals = teardown(slice, LegKind.TOPIC_SUBSCRIPTION);

        assertThat(allLegs(slice)).as("no row for an UNDECLARED tier").isEmpty();
        assertThat(removals).as("but the key is removed").hasSize(1);
        assertThat(removals).allMatch(command -> command instanceof KVCommand.Remove<?> remove && remove.key() instanceof TopicPublisherKey);
    }

    /// R-CF.12, the unload half: the teardown removes this node's TopicPublisher row.
    @Test
    void theTeardownOfAPublisher_removesTheTopicPublisherRow() {
        assertThat(teardown(new PublisherOnlySlice(), LegKind.TOPIC_SUBSCRIPTION))
            .anyMatch(command -> command instanceof KVCommand.Remove<?> remove && remove.key() instanceof TopicPublisherKey);
    }

    /// The controls of R-CF.13/14: a conflicting row of the SAME slice at another version is an upgrade, not a conflict, and refuses nothing.
    @Test
    void aConflictingRowOfTheSameSliceAtAnotherVersion_refusesNothing() {
        var slice = new DurableSubscriberSlice();
        var subscription = (KVCommand.Put<?, ?>) legs(slice, LegKind.TOPIC_SUBSCRIPTION).getFirst();
        var address = ((TopicSubscriptionKey) subscription.key()).address();
        var previous = ARTIFACT.base().withVersion(Version.version("0.9.0").unwrap());

        kv.process(kv.createBatch(List.of(new KVCommand.Put<AetherKey, AetherValue>(TopicPublisherKey.topicPublisherKey(address, previous, OTHER_NODE),
                                                                                    TopicPublisherValue.topicPublisherValue(OTHER_NODE, TopicTier.EPHEMERAL)))));

        assertThat(failureOf(slice)).isEqualTo(NO_FAILURE);
    }

    /// The controls of R-CF.13/14: a row whose tier does not conflict (a DURABLE publisher at the subscriber's topic) and a conflicting row at
    /// another topic each refuse nothing.
    @Test
    void aNonConflictingTier_andAConflictAtAnotherTopic_refuseNothing() {
        var slice = new DurableSubscriberSlice();
        var subscription = (KVCommand.Put<?, ?>) legs(slice, LegKind.TOPIC_SUBSCRIPTION).getFirst();
        var address = ((TopicSubscriptionKey) subscription.key()).address();
        var parts = address.asString().split(":");
        var elsewhere = ResourceAddress.resourceAddress(parts[0], "elsewhere", parts[2]).unwrap();

        kv.process(kv.createBatch(List.of(new KVCommand.Put<AetherKey, AetherValue>(TopicPublisherKey.topicPublisherKey(address, OTHER_PUBLISHER, OTHER_NODE),
                                                                                    TopicPublisherValue.topicPublisherValue(OTHER_NODE, TopicTier.DURABLE)),
                                          new KVCommand.Put<AetherKey, AetherValue>(TopicPublisherKey.topicPublisherKey(elsewhere, OTHER_PUBLISHER, OTHER_NODE),
                                                                                    TopicPublisherValue.topicPublisherValue(OTHER_NODE, TopicTier.EPHEMERAL)))));

        assertThat(failureOf(slice)).isEqualTo(NO_FAILURE);
    }

    @Test
    void aTierConflict_isRefused_whenADurableSubscriberMeetsAnEphemeralPublisher() {
        var slice = new DurableSubscriberSlice();

        seedConflictingEphemeralPublisher(slice);

        assertThat(failureOf(slice)).as("the FSM2 legs refuse the tier conflict").contains("needs a durable topic").contains("publishes it on the EPHEMERAL tier");
    }

    /// Seeds two durable subscriber rows (two handlers) of another slice on another node at the address the publisher resolves to: the refusal
    /// names that slice.
    private void seedConflictingDurableSubscriber(Slice publisher) {
        var row = allLegs(publisher).stream().filter(SliceLegBuildersTest::isPublisherPut).findFirst().orElseThrow();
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
    void anEphemeralPublisher_isRefused_whenADurableSubscriberStands() {
        var slice = new PublisherOnlySlice();

        seedConflictingDurableSubscriber(slice);

        assertThat(failureOf(slice)).as("the FSM2 legs refuse the ephemeral publisher").contains("is published on the EPHEMERAL tier by").contains("needs a durable topic");
    }

    // -- #4049: the tier rows the legacy TopicSubscriptionNamespace suite pinned -----------------------------------------------------
    private void useOrdersDurability(String durability) {
        ConfigService.setInstance(realBinderOver(TOML + "\n[orders]\ntopic_name = \"orders\"\ndurability = \"" + durability + "\"\n"));
    }

    private void seedSubscriberRow(Slice publisher, TopicTier tier) {
        var row = allLegs(publisher).stream().filter(SliceLegBuildersTest::isPublisherPut).findFirst().orElseThrow();
        var key = TopicSubscriptionKey.topicSubscriptionKey(((TopicPublisherKey) row.key()).address(),
                                                            OTHER_PUBLISHER,
                                                            MethodName.methodName("onMessage").unwrap(),
                                                            OTHER_NODE);

        kv.process(kv.createBatch(List.of(new KVCommand.Put<AetherKey, AetherValue>(key, TopicSubscriptionValue.topicSubscriptionValue(OTHER_NODE, tier)))));
    }

    @Test
    void aBareHandler_recordsAny_andIsAcceptedBesideAnEphemeralPublisher() {
        var slice = new RuntimeFixtures.TopicSlice();

        assertThat(legs(slice, LegKind.TOPIC_SUBSCRIPTION))
            .extracting(command -> ((TopicSubscriptionValue) ((KVCommand.Put<?, ?>) command).value()).tier())
            .containsOnly(TopicTier.ANY);

        seedConflictingEphemeralPublisher(slice);

        assertThat(failureOf(slice)).isEqualTo(NO_FAILURE);
    }

    @Test
    void aPublisherSectionSayingEphemeral_recordsTheEphemeralTier() {
        useOrdersDurability("ephemeral");

        var publisherRows = allLegs(new PublisherOnlySlice()).stream().filter(SliceLegBuildersTest::isPublisherPut).toList();

        assertThat(publisherRows).hasSize(1);
        assertThat(publisherTier(publisherRows.getFirst())).isEqualTo(TopicTier.EPHEMERAL);
    }

    @Test
    void anEphemeralPublisher_isAccepted_whileABareSubscriberStands() {
        var slice = new PublisherOnlySlice();

        seedSubscriberRow(slice, TopicTier.ANY);

        assertThat(failureOf(slice)).isEqualTo(NO_FAILURE);
    }

    @Test
    void aDurablePublisher_isAccepted_whileADurableSubscriberStands() {
        useOrdersDurability("durable");
        var slice = new PublisherOnlySlice();

        seedSubscriberRow(slice, TopicTier.DURABLE);

        assertThat(failureOf(slice)).isEqualTo(NO_FAILURE);
    }

    /// The unload removes exactly the key the activation wrote, so a durable subscriber of the same topic is accepted afterwards.
    @Test
    void unloadingAPublisher_removesExactlyItsRow_andFreesTheTopicForADurableSubscriber() {
        var blueprint = BlueprintId.blueprintId(BLUEPRINT);
        owned(blueprint);
        kv.process(kv.createBatch(List.of(new KVCommand.Put<>(SliceTargetKey.sliceTargetKey(OTHER_PUBLISHER.base()),
                                                              SliceTargetValue.sliceTargetValue(OTHER_PUBLISHER.version(), 1, Option.some(blueprint))))));
        var written = allLegs(new PublisherOnlySlice()).stream().filter(SliceLegBuildersTest::isPublisherPut).toList();

        kv.process(kv.createBatch(written));
        assertThat(builders.legs(OTHER_PUBLISHER, new DurableSubscriberSlice()).isFailure()).as("refused while the row stands").isTrue();

        var removals = teardown(new PublisherOnlySlice(), LegKind.TOPIC_SUBSCRIPTION);
        kv.process(kv.createBatch(removals));

        assertThat(removals).extracting(command -> (AetherKey) command.key()).containsExactly(written.getFirst().key());
        assertThat(builders.legs(OTHER_PUBLISHER, new DurableSubscriberSlice()).isSuccess()).isTrue();
    }
}
