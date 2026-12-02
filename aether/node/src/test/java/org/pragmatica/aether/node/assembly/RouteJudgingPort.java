// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.assembly;

import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Supplier;

import org.pragmatica.aether.api.routes.NodeLifecycleRoutes.DrainPort;
import org.pragmatica.aether.deployment.membership.fsm.MembershipFsm;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DrainLedger;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.Floor;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.Input;
import org.pragmatica.aether.slice.kvstore.SliceRowSource;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.drain.AcceptId;
import org.pragmatica.consensus.drain.OpenDrain;
import org.pragmatica.consensus.drain.Origin;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;

/// Test-only seam (#3413 P11a B7): a drain port that JUDGES, for the route tests whose subject is what the route does with the writer's
/// answer (the notices, the refusal's text and status, the `force` parameter, the replacement's skip of a drain under way). Since B5 the
/// route no longer judges the budget, the role or the slice floor: the ledger's admission does, so a port that accepts everything cannot
/// stand in for it.
///
/// The judgment is [DrainLedgerTransitions#apply], the one pure function every replica applies, over the open entries (the delegate's
/// pending targets ARE the ledger's queue here) with an ACCEPT built by the production [DrainRoster] (the budget, the role and the floor as
/// the leader reads them). An admitted request is then handed to the delegate port, a refused one never reaches it. What this does NOT stand
/// in for is the writer's commit round trip, the fence and the leadership checks: those are pinned by the writer's own tests. The monitor
/// stands in for the writer's serial commit, so two requests never judge one snapshot (#1720).
public final class RouteJudgingPort {
    private static final long TOKEN = 1L;

    private final DrainRoster roster;
    private final DrainPort delegate;

    private RouteJudgingPort(DrainRoster roster, DrainPort delegate) {
        this.roster = roster;
        this.delegate = delegate;
    }

    /// The port over the test's fixture: the installed voters, the membership state machine, the slice rows in `kvStore`, the targets with
    /// an open entry (`queue`) and the record of an admitted request (`admitted`).
    public static DrainPort over(Supplier<Set<NodeId>> voters,
                                 Supplier<MembershipFsm> fsm,
                                 KVStore<AetherKey, AetherValue> kvStore,
                                 Supplier<Set<NodeId>> queue,
                                 Consumer<NodeId> admitted) {
        return before(DrainPort.registry(target -> recorded(admitted, target), queue), voters, fsm, kvStore);
    }

    /// The same judgment in front of `delegate` (a port a test scripts): its pending targets are the open entries, and it takes the
    /// requests the judgment admits.
    public static DrainPort before(DrainPort delegate,
                                   Supplier<Set<NodeId>> voters,
                                   Supplier<MembershipFsm> fsm,
                                   KVStore<AetherKey, AetherValue> kvStore) {
        var roster = DrainRoster.drainRoster(voters, () -> Option.some(fsm.get()), kvStore, () -> Option.some(SliceRowSource.legacy()));
        var port = new RouteJudgingPort(roster, delegate);

        return DrainPort.registry(target -> port.judged(target, false),
                                  target -> port.judged(target, true),
                                  delegate::pending,
                                  delegate::inFlight);
    }

    private static Promise<Unit> recorded(Consumer<NodeId> admitted, NodeId target) {
        admitted.accept(target);

        return Promise.unitPromise();
    }

    private synchronized Promise<Unit> judged(NodeId target, boolean forced) {
        return DrainLedgerTransitions.apply(Option.some(openEntries()), acceptOf(target, forced))
                                     .fold(cause -> cause.<Unit>promise(),
                                           _ -> forced
                                                ? delegate.requestForced(target)
                                                : delegate.request(target));
    }

    private Input.Accept acceptOf(NodeId target, boolean forced) {
        return Input.Accept.accept(target,
                                   TOKEN,
                                   Origin.OPERATOR,
                                   AcceptId.acceptId(UUID.randomUUID()),
                                   roster.roleOf(target),
                                   roster.budget(),
                                   forced
                                   ? Floor.none()
                                   : roster.floorFor(target), 0L);
    }

    private DrainLedger openEntries() {
        return DrainLedger.drainLedger(delegate.pending()
                                               .stream()
                                               .map(RouteJudgingPort::unstarted)
                                               .toList(),
                                       List.of());
    }

    private static OpenDrain unstarted(NodeId target) {
        return OpenDrain.openDrain(target,
                                   AcceptId.acceptId(UUID.randomUUID()),
                                   TOKEN,
                                   Origin.OPERATOR,
                                   false,
                                   Option.none(), 0L);
    }
}
