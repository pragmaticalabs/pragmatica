// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.assembly;

import java.time.Clock;
import java.util.concurrent.ScheduledFuture;
import java.util.function.Consumer;
import java.util.function.Supplier;

import org.pragmatica.aether.resource.ResourceHealthListener.Change;
import org.pragmatica.aether.resource.ResourceHealthMonitor;
import org.pragmatica.aether.resource.ResourceHealthStatus;
import org.pragmatica.aether.resource.SpiResourceProvider;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.SharedScheduler;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.pragmatica.lang.Unit.unit;


/// The checks of the resources this node's slices have open.
///
/// The monitor is given the resource provider and a clock and nothing else of the node: a shared database that dies is
/// unhealthy on every node at once, so its health must not reach node state, placement, membership or liveness.
public final class ResourceHealthAssembly {
    private static final Logger LOG = LoggerFactory.getLogger(ResourceHealthAssembly.class);

    private ResourceHealthAssembly() {}

    /// What `resourceHealthTick` reads from the assembly built so far.
    public record ResourceHealthInputs(Option<SpiResourceProvider> spiProvider,
                                       Consumer<Supplier<ScheduledFuture<?>>> defer) {
        public static ResourceHealthInputs resourceHealthInputs(Option<SpiResourceProvider> spiProvider,
                                                                Consumer<Supplier<ScheduledFuture<?>>> defer) {
            return new ResourceHealthInputs(spiProvider, defer);
        }
    }

    /// The deferred tick that checks the resources. A node without a resource provider has none to check.
    public static Unit resourceHealthTick(ResourceHealthInputs in) {
        in.spiProvider().onPresent(provider -> deferTick(provider, in.defer()));

        return unit();
    }

    /// Stopping the node cancels the tick; a check that already runs then can still log its answer.
    private static Unit deferTick(SpiResourceProvider provider, Consumer<Supplier<ScheduledFuture<?>>> defer) {
        var monitor = ResourceHealthMonitor.resourceHealthMonitor(provider::provisionedResources,
                                                                  ResourceHealthAssembly::logChange,
                                                                  Clock.systemUTC());

        defer.accept(() -> SharedScheduler.scheduleAtFixedRate(monitor::tick,
                                                               ResourceHealthMonitor.CHECK_INTERVAL,
                                                               ResourceHealthMonitor.CHECK_INTERVAL));

        return unit();
    }

    private static Unit logChange(Change change, ResourceHealthStatus status) {
        switch (change) {
            case UNHEALTHY -> LOG.warn("Resource {} of section {} does not answer ({} checks in a row): {}",
                                       status.type(),
                                       status.section(),
                                       ResourceHealthMonitor.FAILURES_TO_UNHEALTHY,
                                       status.cause().map(Cause::message).or("no cause"));
            case RECOVERED -> LOG.info("Resource {} of section {} answers again", status.type(), status.section());
            case RELEASED -> LOG.info("Resource {} of section {} was released while it did not answer",
                                      status.type(),
                                      status.section());
        }

        return unit();
    }
}
