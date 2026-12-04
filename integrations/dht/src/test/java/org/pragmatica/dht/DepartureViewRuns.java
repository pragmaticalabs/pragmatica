// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.dht;

import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.drain.AcceptId;
import org.pragmatica.consensus.drain.DrainEnd;
import org.pragmatica.consensus.drain.DrainView;
import org.pragmatica.consensus.drain.DrainViewHolder;
import org.pragmatica.consensus.drain.DrainViewSource;
import org.pragmatica.consensus.drain.EndCause;
import org.pragmatica.consensus.drain.OpenDrain;
import org.pragmatica.consensus.drain.Origin;
import org.pragmatica.consensus.net.BootTokens;
import org.pragmatica.dht.DHTRebalancerTest.EventRecorder;
import org.pragmatica.dht.DHTRebalancerTest.ScriptedNetwork;
import org.pragmatica.dht.DepartureDirectRuns.Direct;
import org.pragmatica.lang.Option;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// #3413 P12b lane A: the direct-run fixture of the view-fed push (r3:177, :193-217), and the builders of the ledger views the
/// reds offer. The run is built through the `departurePushRun` overload that takes a [DrainViewSource]; that overload does not exist
/// at the base, so [#direct] fails with the message that tells lane B what to add. Lane B may replace the reflective lookup by a
/// direct call; every constructor argument is supplied by TYPE, so a new parameter type of the overload fails with its name.
final class DepartureViewRuns {
    private static final String FACTORY = "departurePushRun";

    private DepartureViewRuns() {}

    /// True iff `DeparturePushRun` declares a `departurePushRun` overload with a [DrainViewSource] parameter.
    static boolean factoryTakesAView() {
        return viewFactory().isPresent();
    }

    /// As [DepartureDirectRuns#direct], over the held `view`; `tokens` answers `BootTokens.tokenOf` for `plannedGone`. `beforeRun`
    /// sees the built run before it starts (it is where a test subscribes the holder to the run).
    static Direct direct(DHTNode node,
                         ScriptedNetwork network,
                         long windowMs,
                         long resendMs,
                         DrainViewSource view,
                         BootTokens tokens,
                         AtomicReference<DeparturePushRun> handle,
                         Consumer<DeparturePushRun> beforeRun) {
        var registry = new ConcurrentHashMap<String, DeparturePushRun.Page>();
        var tuning = new DeparturePushTuning(timeSpan(resendMs).millis(),
                                             timeSpan(4 * resendMs).millis(),
                                             DeparturePushTuning.DEFAULT.reportAfter(),
                                             timeSpan(200).millis());
        var t0 = System.nanoTime();
        var window = DepartureWindow.departureWindow(t0 + timeSpan(windowMs).millis().nanos() + tuning.eventDeliveryWait().nanos(),
                                                     () -> false);
        var supplies = Map.<Class<?>, Object>of(DHTNode.class, node,
                                                DHTNetwork.class, network,
                                                ConcurrentHashMap.class, registry,
                                                int.class, 1,
                                                long.class, t0,
                                                DepartureWindow.class, window,
                                                DeparturePushTuning.class, tuning,
                                                DeparturePushObserver.class, new EventRecorder(() -> {}),
                                                DrainViewSource.class, view,
                                                BootTokens.class, tokens);
        var run = build(supplies);

        handle.set(run);
        beforeRun.accept(run);
        network.ackVia(ack -> Option.option(registry.get(ack.requestId())).onPresent(page -> page.onAck(ack)));
        network.viewChangeVia(run::onViewChange);

        return new Direct(run, run.run().await().unwrap());
    }

    private static DeparturePushRun build(Map<Class<?>, Object> supplies) {
        var factory = viewFactory().orElseThrow(() -> new AssertionError(
            "P12b lane B: DeparturePushRun has no departurePushRun overload taking a DrainViewSource (r3:201-206, r2:186 sites 4-7);"
            + " add it, then this fixture builds the run through it"));
        var arguments = Arrays.stream(factory.getParameters()).map(parameter -> supply(parameter, supplies)).toArray();

        try {
            factory.setAccessible(true);

            return (DeparturePushRun) factory.invoke(null, arguments);
        } catch (InvocationTargetException e) {
            throw new AssertionError("departurePushRun failed", e.getCause());
        } catch (IllegalAccessException e) {
            throw new AssertionError("departurePushRun is not reachable from the fixture", e);
        }
    }

    private static Object supply(Parameter parameter, Map<Class<?>, Object> supplies) {
        var value = supplies.get(parameter.getType());

        if (value == null) {
            throw new AssertionError("P12b lane B: the fixture supplies no argument of type " + parameter.getType().getName()
                                     + " (parameter " + parameter.getName() + " of departurePushRun); add it to DepartureViewRuns.direct");
        }

        return value;
    }

    private static Optional<Method> viewFactory() {
        return Arrays.stream(DeparturePushRun.class.getDeclaredMethods())
                     .filter(method -> method.getName().equals(FACTORY))
                     .filter(method -> Arrays.asList(method.getParameterTypes()).contains(DrainViewSource.class))
                     .findFirst();
    }

    /// A holder already holding `view`.
    static DrainViewHolder holding(DrainView view) {
        var holder = DrainViewHolder.drainViewHolder();

        holder.offer(view);

        return holder;
    }

    /// A queue entry of `target`; started iff it is the head the drain authorized.
    static OpenDrain entry(NodeId target, boolean started) {
        return OpenDrain.openDrain(target, acceptId(target), 0L, Origin.OPERATOR, started, Option.none(), 0L);
    }

    /// A COMPLETED end of `target` carrying the process `token` it ended under.
    static DrainEnd completed(NodeId target, long token) {
        return DrainEnd.drainEnd(target, acceptId(target), token, EndCause.COMPLETED, true, 0L);
    }

    static DrainView view(long revision, List<OpenDrain> queue, List<DrainEnd> ends) {
        return DrainView.drainView(revision, queue, ends);
    }

    /// Tokens as the node's registry holds them: `peer` was admitted under `token`.
    static BootTokens tokens(NodeId peer, long token) {
        var tokens = BootTokens.bootTokens(1L);

        tokens.admit(peer, token);

        return tokens;
    }

    private static AcceptId acceptId(NodeId target) {
        return AcceptId.acceptId(UUID.nameUUIDFromBytes(target.id().getBytes()));
    }
}
