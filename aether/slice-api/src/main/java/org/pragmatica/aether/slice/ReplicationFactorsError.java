// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice;

import org.pragmatica.lang.Cause;


/// #1564: why a replication policy was refused. One type for streams, durable topics and durable entities, so
/// every kind reports the same refusal the same way.
public sealed interface ReplicationFactorsError extends Cause {
    record FactorBelowOne(int replicationFactor) implements ReplicationFactorsError {
        @Override
        public String message() {
            return "replication_factor = " + replicationFactor + " is invalid: must be at least 1";
        }
    }

    record ConfirmationOutOfRange(int replicationFactor, int confirmationFactor) implements ReplicationFactorsError {
        @Override
        public String message() {
            return "confirmation_factor = " + confirmationFactor
                 + " is invalid for replication_factor = " + replicationFactor
                 + ": 1 <= confirmation_factor <= replication_factor must hold";
        }
    }

    /// An RF below 3 that the resource did not declare itself (it came from a default). Only an explicit
    /// declaration may go below 3 (owner ruling, know 267792392).
    record ImplicitFactorBelowThree(int replicationFactor) implements ReplicationFactorsError {
        @Override
        public String message() {
            return "replication_factor = " + replicationFactor
                 + " comes from a default; a factor below 3 must be declared explicitly on the resource";
        }
    }

    record ExceedsCoreCount(int replicationFactor, int desiredCoreCount) implements ReplicationFactorsError {
        @Override
        public String message() {
            return "replication_factor = " + replicationFactor
                 + " exceeds the cluster's desired core count of " + desiredCoreCount;
        }
    }

    record ChangedOnLiveResource(String resource, ReplicationFactors committed, ReplicationFactors declared) implements ReplicationFactorsError {
        @Override
        public String message() {
            return resource
                 + " is committed with " + committed
                 + " and the declaration now resolves to " + declared
                 + "; the replication policy of a live resource is not changed in place: destroy the stream and create it again";
        }
    }

    /// A declared value that is not a whole number (the key named).
    record NotAnInteger(String key, String value) implements ReplicationFactorsError {
        @Override
        public String message() {
            return key + " = '" + value + "' is not an integer";
        }
    }
}
