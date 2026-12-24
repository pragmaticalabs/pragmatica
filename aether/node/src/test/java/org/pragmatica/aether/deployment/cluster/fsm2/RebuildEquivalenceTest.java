// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster.fsm2;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.deployment.cluster.fsm2.ClusterModel.SubmitKind;
import org.pragmatica.aether.slice.blueprint.BlueprintId;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.AppBlueprintKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceObservedKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceTargetKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.VersionRoutingKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.AppBlueprintValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentOutcomeValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceDesiredValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceGoal;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceObservedState;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceObservedValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceTargetValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.VersionRoutingValue;
import org.pragmatica.consensus.NodeId;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

import static org.pragmatica.aether.deployment.cluster.fsm2.Fixtures.*;
import static org.pragmatica.aether.deployment.cluster.fsm2.LcSupport.node;
import static org.pragmatica.aether.deployment.cluster.fsm2.LcSupport.publish;
import static org.assertj.core.api.Assertions.assertThat;


/// #4049: what a new leader rebuilds from the store decides the same as what the old leader held in memory. Each state is built twice by
/// the same inputs; one harness keeps the model that lived through them, the other loses it and rebuilds from the committed rows.
///
/// The comparison walks every field of [ClusterModel] by reflection, so a field added later is compared unless [#HARMLESS] names it with
/// the reason it may differ. The commands are compared whole: kind, key, expected value and new value of every mutation, and every guard.
class RebuildEquivalenceTest {
    private static final List<NodeId> CORES = List.of(CORE_1, CORE_2, CORE_3);
    private static final Artifact ORDERS_V3 = artifact("org.example:orders:3.0.0");
    private static final Artifact ORDERS_OLD = artifact("org.example:orders:0.9.0");
    private static final List<Artifact> SLICES = List.of(ORDERS_OLD, ORDERS, ORDERS_V2, ORDERS_V3, BILLING);
    private static final int SETTLED = 12;
    private static final int LONG_ENOUGH = 40;

    /// The fields that may differ, each with its reason.
    private static final Map<String, String> HARMLESS = Map.of();

    // -- the states ------------------------------------------------------------------------------------------------
    private enum State {
        PUBLISHED(h -> deploy(h, "1.0.0", ORDERS)),
        LOADING_ON_ONE_NODE(h -> {
            PUBLISHED.build.accept(h);
            nodes(h).getFirst().follows(ORDERS).follows(BILLING);
            h.drain();
        }),
        RUNNING(h -> {
            PUBLISHED.build.accept(h);
            play(h, SETTLED);
        }),
        FAILED_ONCE(h -> {
            PUBLISHED.build.accept(h);
            nodes(h).getFirst().fails(ORDERS, false);
            h.drain();
        }),
        ROLLED_BACK(h -> {
            PUBLISHED.build.accept(h);
            nodes(h).getFirst().fails(ORDERS, true);
            h.drain();
            play(h, SETTLED);
        }),
        SCALED(h -> {
            RUNNING.build.accept(h);
            retarget(h, target -> target.withInstances(3));
        }),
        REGISTERED(h -> {
            RUNNING.build.accept(h);
            register(h, "2.0.0", ORDERS_V2);
        }),
        OLDER_REGISTERED(h -> {
            RUNNING.build.accept(h);
            register(h, "0.9.0", ORDERS_OLD);
        }),
        UPGRADED(h -> {
            RUNNING.build.accept(h);
            deploy(h, "2.0.0", ORDERS_V2);
            play(h, SETTLED);
        }),
        DOWNGRADED(h -> {
            RUNNING.build.accept(h);
            deploy(h, "0.9.0", ORDERS_OLD);
            play(h, SETTLED);
        }),
        ROLLOUT_STARTED(h -> {
            REGISTERED.build.accept(h);
            h.seed(new VersionRoutingKey(ORDERS.base()),
                   new VersionRoutingValue(ORDERS.version(), ORDERS_V2.version(), 0, 100, h.wallMs));
            retarget(h, target -> target.withVersion(ORDERS_V2.version()));
        }),
        ROLLOUT_HALF_WAY(h -> {
            ROLLOUT_STARTED.build.accept(h);
            play(h, SETTLED);
        }),
        DRAINING(h -> {
            RUNNING.build.accept(h);
            drainHost(h);
        }),
        DRAINED(h -> {
            DRAINING.build.accept(h);
            play(h, SETTLED);
        }),
        NODE_GONE(h -> {
            RUNNING.build.accept(h);
            depart(h);
        }),
        DELETE_PENDING(h -> {
            RUNNING.build.accept(h);
            h.holdKinds = Set.of(SubmitKind.BLUEPRINT_REMOVAL);
            delete(h);
            h.holdKinds = Set.of();
            assertThat(h.held).as("control: the removal is in flight").isNotEmpty();
        }),
        DELETED_STILL_UNLOADING(h -> {
            RUNNING.build.accept(h);
            delete(h);
        }),
        DELETED(h -> {
            DELETED_STILL_UNLOADING.build.accept(h);
            play(h, SETTLED);
        });

