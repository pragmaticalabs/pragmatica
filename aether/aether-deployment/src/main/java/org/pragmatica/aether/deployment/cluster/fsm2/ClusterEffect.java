// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster.fsm2;

import java.util.List;
import java.util.Map;

import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.consensus.NodeId;


/// What a transition asks of the outside world (spec R-3.1.2). Effects are data: the pure transition returns them,
/// and the interpreter performs them. Completions come back as inputs ([ClusterInput.WriteSettled],
/// [ClusterInput.Timer]).
public sealed interface ClusterEffect {
    /// One `LeaderTransaction` (R-5.7.1): it carries the committed `LeaderValue` and the exact expected values of the
    /// mirror. The `Submit` effects of one step are the transactions of one mailbox drain; the interpreter sends them
    /// together as one `apply(List)` (R-5.7.4) and reports each one back with its own `WriteSettled`.
    record Submit(String correlationId,
                  long incarnation,
                  ClusterModel.SubmitKind kind,
                  KVCommand.LeaderTransaction<AetherKey, AetherValue> transaction) implements ClusterEffect {}

    /// Read the committed mirror and deliver it as `ClusterInput.Rebuild`, the first item of the mailbox (R-3.1.6).
    record RequestRebuild(long incarnation) implements ClusterEffect {}

    /// Append `input` to the tail of this FSM's own mailbox (the coalesced `Reconcile`, the end-of-drain `Flush`).
    record Enqueue(ClusterInput input) implements ClusterEffect {}

    /// Fire `ClusterInput.Timer(timer, incarnation)` after `delayMs` of the injected scheduler's time.
    record Schedule(TimerId timer, long incarnation, long delayMs) implements ClusterEffect {}

    /// Cancel a scheduled timer.
    record Cancel(TimerId timer) implements ClusterEffect {}

    /// Route an event to the rest of the node.
    record Route(RoutedEvent event) implements ClusterEffect {}

    /// An operator warning (spec 1.3), by code, about a subject.
    record Warn(String code, String subject, String message) implements ClusterEffect {}

    /// An audit line.
    record Audit(String action, String detail) implements ClusterEffect {}

    /// A log line for the interpreter's logger.
    record Log(String message) implements ClusterEffect {}

    /// A log line at WARN for the interpreter's logger, for an event whose warning code is catalogued INFO.
    record LogWarning(String message) implements ClusterEffect {
        static LogWarning logWarning(String message) {
            return new LogWarning(message);
        }
    }

    /// A counter increment: `aether_deployment_fsm_*` (spec 1.3, R-1.3.1).
    record Metric(String name, Map<String, String> tags, long delta) implements ClusterEffect {
        public Metric {
            tags = Map.copyOf(tags);
        }
    }

    /// A gauge: `name{tags}` is `value` now (`unknown_process_nodes`, `absent_nodes`).
    record Gauge(String name, Map<String, String> tags, long value) implements ClusterEffect {
        public Gauge {
            tags = Map.copyOf(tags);
        }
    }

    /// Ask the schema orchestrator to (re-)dispatch the migration of `datasource` (`migrateIfNeeded`, C12).
    record DispatchMigration(String datasource) implements ClusterEffect {}

    /// Lane L6b (C-L6B-1): command `node` (the life `boot`) to push its drain, at record epoch `ep` and drain sequence
    /// `drainSeq`, as projected from the committed records ([DrainCommands]). The transport stamps the GLOBAL ring epoch at
    /// issue (C-L5B-3 am.2) and sends it as a direct message; lane L7 arms that transport, so production sends none yet.
    record SendDrainCommand(NodeId node, long boot, long ep, long drainSeq) implements ClusterEffect {
        public static SendDrainCommand sendDrainCommand(NodeId node, long boot, long ep, long drainSeq) {
            return new SendDrainCommand(node, boot, ep, drainSeq);
        }
    }
}
