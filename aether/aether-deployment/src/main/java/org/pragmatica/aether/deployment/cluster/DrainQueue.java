// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster;

import java.util.Set;
import java.util.function.Consumer;

import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.drain.AcceptId;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.io.TimeSpan;


/// The wait of an accepted drain for its command (#4457). One departure runs at a time, so an accepted drain may wait behind others: the node is told to
/// drain only when its entry is the head of the queue. No time may run against a drain before that, so the manager counts its grace from
/// [WaitEnd#COMMANDED].
public interface DrainQueue {
    /// How the wait of one attempt ended.
    enum WaitEnd {
        /// The entry is the head and its node is being told to drain.
        COMMANDED,
        /// The node's life ended while the entry waited: it is never commanded.
        TARGET_GONE,
        /// The entry left the queue without a command and its node lives: the drain was cancelled.
        WITHDRAWN
    }

    /// Registers `ended` for the attempt `attempt`: it is called once, at the end of the wait. The manager registers under its monitor and BEFORE the
    /// drain is submitted, so no end is missed, and the call may come under a membership guard, so `ended` takes no monitor. A second registration of
    /// the attempt replaces the first.
    @Contract
    void awaitCommand(NodeId target, AcceptId attempt, Consumer<WaitEnd> ended);

    /// The least time after a command in which the commanded node may still be draining: its drain grace plus a margin for the command to reach it.
    TimeSpan drainWindow();

    /// The nodes with a drain asked for and not yet ended, the commanded one and every one that waits behind it. A node whose drain only waits is
    /// an ordinary member for everybody else, so whoever counts the nodes that stay subtracts these. A drain whose request the ledger has not answered
    /// yet is among them.
    Set<NodeId> targets();

    /// The queue of a sink that has none: a drain is commanded as soon as it is requested.
    static DrainQueue unqueued() {
        return new DrainQueue() {
            @Contract
            @Override
            public void awaitCommand(NodeId target, AcceptId attempt, Consumer<WaitEnd> ended) {
                ended.accept(WaitEnd.COMMANDED);
            }

            @Override
            public TimeSpan drainWindow() {
                return TimeSpan.timeSpan(0).nanos();
            }

            @Override
            public Set<NodeId> targets() {
                return Set.of();
            }
        };
    }
}