        private final Consumer<FsmHarness> build;

        State(Consumer<FsmHarness> build) {
            this.build = build;
        }

        FsmHarness lived() {
            var world = MbWorld.world(CORE_1, CORE_2, CORE_3);

            world.admit(CORE_1, 11L);
            world.admit(CORE_2, 12L);
            world.admit(CORE_3, 13L);
            world.activate();
            build.accept(world.h);

            return world.h;
        }
    }

    /// The order in which the snapshot lists the committed rows: a rebuilt model must not depend on it.
    private enum Order {
        SORTED,
        REVERSED;

        ClusterInput.Snapshot of(ClusterInput.Snapshot sorted) {
            return ClusterInput.Snapshot.snapshot(this == SORTED
                                                  ? sorted.entries()
                                                  : sorted.entries().reversed(),
                                                  sorted.seams(),
                                                  sorted.admissions(),
                                                  sorted.leader(),
                                                  sorted.dead());
        }
    }

    // -- the later actions -----------------------------------------------------------------------------------------
    private enum Action {
        RECONCILE(h -> h.deliver(new ClusterInput.Reconcile())),
        TICK(RebuildEquivalenceTest::tick),
        DRAIN(RebuildEquivalenceTest::drainHost),
        DEPART(RebuildEquivalenceTest::depart),
        DELETE(RebuildEquivalenceTest::delete),
        DELETE_OTHER_VERSION(h -> {
            h.seedRemove(new AppBlueprintKey(app("2.0.0")));
            h.seedRemove(new AppBlueprintKey(app("0.9.0")));
            h.drain();
        }),
        PUBLISH_NEW(h -> deploy(h, "3.0.0", ORDERS_V3)),
        ROLLOUT_COMPLETE(h -> {
            h.seedRemove(new VersionRoutingKey(ORDERS.base()));
            h.drain();
        }),
        ROLLOUT_ROLLBACK(h -> {
            h.store.get(new SliceTargetKey(ORDERS.base()))
                   .map(SliceTargetValue.class::cast)
                   .onPresent(target -> h.seed(new SliceTargetKey(ORDERS.base()), target.withVersion(ORDERS.version())));
            h.seedRemove(new VersionRoutingKey(ORDERS.base()));
            h.drain();
        });

        private final Consumer<FsmHarness> run;

        Action(Consumer<FsmHarness> run) {
            this.run = run;
        }
    }

    // -- the general test ------------------------------------------------------------------------------------------
    @ParameterizedTest
    @EnumSource(Order.class)
    void rebuiltModel_equalsTheModelThatLivedThroughIt(Order order) {
        assertThat(modelDifferences(order, general(order))).isEmpty();
    }

    @ParameterizedTest
    @MethodSource("orderedActions")
    void laterAction_givesTheSameCommandsAndEndsInTheSameRows(Order order, Action action) {
        assertThat(actionDifferences(order, action, general(order))).isEmpty();
    }

