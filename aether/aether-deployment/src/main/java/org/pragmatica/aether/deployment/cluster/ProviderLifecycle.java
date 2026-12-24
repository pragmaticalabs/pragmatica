// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster;

import java.util.List;

import org.pragmatica.aether.environment.InstanceId;
import org.pragmatica.aether.environment.InstanceInfo;
import org.pragmatica.aether.environment.SourceName;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;


/// The provider port of the capacity boundary (#4284, design-4226 2.1): terminate split into a lookup and a call that does no lookup, so the
/// capacity boundary resolves the instance before the gate's critical section and asks the provider inside it. Both verbs route through the
/// source bound at the reservation (`registry.resolve(source, expectedBinding)`), so a source rebound since is refused at the provider layer.
///
/// P1b carries only the two terminate verbs; P1c moves the delegate's remaining verbs here, makes the capacity boundary hold its delegate as
/// this type, and ends the transitional `NodeLifecycleManager extends ProviderLifecycle`.
public interface ProviderLifecycle {
    /// The instances tagged with `node`'s id in `source`, without the ones labelled for another cluster (#1804).
    Promise<List<InstanceInfo>> ownInstancesOf(NodeId node, SourceName source, String expectedBinding);
    /// Asks `source`'s provider to terminate `instance`. No lookup: the instance was resolved by [#ownInstancesOf] before the caller's gate.
    Promise<Unit> terminateInstance(InstanceId instance, SourceName source, String expectedBinding);
}
