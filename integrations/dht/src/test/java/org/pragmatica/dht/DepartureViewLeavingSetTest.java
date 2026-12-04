// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.dht;

import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.drain.DrainViewHolder;
import org.pragmatica.consensus.drain.DrainViewSource;
import org.pragmatica.consensus.net.BootTokens;
import org.pragmatica.dht.DHTRebalancerTest.Reply;
import org.pragmatica.dht.DHTRebalancerTest.ScriptedNetwork;

import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.dht.DHTNode.dhtNode;
import static org.pragmatica.dht.DHTRebalancerTest.LOCAL;
import static org.pragmatica.dht.DHTRebalancerTest.PEER_A;
import static org.pragmatica.dht.DHTRebalancerTest.PEER_B;
import static org.pragmatica.dht.DHTRebalancerTest.PEER_C;
import static org.pragmatica.dht.DHTRebalancerTest.value;
import static org.pragmatica.dht.DepartureDirectRuns.direct;
import static org.pragmatica.dht.DepartureDirectRuns.fiveNodeRing;
import static org.pragmatica.dht.DepartureDirectRuns.soleKey;
import static org.pragmatica.dht.DepartureViewRuns.completed;
import static org.pragmatica.dht.DepartureViewRuns.entry;
import static org.pragmatica.dht.DepartureViewRuns.holding;
import static org.pragmatica.dht.DepartureViewRuns.tokens;
import static org.pragmatica.dht.DepartureViewRuns.view;
import static org.pragmatica.dht.storage.MemoryStorageEngine.memoryStorageEngine;

/// #3413 P12b lane A, the push's departing set (r3:177, r2:188 site 7): `L = {self} + {view head} + {N : plannedGone(N)}`, QUEUED
/// entries never in it. L is observed where the receiver reads it, the `leaving` field of the pages on the wire (DeparturePushRun:907).
///
/// The pairs (owner rule: a red that cannot pass yet is an ENABLED tripwire asserting today's behaviour, its message saying what to
/// enable, beside the `@Disabled` real assertion): the tripwire is [#today_leavingIsSelfPlusTheSuppliedDrainSet_andNoRunTakesAView];
/// lane B enables the three real tests, deletes the tripwire and moves [DepartureDirectRuns#direct] to the view-fed overload.
class DepartureViewLeavingSetTest {
    private static final DHTConfig RF1 = new DHTConfig(1, 1, 1, DHTConfig.DEFAULT_TIMEOUT);
    private static final long TOKEN = 7L;
    private static final long OTHER_TOKEN = 9L;

    /// TRIPWIRE for R1-R3: today L is self plus whatever the supplier names, the run takes no view, and a QUEUED node the ping names
    /// is in it. When this goes red, `DeparturePushRun.departurePushRun` has gained its `DrainViewSource` overload: enable
    /// `leavingSet_isSelfPlusHeadPlusPlannedGone`, `leavingSet_neverHoldsAQueuedEntry` and
    /// `leavingSet_leavesOutAPlannedGoneNodeWhoseTokenIsKnownDifferent`, then delete this test.
    @Test
    @Timeout(20)
    void today_leavingIsSelfPlusTheSuppliedDrainSet_andNoRunTakesAView() {
        var ring = fiveNodeRing();
        var node = dhtNode(LOCAL, memoryStorageEngine(), ring, RF1);

        node.putLocal(soleKey(ring, "lv-today"), value("payload")).await();
        var network = ScriptedNetwork.scripted((_, _) -> Reply.ACK);

        direct(node, network, 600, 100, () -> Set.of(PEER_B), new AtomicReference<>());

        assertThat(DepartureViewRuns.factoryTakesAView()).as("lane B adds the view-fed departurePushRun: enable R1-R3").isFalse();
        assertThat(network.sends()).isNotEmpty()
                                   .allSatisfy(sent -> assertThat(sent.response().leaving()).containsExactlyInAnyOrder(LOCAL, PEER_B));
    }

    /// CONTROL for R1-R3 (enabled): the ledger views the reds build read the way they are meant to: a COMPLETED end whose token
    /// equals the admitted one is plannedGone, one whose token differs is not, and a queued entry is neither.
    @Test
    void theFixtureViews_readAsPlannedGoneForAnEqualToken_andNotForADifferentOne() {
        var ledger = view(0, List.of(entry(LOCAL, true), entry(PEER_B, false)), List.of(completed(PEER_A, TOKEN)));

        assertThat(ledger.plannedGone(PEER_A, tokens(PEER_A, TOKEN).tokenOf(PEER_A))).isTrue();
        assertThat(ledger.plannedGone(PEER_A, tokens(PEER_A, OTHER_TOKEN).tokenOf(PEER_A))).isFalse();
        assertThat(ledger.plannedGone(PEER_B, 0L)).as("a queued entry is not an end").isFalse();
    }

    /// R1, r3:177: the head and every plannedGone node join self; nothing else does.
    @Disabled("P12b lane B: enable once DeparturePushRun takes a DrainViewSource (r3:177)")
    @Test
    @Timeout(20)
    void leavingSet_isSelfPlusHeadPlusPlannedGone() {
        var ledger = view(0, List.of(entry(PEER_C, true), entry(LOCAL, false)), List.of(completed(PEER_A, TOKEN)));

        assertThat(leavingOnTheWire(holding(ledger), tokens(PEER_A, TOKEN))).containsExactlyInAnyOrder(LOCAL, PEER_C, PEER_A);
    }

    /// R2, r3:177 "QUEUED entries are never in L": self is the head, two entries wait behind it.
    @Disabled("P12b lane B: enable once DeparturePushRun takes a DrainViewSource (r3:177)")
    @Test
    @Timeout(20)
    void leavingSet_neverHoldsAQueuedEntry() {
        var ledger = view(0, List.of(entry(LOCAL, true), entry(PEER_B, false), entry(PEER_C, false)), List.of());

        assertThat(leavingOnTheWire(holding(ledger), tokens(PEER_A, TOKEN))).containsExactly(LOCAL);
    }

    /// R3, r3:177 `plannedGone(N)`: a COMPLETED end whose token is KNOWN_DIFFERENT from the one now admitted for N is the end of an
    /// earlier process; N is a live restart, so it is not in L.
    @Disabled("P12b lane B: enable once DeparturePushRun takes a DrainViewSource (r3:177)")
    @Test
    @Timeout(20)
    void leavingSet_leavesOutAPlannedGoneNodeWhoseTokenIsKnownDifferent() {
        var ledger = view(0, List.of(entry(LOCAL, true)), List.of(completed(PEER_A, TOKEN)));

        assertThat(leavingOnTheWire(holding(ledger), tokens(PEER_A, OTHER_TOKEN))).containsExactly(LOCAL);
    }

    /// The `leaving` field of the first page a view-fed run sends: L as the receiver reads it.
    private static List<NodeId> leavingOnTheWire(DrainViewHolder holder, BootTokens tokens) {
        var ring = fiveNodeRing();
        var node = dhtNode(LOCAL, memoryStorageEngine(), ring, RF1);

        node.putLocal(soleKey(ring, "lv-view"), value("payload")).await();
        var network = ScriptedNetwork.scripted((_, _) -> Reply.ACK);

        DepartureViewRuns.direct(node, network, 600, 100, (DrainViewSource) holder, tokens, new AtomicReference<>(), _ -> {});

        return network.sends().getFirst().response().leaving();
    }
}
