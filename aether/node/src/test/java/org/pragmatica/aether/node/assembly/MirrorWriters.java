// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.assembly;

import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import org.pragmatica.aether.api.routes.NodeLifecycleRoutes;
import org.pragmatica.aether.deployment.membership.fsm.MembershipFsm;
import org.pragmatica.aether.metrics.DrainCommandRegistry;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.BootTokens;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;

/// #3413 P11a lane B (B3/B6), a COMPILE SEAM for the tests that still drive a bare `DrainCommandRegistry` (the topology-drains and
/// operator-drain-clear suites): the registry is no longer written by the assemblies, only by [DrainLedgerWriter], so each of them reaches
/// its assembly function through a writer over that registry. This writer has no ledger and no committed authority: its requests fail
/// `NotActive` and commit nothing, and its edge clears write the registry as the production ones do. The suites whose assertions were about
/// the registry-first requests are reworked in B7 onto [LedgerIssuerHarness]; until then they read red, and this class is deleted with them.
public final class MirrorWriters {
    private MirrorWriters() {}

    public static DrainLedgerWriter over(DrainCommandRegistry registry) {
        return DrainLedgerWriter.drainLedgerWriter(Option::none,
                                                   Option::none,
                                                   _ -> Promise.success(List.of()),
                                                   BootTokens.bootTokens(1L),
                                                   registry);
    }

    static TopologyDrains topologyDrains(DrainCommandRegistry registry) {
        return TopologyDrains.topologyDrains(over(registry), DrainRoster.drainRoster(Set::of, Set::of));
    }

    public static NodeLifecycleRoutes.DrainPort drainPort(DrainCommandRegistry registry, MembershipFsm fsm) {
        return DrainAssembly.drainPort(over(registry), fsm, DrainRoster.drainRoster(Set::of, Set::of));
    }

    /// The pre-ledger production sink these suites were written against: the registry first, then the FSM.
    public static void requestThroughFsm(DrainCommandRegistry registry, AtomicReference<MembershipFsm> fsmRef, NodeId target) {
        registry.requestDrain(target);
        Option.option(fsmRef.get()).onPresent(fsm -> fsm.onDrainRequested(target));
    }
}
