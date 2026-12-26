// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster;

import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.utils.Causes;


/// Raises an unconfirmed termination the way the topology manager does it: the last retry of the node's reap failed. It is in the manager's package because
/// that step of the reap chain is package-private.
public interface ReapGivenUp {
    static void reapGivenUp(ClusterTopologyManager manager, NodeId node, String cause) {
        var ctm = (ClusterTopologyManagerRecord) manager;
        var epoch = ctm.tenure().current();

        ctm.attemptFailed(node,
                          epoch,
                          ctm.gate().decide(node, Option.none()),
                          ctm.marks().asked(node, epoch, held -> held).attempt(),
                          0,
                          Causes.cause(cause));
    }
}