    private static Stream<Arguments> orderedActions() {
        return Stream.of(Order.values())
                     .flatMap(order -> Stream.of(Action.values())
                                             .map(action -> Arguments.of(order, action)));
    }

    /// A stale entry would hide a field that a later change makes decide something.
    @Test
    void everyHarmlessField_exists() {
        assertThat(fieldsOf(State.RUNNING.lived().model()).keySet()).containsAll(HARMLESS.keySet());
    }

    // -- the known bugs --------------------------------------------------------------------------------------------
    /// G1 (`Indexer`, `ownerByBase`): the last blueprint indexed owns the base, so with two versions stored the owner depends on the order of the snapshot.
    @ParameterizedTest
    @EnumSource(Order.class)
    void g1_ownerOfABaseWithTwoVersions_isRebuiltAsItWas(Order order) {
        assertThat(modelDifferences(order, twoVersions(order))).isEmpty();
    }

    /// G1: the owner decides which targets a blueprint delete removes.
    @ParameterizedTest
    @MethodSource("orderedActions")
    void g1_laterActionWithTwoVersions_givesTheSameCommands(Order order, Action action) {
        assertThat(actionDifferences(order, action, twoVersions(order))).isEmpty();
    }

    /// D1 (`Drains`, the eligible count): a new leader has heard only itself, so its ready view is narrow until the next sample. It must not
    /// unload an original the old leader keeps.
    @Test
    void d1_drainUnderTheNarrowReadyViewOfANewLeader_unloadsWhatTheOldLeaderWould() {
        var lived = State.RUNNING.lived();
        var rebuilt = State.RUNNING.lived();
        var host = hostOfOrders(lived);

        lived.clearLog();
        drainHost(lived);
        rebuilt.seams = rebuilt.seams.withDraining(Set.of(host)).withReady(Set.of(FsmHarness.SELF));
        changeLeader(rebuilt, Order.SORTED);
        assertThat(unloads(rebuilt)).isEqualTo(unloads(lived));
    }

    private static List<AetherKey> unloads(FsmHarness h) {
        return h.submits()
                .stream()
                .flatMap(submit -> submit.transaction().mutations().stream())
                .filter(mutation -> mutation.replacement()
                                            .filter(value -> value instanceof SliceDesiredValue desired && desired.goal() == SliceGoal.UNLOADED)
                                            .isPresent())
                .map(mutation -> mutation.key())
                .toList();
    }

    /// The states whose owner of ORDERS G1 rebuilds wrong: those where the last version put is not the last one the snapshot lists.
    private static List<State> twoVersions(Order order) {
        return order == Order.SORTED
               ? List.of(State.OLDER_REGISTERED, State.DOWNGRADED)
               : List.of(State.REGISTERED, State.UPGRADED, State.ROLLOUT_STARTED, State.ROLLOUT_HALF_WAY);
    }

    private static List<State> general(Order order) {
        var known = twoVersions(order);

        return Stream.of(State.values()).filter(state -> !known.contains(state)).toList();
    }

    // -- the comparison --------------------------------------------------------------------------------------------
    /// By field: the states in which it differs, and the first difference.
    private static Map<String, String> modelDifferences(Order order, List<State> states) {
        var found = new TreeMap<String, String>();
        var where = new TreeMap<String, List<State>>();

        for (var state : states) {
            var lived = reconciled(state.lived());
            var rebuilt = changeLeader(state.lived(), order);
            var before = fieldsOf(lived.model());
            var after = fieldsOf(rebuilt.model());

            for (var field : before.keySet()) {
                if (!HARMLESS.containsKey(field) && !Objects.equals(before.get(field), after.get(field))) {
                    found.putIfAbsent(field, difference(before.get(field), after.get(field)));
                    where.computeIfAbsent(field, _ -> new ArrayList<>()).add(state);
                }
            }
        }

        found.replaceAll((field, first) -> where.get(field) + " " + first);

        return found;
    }

