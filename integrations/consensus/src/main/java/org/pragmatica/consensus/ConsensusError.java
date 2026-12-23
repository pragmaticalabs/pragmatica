/*
 *  Copyright (c) 2020-2025 Sergiy Yevtushenko.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */
package org.pragmatica.consensus;

import org.pragmatica.consensus.rabia.CommittedOutcome;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;


/// Error types for consensus operations.
public sealed interface ConsensusError extends Cause {
    record CommandBatchIsEmpty() implements ConsensusError {
        @Override
        public String message() {
            return "Command batch is empty";
        }
    }

    /// #2981 step 6: a core member that has completed its handshake runs a LOWER wire generation than this node,
    /// so joining would corrupt consensus apply on it. Upgrades are stop-the-world: stop every node, then start every node.
    record WireGenerationRefused(NodeId member, int memberGeneration, int ownGeneration) implements ConsensusError {
        @Override
        public String message() {
            return "Refusing to join: member " + member.id()
                 + " runs wire generation " + memberGeneration
                 + ", this node runs " + ownGeneration
                 + "; upgrades are stop-the-world (stop every node, then start every node)";
        }
    }

    /// #3525: a core member that has completed its handshake holds a different value of a label every core member must share
    /// than this node does (an absent label differs from a present one), so the two would run different configurations of one
    /// cluster. Raised on both sides: the member refuses this node and this node refuses the member.
    record LabelAgreementRefused(NodeId member, String label, Option<String> memberValue, Option<String> ownValue) implements ConsensusError {
        @Override
        public String message() {
            return "Refusing to start: member " + member.id()
                 + " has label '" + label
                 + "' = " + memberValue.map(value -> "'" + value + "'")
                                       .or("absent")
                 + ", this node has " + ownValue.map(value -> "'" + value + "'")
                                                .or("absent")
                 + "; every core member must run the same setting";
        }
    }

    record NodeInactive(NodeId nodeId) implements ConsensusError {
        @Override
        public String message() {
            return "Node " + nodeId.id() + " is inactive";
        }
    }

    record NodeIsObserver(NodeId nodeId) implements ConsensusError {
        @Override
        public String message() {
            return "Node " + nodeId.id() + " is in observer mode";
        }
    }

    /// A newer committed snapshot covers slots whose individual results are unavailable.
    /// The request may already have committed; callers must reconcile its outcome before retrying.
    record SnapshotOutcomeUnknown(NodeId nodeId, long nextSlot) implements ConsensusError {
        @Override
        public String message() {
            return "Node " + nodeId.id()
                 + " adopted snapshot at slot " + nextSlot
                 + "; pending request outcome is unknown, reconcile before retrying";
        }
    }

    /// #4333: the submission was committed before this answer, so it took no second slot; `outcome` says what became of it.
    /// Its per-command results are not available: they went to the attempt that was waiting when the slot was applied, or
    /// were never computed on this node. Whether it counts as success is decided by [#confirmsApplied(Cause)] only.
    record AlreadyCommitted(NodeId nodeId, String batchId, CommittedOutcome outcome) implements ConsensusError {
        @Override
        public String message() {
            return "Node " + nodeId.id() + " reports batch " + batchId + " as already committed, outcome " + outcome;
        }
    }

    /// #4333: this node type cannot submit under a caller-chosen submission id. Submitting under a new id instead would
    /// let a retry apply its commands twice, so the submission is refused.
    record SubmissionIdUnsupported(String nodeType) implements ConsensusError {
        @Override
        public String message() {
            return nodeType + " does not accept a submission id; nothing was submitted";
        }
    }

    /// Whether `cause` states that the submission's commands were applied: only [AlreadyCommitted] with
    /// [CommittedOutcome#APPLIED]. An unknown outcome does not.
    static boolean confirmsApplied(Cause cause) {
        return cause instanceof AlreadyCommitted committed && committed.outcome() == CommittedOutcome.APPLIED;
    }

    /// #2045, #4333: the request was committed, but the outcome recorded for it is one this node cannot name
    /// ([CommittedOutcome#UNKNOWN]). Callers must reconcile before retrying.
    record CommittedOutcomeUnknown(NodeId nodeId, String batchId) implements ConsensusError {
        @Override
        public String message() {
            return "Node " + nodeId.id()
                 + " learned that batch " + batchId
                 + " was committed with an outcome it cannot name; request outcome is unknown, reconcile before retrying";
        }
    }

    record SnapshotFailed(String reason) implements ConsensusError {
        @Override
        public String message() {
            return "Snapshot failed: " + reason;
        }
    }

    record RestoreFailed(String reason) implements ConsensusError {
        @Override
        public String message() {
            return "Restore failed: " + reason;
        }
    }

    record BackpressureExceeded(int pending, int limit) implements ConsensusError {
        @Override
        public String message() {
            return "Backpressure exceeded: " + pending + " pending batches (limit: " + limit + ")";
        }
    }

    /// Returned when [org.pragmatica.consensus.rabia.RabiaEngine#apply] is invoked while
    /// the engine is in `Paused` state (quorum currently unavailable). The engine retains
    /// all in-memory state and will resume automatically once quorum returns; callers may
    /// retry the submission then.
    record QuorumPaused(NodeId nodeId) implements ConsensusError {
        @Override
        public String message() {
            return "Node " + nodeId.id() + " is paused: quorum unavailable";
        }
    }

    /// Returned when [org.pragmatica.consensus.rabia.RabiaEngine#apply] does not receive a
    /// consensus answer for its submitted batch within the configured
    /// `ProtocolConfig.applyTimeout`. Replaces the generic `CoreError.Timeout` produced by
    /// `Promise.timeout` with a domain-specific cause so callers (e.g. the deploy pipeline)
    /// can distinguish a consensus stall from other timeouts.
    record ApplyTimeout(long timeoutMillis) implements ConsensusError {
        @Override
        public String message() {
            return "Consensus apply timed out after " + timeoutMillis + "ms";
        }
    }
}
