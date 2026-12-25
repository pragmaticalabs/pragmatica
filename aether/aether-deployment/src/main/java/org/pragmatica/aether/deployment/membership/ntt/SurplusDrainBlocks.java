// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.membership.ntt;

import java.util.EnumMap;
import java.util.Map;
import java.util.function.Supplier;

import org.pragmatica.aether.deployment.cluster.ClusterTopologyManager;
import org.pragmatica.aether.deployment.cluster.ClusterTopologyManager.ScalingAsker;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.utility.warning.OperatorWarningCode;
import org.pragmatica.utility.warning.OperatorWarningSink;
import org.pragmatica.utility.warning.OperatorWarnings;

import org.slf4j.Logger;

import static org.pragmatica.lang.Unit.unit;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;


/// #1055: the blocked episode of the core surplus drain, shared by its two sites (the reconciler's surplus drain and the voter-excluded
/// core retirement), so an operator is told once, whichever site asks. A site answers on every pass it evaluates: the [`SurplusDrainBlock`]
/// that stops a drain it wants, or none (it wants none, the operator's auto-heal hold stops it, or the drain goes on). The episode is open
/// while either site's latest answer is a block. How long it may last has no cap; after [`#WARN_AFTER`] it raises ONE warning, and the
/// recovery is raised when a warned episode closes.
///
/// The auto-heal hold ends the episode: that hold has its own warning, and two open warnings for one undrained surplus would each
/// name a different lever.
///
/// An answer and the warning it causes are one step under this object's monitor, so two sites answering at once cannot raise the
/// warning twice or publish the recovery before the warning it closes. The sink only enqueues.
final class SurplusDrainBlocks {
    /// How long a wanted drain stays blocked before the operator is told. A chosen guess, not derived: far above one suspicion (15 s by
    /// default), far below a replacement's ceiling (10 min by default). A reading of real episode lengths would settle it.
    static final TimeSpan WARN_AFTER = timeSpan(2).minutes();

    private final Logger log;
    private final Supplier<OperatorWarningSink> sink;
    private final Map<ScalingAsker, SurplusDrainBlock> blocked = new EnumMap<>(ScalingAsker.class);
    private long sinceNanos;
    private boolean warned;

    private SurplusDrainBlocks(Logger log, Supplier<OperatorWarningSink> sink) {
        this.log = log;
        this.sink = sink;
    }

    static SurplusDrainBlocks surplusDrainBlocks(Logger log, Supplier<OperatorWarningSink> sink) {
        return new SurplusDrainBlocks(log, sink);
    }

    /// `asker`'s answer for the pass it runs at `nowNanos`.
    synchronized Unit answer(ScalingAsker asker, Option<SurplusDrainBlock> block, long nowNanos) {
        return block.fold(() -> unblocked(asker), now -> blockedNow(asker, now, nowNanos));
    }

    /// Ends the episode with the term that saw it, telling nobody: the next leader judges the surplus itself.
    synchronized Unit clear() {
        blocked.clear();
        warned = false;

        return unit();
    }

    private Unit blockedNow(ScalingAsker asker, SurplusDrainBlock block, long nowNanos) {
        if (blocked.isEmpty()) {
            sinceNanos = nowNanos;
        }

        blocked.put(asker, block);

        return warned || nowNanos - sinceNanos < WARN_AFTER.nanos()
               ? unit()
               : warn(block);
    }

    private Unit warn(SurplusDrainBlock block) {
        warned = true;

        return OperatorWarnings.raise(log,
                                      sink.get(),
                                      OperatorWarningCode.SURPLUS_DRAIN_BLOCKED,
                                      ClusterTopologyManager.coreSubject(),
                                      "A surplus core member has not been drained for more than {} s: {}. The drain follows on its own once no replacement is in flight and no core member is suspected or awaiting removal",
                                      WARN_AFTER.duration().toSeconds(),
                                      block.describe());
    }

    private Unit unblocked(ScalingAsker asker) {
        blocked.remove(asker);

        return blocked.isEmpty() && warned
               ? recover()
               : unit();
    }

    private Unit recover() {
        warned = false;

        return OperatorWarnings.raise(log,
                                      sink.get(),
                                      OperatorWarningCode.SURPLUS_DRAIN_UNBLOCKED,
                                      ClusterTopologyManager.coreSubject(),
                                      "The core surplus drain is no longer blocked by a replacement in flight or a core member in doubt");
    }
}