    /// By state: the commands of the takeover, of the action, and the rows the cluster settles in.
    private static Map<String, String> actionDifferences(Order order, Action action, List<State> states) {
        var found = new TreeMap<String, String>();

        for (var state : states) {
            var lived = reconciled(state.lived());
            var rebuilt = changeLeader(state.lived(), order);

            compare(found, state + " takeover", commands(lived), commands(rebuilt));
            lived.clearLog();
            rebuilt.clearLog();
            action.run.accept(lived);
            action.run.accept(rebuilt);
            compare(found, state + " " + action, commands(lived), commands(rebuilt));
            play(lived, LONG_ENOUGH);
            play(rebuilt, LONG_ENOUGH);
            compare(found, state + " " + action + " settled", rows(lived), rows(rebuilt));
        }

        return found;
    }

    private static void compare(Map<String, String> found, String name, Object lived, Object rebuilt) {
        if (!lived.equals(rebuilt)) {
            found.put(name, difference(lived, rebuilt));
        }
    }

    private static String difference(Object lived, Object rebuilt) {
        return lived instanceof Collection<?> left && rebuilt instanceof Collection<?> right
               ? "lived only " + brief(without(left, right)) + " rebuilt only " + brief(without(right, left))
               : lived instanceof Map<?, ?> before && rebuilt instanceof Map<?, ?> after
                 ? "lived only " + brief(without(before.entrySet(), after.entrySet())) + " rebuilt only " + brief(without(after.entrySet(),
                                                                                                                         before.entrySet()))
                 : "lived " + brief(lived) + " rebuilt " + brief(rebuilt);
    }

    private static List<?> without(Collection<?> all, Collection<?> removed) {
        return all.stream().filter(element -> !removed.contains(element)).toList();
    }

    private static String brief(Object value) {
        var text = String.valueOf(value);

        return text.length() > 260
               ? text.substring(0, 260) + "..."
               : text;
    }

    /// Every field of the model by name; the scan meter counts work and is no state.
    private static Map<String, Object> fieldsOf(ClusterModel model) {
        var fields = new TreeMap<String, Object>();

        for (var field : ClusterModel.class.getDeclaredFields()) {
            if (!Modifier.isStatic(field.getModifiers()) && field.getType() != ScanMeter.class) {
                fields.put(field.getName(), plain(read(field, model)));
            }
        }

        return fields;
    }

    private static Object read(Field field, ClusterModel model) {
        try {
            field.setAccessible(true);

            return field.get(model);
        } catch (IllegalAccessException e) {
            throw new AssertionError(e);
        }
    }

    /// The persistent collections compare by identity; as plain collections they compare by content.
    private static Object plain(Object value) {
        return switch (value) {
            case PMap<?, ?> map -> plainMap(map);
            case PSet<?> set -> new HashSet<>(set.toList());
            default -> value;
        };
    }

    private static Map<Object, Object> plainMap(PMap<?, ?> map) {
        var all = new HashMap<Object, Object>();

        for (var entry : map.entries()) {
            all.put(entry.getKey(), plain(entry.getValue()));
        }

        return all;
    }

    private static Set<List<Object>> commands(FsmHarness h) {
        var commands = new HashSet<List<Object>>();

        for (var submit : h.submits()) {
            submit.transaction().mutations().forEach(mutation -> commands.add(List.of(submit.kind(), mutation)));
            submit.transaction().guards().forEach(guard -> commands.add(List.of(submit.kind(), guard)));
        }

        return commands;
    }

    /// What the committed rows say, without the times and generations at which it was said.
    private static Set<String> rows(FsmHarness h) {
        var rows = new TreeSet<String>();

        h.snapshot().entries().forEach(entry -> rows.add(entry.key() + "=" + said(entry.value())));

        return rows;
    }

    private static String said(AetherValue value) {
        return switch (value) {
            case SliceDesiredValue desired -> desired.goal().name();
            case SliceObservedValue observed -> observed.state().name();
            case SliceTargetValue target -> target.currentVersion() + "x" + target.targetInstances() + target.owningBlueprint();
            case DeploymentOutcomeValue outcome -> outcome.status().name();
            default -> value.getClass().getSimpleName();
        };
    }

