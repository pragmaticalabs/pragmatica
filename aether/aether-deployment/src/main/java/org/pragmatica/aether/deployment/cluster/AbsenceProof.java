// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster;

import java.util.List;

import org.pragmatica.aether.environment.EnvironmentError;
import org.pragmatica.aether.environment.InstanceInfo;
import org.pragmatica.aether.environment.InstanceStatus;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;


/// The provider's evidence that a node's recorded machine is gone (#2146): no instance carries the node's label AND the read of the recorded
/// instance id answered not found or terminated. The release of an OBSERVED reservation takes this type, so no other answer can release one.
///
/// A class in a file of its own, not a record or a nested type: a record's constructor is as visible as the record, and an enclosing class can
/// call a nested type's private constructor. [#absenceProof] is the only way to get one.
final class AbsenceProof {
    private final NodeId node;
    private final String instanceId;

    private AbsenceProof(NodeId node, String instanceId) {
        this.node = node;
        this.instanceId = instanceId;
    }

    /// `listing` is what the node's label lists, `read` the provider's answer for `instanceId`. A failed read is no evidence, whatever failed.
    static Option<AbsenceProof> absenceProof(NodeId node,
                                             String instanceId,
                                             List<InstanceInfo> listing,
                                             Result<InstanceInfo> read) {
        return listing.isEmpty() && isGone(read)
               ? Option.some(new AbsenceProof(node, instanceId))
               : Option.none();
    }

    private static boolean isGone(Result<InstanceInfo> read) {
        return read.fold(EnvironmentError.InstanceNotFound.class::isInstance,
                         instance -> instance.status() instanceof InstanceStatus.Terminated);
    }

    NodeId node() {
        return node;
    }

    String instanceId() {
        return instanceId;
    }
}
