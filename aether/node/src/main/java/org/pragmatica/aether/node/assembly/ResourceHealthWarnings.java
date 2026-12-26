// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.assembly;

import java.util.HashMap;
import java.util.Map;
import java.util.stream.Collectors;

import org.pragmatica.aether.resource.ResourceHealthListener;
import org.pragmatica.aether.resource.ResourceHealthMonitor;
import org.pragmatica.aether.resource.ResourceHealthStatus;
import org.pragmatica.aether.resource.ResourceHolder;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.utility.warning.OperatorWarningCode;
import org.pragmatica.utility.warning.OperatorWarningSink;
import org.pragmatica.utility.warning.OperatorWarnings;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


/// Reports the changes of this node's resources as the pair of operator warnings `resource-unhealthy` / `resource-healthy`.
///
/// The subject is the node and the section, and one section can name several open resources: one per slice where the slices do
/// not share it, one per type where two types read it. So the recovery is raised only when the last unhealthy resource of the
/// section answers again or is released. [#changed] is synchronized because the changes of two resources can come at the same
/// time, and a recovery must not be raised after a warning it did not count; raising only queues, so the lock is held briefly.
public final class ResourceHealthWarnings implements ResourceHealthListener {
    private static final Logger LOG = LoggerFactory.getLogger(ResourceHealthWarnings.class);
    private static final Cause NO_CAUSE = Causes.cause("no cause");

    private final NodeId self;
    private final OperatorWarningSink sink;
    /// The section of each unhealthy resource, by the id of the resource.
    private final Map<Object, String> unhealthy = new HashMap<>();

    private ResourceHealthWarnings(NodeId self, OperatorWarningSink sink) {
        this.self = self;
        this.sink = sink;
    }

    public static ResourceHealthWarnings resourceHealthWarnings(NodeId self, OperatorWarningSink sink) {
        return new ResourceHealthWarnings(self, sink);
    }

    @Override
    public synchronized Unit changed(Change change, ResourceHealthStatus status) {
        return switch (change) {
            case UNHEALTHY -> opened(status);
            case RECOVERED -> closed(status, "answers again");
            case RELEASED -> closed(status, "was released while it did not answer");
        };
    }

    private Unit opened(ResourceHealthStatus status) {
        unhealthy.put(status.id(), status.section());

        return OperatorWarnings.raise(LOG,
                                      sink,
                                      OperatorWarningCode.RESOURCE_UNHEALTHY,
                                      subject(status),
                                      "Resource {} of section {} does not answer ({} checks in a row), used by {}: {}",
                                      status.type(),
                                      status.section(),
                                      ResourceHealthMonitor.FAILURES_TO_UNHEALTHY,
                                      slices(status),
                                      status.cause().or(NO_CAUSE));
    }

    private Unit closed(ResourceHealthStatus status, String how) {
        unhealthy.remove(status.id());

        return unhealthy.containsValue(status.section())
               ? logStillOpen(status, how)
               : OperatorWarnings.raise(LOG,
                                        sink,
                                        OperatorWarningCode.RESOURCE_HEALTHY,
                                        subject(status),
                                        "Resource {} of section {} {}",
                                        status.type(),
                                        status.section(),
                                        how);
    }

    private static Unit logStillOpen(ResourceHealthStatus status, String how) {
        LOG.info("Resource {} of section {} {}; another resource of the section still does not answer",
                 status.type(),
                 status.section(),
                 how);

        return Unit.unit();
    }

    private String subject(ResourceHealthStatus status) {
        return self.id() + "/" + status.section();
    }

    private static String slices(ResourceHealthStatus status) {
        return status.holders()
                     .stream()
                     .map(ResourceHolder::slice)
                     .distinct()
                     .sorted()
                     .collect(Collectors.joining(", "));
    }
}
