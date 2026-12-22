// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster;

import org.pragmatica.aether.environment.SourceName;

import java.lang.reflect.Proxy;

/// A provider-side [NodeLifecycleManager] record as the CTM sees it in production, where the capacity boundary serves the gated terminate
/// (#4284): the ticket's terminate runs the delegate's terminate only inside [ReapTicket#issue]; every other call is the delegate's own.
public interface TicketedLifecycle {
    static NodeLifecycleManager ticketed(NodeLifecycleManager delegate) {
        return (NodeLifecycleManager) Proxy.newProxyInstance(NodeLifecycleManager.class.getClassLoader(),
                                                             new Class<?>[]{NodeLifecycleManager.class},
                                                             (_, method, args) -> method.getName().equals("terminateNode")
                                                                                  && args[0] instanceof ReapTicket ticket
                                                                                  ? ticket.issue(() -> delegate.terminateNode(ticket.node(),
                                                                                                                              (SourceName) args[1]))
                                                                                  : method.invoke(delegate, args));
    }
}
