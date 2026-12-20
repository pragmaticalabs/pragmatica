// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.resource;

import org.pragmatica.lang.Cause;
import org.pragmatica.lang.parse.TimeSpan;


/// Typed failures of topic-declaration parsing (durable-pubsub-spec §3).
///
/// Every rejection names the offending declaration and the fix, because these surface at deploy
/// time to an operator who did not write the slice: a bare "invalid config" would send them into
/// the slice source, the spec pointer keeps the round-trip to one edit.
public sealed interface TopicConfigError extends Cause {
    record MissingTopicName() implements TopicConfigError {
        @Override
        public String message() {
            return "Topic declaration has no topic_name (or it is blank)";
        }
    }

    record InvalidPartitions(int partitions) implements TopicConfigError {
        @Override
        public String message() {
            return "partitions must be >= 1, got " + partitions;
        }
    }

    /// The topic's `replication_factor`/`confirmation_factor` refused (#1564); `cause` is the typed
    /// [org.pragmatica.aether.slice.ReplicationFactorsError].
    record ReplicationRefused(Cause cause) implements TopicConfigError {
        @Override
        public String message() {
            return "durable topic replication refused: " + cause.message();
        }

        @Override
        public String clientMessage() {
            return "durable topic replication refused: " + cause.clientMessage();
        }
    }

    /// The node supplied no [org.pragmatica.aether.slice.ReplicationContext.Source], so a durable topic's factors
    /// cannot be resolved against the committed cluster defaults. Refused rather than resolved against a guess (#1564).
    record ReplicationContextUnavailable(String topicName) implements TopicConfigError {
        @Override
        public String message() {
            return "durable topic '" + topicName
                 + "' cannot resolve its replication factors: the node supplies no replication context";
        }
    }

    /// Stream knobs on an ephemeral topic are inert — nothing reads them, so accepting them would
    /// promise durability the runtime does not provide (the config-honesty stance of #576: reject
    /// loudly instead of silently ignoring).
    record InertEphemeralKeys(String declaredKeys) implements TopicConfigError {
        @Override
        public String message() {
            return "ephemeral topic declares stream keys that have no effect: " + declaredKeys
                 + "; either declare durability = \"durable\" or remove them (durable-pubsub-spec §3)";
        }
    }

    /// The topic's stream holds retention in whole milliseconds and refuses a bound below 1 (#1549).
    record RetentionBelowOneMillisecond(TimeSpan retention) implements TopicConfigError {
        @Override
        public String message() {
            return "durable topic retention must be at least 1ms, got '" + retention
                 + "'; declare a longer retention (durable-pubsub-spec §3)";
        }
    }

    static TopicConfigError missingTopicName() {
        return new MissingTopicName();
    }

    static TopicConfigError invalidPartitions(int partitions) {
        return new InvalidPartitions(partitions);
    }

    static TopicConfigError replicationRefused(Cause cause) {
        return new ReplicationRefused(cause);
    }

    static TopicConfigError retentionBelowOneMillisecond(TimeSpan retention) {
        return new RetentionBelowOneMillisecond(retention);
    }

    static TopicConfigError inertEphemeralKeys(String declaredKeys) {
        return new InertEphemeralKeys(declaredKeys);
    }
}
