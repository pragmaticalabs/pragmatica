// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.environment;

import org.pragmatica.lang.Promise;


@SuppressWarnings("JBCT-UTIL-02")
public final class CloudProviderSupport {
    private CloudProviderSupport() {}

    /// The returned node is keyed by `nodeId`, the caller's own attribution key (the bootstrap's `<source>-<role>-<index>` label, parsed back by deploy,
    /// post and the cleanup ledger). It is NOT the provider-side identity: that is the id the caller put in `spec.context()`, which the provider
    /// uses (#1027).
    public static Promise<ProvisionedNode> provisionOne(ComputeProvider compute, String nodeId, ProvisionSpec spec) {
        return compute.provision(spec)
                      .map(info -> toProvisionedNode(nodeId, info));
    }

    private static ProvisionedNode toProvisionedNode(String nodeId, InstanceInfo info) {
        return ProvisionedNode.provisionedNode(nodeId,
                                               info.id().value(),
                                               firstAddress(info));
    }

    private static String firstAddress(InstanceInfo info) {
        return info.addresses()
                   .isEmpty()
               ? ""
               : info.addresses()
                     .getFirst();
    }
}
