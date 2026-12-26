// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.ember;

import java.util.List;
import java.util.function.Supplier;

import org.pragmatica.aether.deployment.cluster.HierarchyStateWriter;
import org.pragmatica.aether.node.AetherNode;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.Causes;

/// Switches auto-heal off, or on again, through the leader's consensus-backed toggle, the way an operator retries it (#2939).
///
/// A disable is fenced on the cluster configuration it records, and on the auto-heal record it replaces, both read from the leader's own
/// applied state. On a cluster seconds old the configuration seed is still being decided and applied, so the leader refuses the toggle with
/// [HierarchyStateWriter.Refusal#CONFLICT] (observed on CI ember-shard-5, and once in 106 fresh clusters under CPU load on cloudbb-3: "Hierarchy
/// state changed before conditional commit"). The refusal is the fence doing its job; the retry reads the settled state. The same holds for
/// [HierarchyStateWriter.Refusal#INACTIVE] on a cluster seconds old: a node whose `isLeader()` is already true can hold no committed core
/// authority until its topology manager activates (#4244). That retry only helps when the supplier re-resolves the current leader on each attempt.
/// Only [HierarchyStateWriter.Refusal#CONFLICT] and [HierarchyStateWriter.Refusal#INACTIVE] are retried, both named, as is [#NO_LEADER], so a refusal added later is not retried
/// silently. Any other cause is not retried, and a refusal that outlasts the budget is reported with its cause.
final class AutoHealToggle {
    static final String DISABLED = "disabled";
    static final String ENABLED = "enabled";
    private static final long RETRY_PAUSE_MS = 50L;

    /// No node reports leadership at this attempt. Retried within the budget: leadership can settle, or move, while the cluster is young.
    static final Cause NO_LEADER = Causes.cause("no leader observed to take the auto-heal toggle");
    /// The leader has no topology manager. Not retried: that is the node's wiring, not a settling state.
    static final Cause NO_TOPOLOGY_MANAGER = Causes.cause("the leader has no cluster topology manager");

    private AutoHealToggle() {}

    /// Asks the node that is the leader at this attempt to switch auto-heal off; the caller passes this as the supplier of [#disable], so the leader is
    /// re-resolved on each attempt (#4244). With no leader or no topology manager the answer is [#NO_LEADER] or [#NO_TOPOLOGY_MANAGER], never a refusal
    /// the writer did not make.
    static Promise<Boolean> disableOnCurrentLeader(List<AetherNode> nodes, String reason) {
        return setOnCurrentLeader(nodes, false, reason);
    }

    /// The counterpart of [#disableOnCurrentLeader], for [#enable].
    static Promise<Boolean> enableOnCurrentLeader(List<AetherNode> nodes, String reason) {
        return setOnCurrentLeader(nodes, true, reason);
    }

    private static Promise<Boolean> setOnCurrentLeader(List<AetherNode> nodes, boolean enabled, String reason) {
        return nodes.stream()
                    .filter(AetherNode::isLeader)
                    .findFirst()
                    .map(node -> node.clusterTopologyManager()
                                     .fold(() -> NO_TOPOLOGY_MANAGER.<Boolean>promise(),
                                           ctm -> ctm.setAutoHealEnabled(enabled, reason)))
                    .orElseGet(() -> NO_LEADER.<Boolean>promise());
    }

    /// Calls `toggle` until it commits, or until `budgetMs` has passed while it keeps refusing with CONFLICT or INACTIVE, or finds no leader.
    ///
    /// @return [#DISABLED], or the message of the cause that ended the attempts
    static String disable(Supplier<Promise<Boolean>> toggle, TimeSpan attemptBound, long budgetMs) {
        return committed(toggle, attemptBound, budgetMs, DISABLED);
    }

    /// The counterpart of [#disable], with the same retries.
    ///
    /// @return [#ENABLED], or the message of the cause that ended the attempts
    static String enable(Supplier<Promise<Boolean>> toggle, TimeSpan attemptBound, long budgetMs) {
        return committed(toggle, attemptBound, budgetMs, ENABLED);
    }

    @SuppressWarnings("JBCT-EX-01")
    private static String committed(Supplier<Promise<Boolean>> toggle, TimeSpan attemptBound, long budgetMs, String done) {
        var deadline = System.currentTimeMillis() + budgetMs;
        var last = toggle.get().await(attemptBound);

        while (last.fold(cause -> retried(cause), _ -> false) && System.currentTimeMillis() < deadline) {
            pause();
            last = toggle.get().await(attemptBound);
        }

        return last.fold(Cause::message, _ -> done);
    }

    private static boolean retried(Cause cause) {
        return cause == HierarchyStateWriter.Refusal.CONFLICT || cause == HierarchyStateWriter.Refusal.INACTIVE || cause == NO_LEADER;
    }

    private static void pause() {
        try {
            Thread.sleep(RETRY_PAUSE_MS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError("interrupted while retrying the auto-heal toggle", e);
        }
    }
}
