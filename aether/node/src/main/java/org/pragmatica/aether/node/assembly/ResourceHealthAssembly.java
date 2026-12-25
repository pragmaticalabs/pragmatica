// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.assembly;

import java.time.Clock;
import java.util.concurrent.ScheduledFuture;
import java.util.function.Consumer;
import java.util.function.Supplier;

import org.pragmatica.aether.resource.ResourceHealthMonitor;
import org.pragmatica.aether.resource.SpiResourceProvider;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.utils.SharedScheduler;
import org.pragmatica.utility.warning.OperatorWarningSink;


/// The checks of the resources this node's slices have open.
///
/// The monitor is given the resource provider, a clock and the listener that raises the warnings, and nothing else of the
/// node: a shared database that dies is unhealthy on every node at once, so its health must not reach node state,
/// placement, membership or liveness. The readiness probe reads the monitor; the monitor does not know it.
public final class ResourceHealthAssembly {
    private ResourceHealthAssembly() {}

    /// What `resourceHealthTick` reads from the assembly built so far.
    public record ResourceHealthInputs(NodeId self,
                                       Option<SpiResourceProvider> spiProvider,
                                       OperatorWarningSink operatorWarnings,
                                       Consumer<Supplier<ScheduledFuture<?>>> defer) {
        public static ResourceHealthInputs resourceHealthInputs(NodeId self,
                                                                Option<SpiResourceProvider> spiProvider,
                                                                OperatorWarningSink operatorWarnings,
                                                                Consumer<Supplier<ScheduledFuture<?>>> defer) {
            return new ResourceHealthInputs(self, spiProvider, operatorWarnings, defer);
        }
    }

    /// The monitor whose deferred tick checks the resources. A node without a resource provider has none to check.
    public static Option<ResourceHealthMonitor> resourceHealthTick(ResourceHealthInputs in) {
        return in.spiProvider()
                 .map(provider -> deferTick(provider, in));
    }

    /// Stopping the node cancels the tick; a check that already runs then can still report its answer.
    private static ResourceHealthMonitor deferTick(SpiResourceProvider provider, ResourceHealthInputs in) {
        var monitor = ResourceHealthMonitor.resourceHealthMonitor(provider::provisionedResources,
                                                                  ResourceHealthWarnings.resourceHealthWarnings(in.self(),
                                                                                                                in.operatorWarnings()),
                                                                  Clock.systemUTC());

        in.defer()
          .accept(() -> SharedScheduler.scheduleAtFixedRate(monitor::tick,
                                                            ResourceHealthMonitor.CHECK_INTERVAL,
                                                            ResourceHealthMonitor.CHECK_INTERVAL));

        return monitor;
    }
}
