// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.assembly;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ScheduledFuture;
import java.util.function.Supplier;

import org.pragmatica.aether.node.AssemblySource;
import org.pragmatica.aether.node.assembly.ResourceHealthAssembly.ResourceHealthInputs;
import org.pragmatica.aether.resource.SpiResourceProvider;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.utils.Causes;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;


/// #3943: the node checks its open resources, those of the slices' own class loaders included. The two calls sit in the
/// node assembly, which no unit test can construct, so they are pinned by its source ([AssemblySource]).
class ResourceHealthAssemblyTest {
    private final List<Supplier<ScheduledFuture<?>>> deferred = new ArrayList<>();

    @Test
    void resourceHealthTick_defersOneTick_whenProviderPresent() {
        var provider = SpiResourceProvider.spiResourceProvider(List.of(),
                                                               (section, _) -> Causes.cause(section).result());

        ResourceHealthAssembly.resourceHealthTick(ResourceHealthInputs.resourceHealthInputs(Option.some(provider),
                                                                                            deferred::add));
        assertThat(deferred).hasSize(1);
    }

    @Test
    void resourceHealthTick_defersNothing_whenNoProvider() {
        ResourceHealthAssembly.resourceHealthTick(ResourceHealthInputs.resourceHealthInputs(Option.none(), deferred::add));
        assertThat(deferred).isEmpty();
    }

    /// A deferred task starts with the node and is cancelled first when the node stops.
    @Test
    void assembly_defersTheTick_toThePeriodicTasks() {
        assertThat(AssemblySource.stripped()).containsOnlyOnce("ResourceHealthAssembly.resourceHealthTick(ResourceHealthInputs.resourceHealthInputs(resourceProviderSetup.spiProvider(),periodicTasks::defer));");
    }

    /// Without the third argument the resources a slice's own loader provides are open but never listed.
    @Test
    void assembly_listsTheResources_ofSliceScopedProviders() {
        assertThat(AssemblySource.stripped()).containsOnlyOnce("SliceScopedResourceProvider.sliceScopedResourceProvider(sliceClassLoader,resourceProviderSetup.facade(),resourceProviderSetup.spiProvider())");
    }
}
