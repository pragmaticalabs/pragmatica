// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.environment;

import java.util.List;

import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;

import static org.pragmatica.lang.Option.option;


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

    public static Promise<List<NodeAddress>> addressesVia(ComputeProvider compute, List<String> nodeIds) {
        var lookups = nodeIds.stream().map(id -> lookupAddress(compute, id)).toList();

        return Promise.allOf(lookups).flatMap(CloudProviderSupport::aggregateResults);
    }

    private static <T> Promise<List<T>> aggregateResults(List<Result<T>> results) {
        return Result.allOf(results).async();
    }

    private static ProvisionedNode toProvisionedNode(String nodeId, InstanceInfo info) {
        return ProvisionedNode.provisionedNode(nodeId,
                                               info.id().value(),
                                               firstAddress(info));
    }

    public static NodeAddress toNodeAddress(String nodeId, InstanceInfo info) {
        return NodeAddress.nodeAddress(nodeId, firstAddress(info), secondAddress(info));
    }

    private static String firstAddress(InstanceInfo info) {
        return info.addresses()
                   .isEmpty()
               ? ""
               : info.addresses()
                     .getFirst();
    }

    public static Option<String> secondAddress(InstanceInfo info) {
        return info.addresses()
                   .size() > 1
               ? option(info.addresses().get(1))
               : Option.none();
    }

    private static Promise<NodeAddress> lookupAddress(ComputeProvider compute, String nodeId) {
        return InstanceId.instanceId(nodeId)
                         .async()
                         .flatMap(compute::instanceStatus)
                         .map(info -> toNodeAddress(nodeId, info));
    }
}
