// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.assembly;

import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import org.pragmatica.aether.deployment.membership.fsm.MembershipFsm;
import org.pragmatica.aether.metrics.DrainCommandRegistry;
import org.pragmatica.aether.metrics.DrainId;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DrainLedger;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.BootTokens;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.serialization.Deserializer;
import org.pragmatica.serialization.Serializer;

import io.netty.buffer.ByteBuf;

/// #3413 P11a lane B (B3/B6), a COMPILE SEAM for the tests that still drive a bare `DrainCommandRegistry` (the operator-drain-clear suites):
/// the registry is no longer written by the assemblies, only by [DrainLedgerWriter], so each of them reaches its assembly function through a
/// writer over that registry. This writer has no ledger and no committed authority: its requests fail `NotActive` and commit nothing, and its
/// edge clears write the registry as the production ones do. The topology-drains, call-site and drain-port suites are reworked (B7) onto
/// [LedgerIssuerHarness]; the suites that remain here assert only the edge clears, and this class is deleted with them.
public final class MirrorWriters {
    private MirrorWriters() {}

    public static DrainLedgerWriter over(DrainCommandRegistry registry) {
        return over(registry, Option::none, Option::none);
    }

    /// The same seam over a ledger the test holds: the edge clears project the registry from it (#3980 D1, INV-P), so a test of an edge needs the
    /// head the registry is meant to pin, and the membership state machine whose Dead state it is judged against.
    public static DrainLedgerWriter over(DrainCommandRegistry registry,
                                         Supplier<Option<DrainLedger>> ledger,
                                         Supplier<Option<MembershipFsm>> membership) {
        return DrainLedgerWriter.drainLedgerWriter(ledger,
                                                   Option::none,
                                                   _ -> Promise.success(List.of()),
                                                   BootTokens.bootTokens(1L),
                                                   registry,
                                                   membership);
    }

    /// A roster over no voters, no membership state machine, an empty store and no slice rows: the budget is empty and the floor is none.
    static DrainRoster emptyRoster() {
        return DrainRoster.drainRoster(Set::of, Option::none, emptyStore(), Option::none);
    }

    private static KVStore<AetherKey, AetherValue> emptyStore() {
        return new KVStore<>(MessageRouter.mutable(),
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
    }

    static TopologyDrains topologyDrains(DrainCommandRegistry registry) {
        return TopologyDrains.topologyDrains(over(registry), emptyRoster());
    }

    /// The registry holding the operator's pin of `target` at the life the registry's subject reads for it: the one writer of pins (`projectExactly`),
    /// fed the head a ledger over `target` would project. The pin's id is returned.
    public static DrainId pinned(DrainCommandRegistry registry, NodeId target) {
        return pinned(registry, target, 1L);
    }

    /// As [#pinned(DrainCommandRegistry, NodeId)], with the `processToken` the ledger entry carries (the one source of a pin's token).
    public static DrainId pinned(DrainCommandRegistry registry, NodeId target, long processToken) {
        registry.projectExactly(Option.some(DrainCommandRegistry.Head.head(target,
                                                                           DrainCommandRegistry.Requester.OPERATOR,
                                                                           registry.incarnationOf(target),
                                                                           processToken)), 1L);
        return registry.pinOf(target).unwrap().id();
    }

    /// The pre-ledger production sink these suites were written against: the registry first, then the FSM.
    public static void requestThroughFsm(DrainCommandRegistry registry, AtomicReference<MembershipFsm> fsmRef, NodeId target) {
        pinned(registry, target);
        Option.option(fsmRef.get()).onPresent(fsm -> fsm.onDrainRequested(target));
    }
}