    // -- the world -------------------------------------------------------------------------------------------------
    /// The old leader's own pass, the counterpart of the pass every `Rebuild` queues.
    private static FsmHarness reconciled(FsmHarness h) {
        h.clearLog();

        return h.deliver(new ClusterInput.Reconcile());
    }

    /// A node with no memory takes over: the committed rows, the seams and the admissions are all it has. A write in flight is lost.
    private static FsmHarness changeLeader(FsmHarness h, Order order) {
        h.mailbox.clear();
        h.timers.clear();
        h.held.clear();
        h.state = h.fsm.step(ClusterState.initial(), new ClusterInput.Activate()).state();
        h.clearLog();

        return h.deliver(new ClusterInput.Rebuild(order.of(h.snapshot())));
    }

    private static BlueprintId app(String version) {
        return blueprintId("org.example:app:" + version);
    }

    private static AppBlueprintValue blueprintOf(String version, boolean registerOnly, Artifact orders) {
        return blueprint("org.example:app:" + version,
                         registerOnly,
                         "attempt-" + version,
                         slice(orders, 2, 1, Set.of(BILLING)),
                         slice(BILLING, 1, 1, Set.of()));
    }

    private static void deploy(FsmHarness h, String version, Artifact orders) {
        publish(h, blueprintOf(version, false, orders));
    }

    private static void register(FsmHarness h, String version, Artifact orders) {
        h.seed(new AppBlueprintKey(app(version)), blueprintOf(version, true, orders));
        h.drain();
    }

    private static void delete(FsmHarness h) {
        h.seedRemove(new AppBlueprintKey(app("1.0.0")));
        h.drain();
    }

    private static void retarget(FsmHarness h, UnaryOperator<SliceTargetValue> change) {
        var key = new SliceTargetKey(ORDERS.base());

        h.seed(key, change.apply((SliceTargetValue) h.store.get(key).unwrap()));
        h.drain();
    }

    private static NodeId hostOfOrders(FsmHarness h) {
        return CORES.stream()
                    .filter(core -> SLICES.stream()
                                          .filter(artifact -> artifact.base().equals(ORDERS.base()))
                                          .anyMatch(artifact -> h.store.get(new SliceObservedKey(core, artifact)).isPresent()))
                    .findFirst()
                    .orElse(CORE_1);
    }

    private static void drainHost(FsmHarness h) {
        h.seams = h.seams.withDraining(Set.of(hostOfOrders(h)));
        h.deliver(new ClusterInput.SeamsRefreshed(h.seams));
    }

    private static void depart(FsmHarness h) {
        var gone = hostOfOrders(h);
        var left = new HashSet<>(CORES);

        left.remove(gone);
        h.seams = h.seams.withCountedCores(left).withReady(left);
        h.deliver(new ClusterInput.SeamsRefreshed(h.seams));
        h.deliver(new ClusterInput.NodeRemoved(gone));
    }

    private static void tick(FsmHarness h) {
        h.advance(h.settings.timing().tick());
    }

    private static List<NodeSim> nodes(FsmHarness h) {
        return CORES.stream()
                    .filter(h.seams.countedCores()::contains)
                    .map(core -> node(h, core, 11L + CORES.indexOf(core)))
                    .toList();
    }

    /// The counted nodes follow their goals and drop the row of an instance they unloaded, one tick a round.
    private static void play(FsmHarness h, int rounds) {
        for (var round = 0; round < rounds; round++) {
            nodes(h).forEach(node -> SLICES.forEach(node::follows));
            h.drain();
            dropUnloadedRows(h);
            tick(h);
        }
    }

    private static void dropUnloadedRows(FsmHarness h) {
        for (var core : CORES) {
            for (var artifact : SLICES) {
                var key = new SliceObservedKey(core, artifact);

                h.store.get(key)
                       .filter(row -> row instanceof SliceObservedValue observed && observed.state() == SliceObservedState.UNLOADED)
                       .onPresent(_ -> h.seedRemove(key));
            }
        }

        h.drain();
    }
}
