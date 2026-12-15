// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.http.fsm;

import java.util.concurrent.atomic.AtomicBoolean;

import org.pragmatica.aether.http.RouteTable;
import org.pragmatica.consensus.fsm.ClusterFsmEvent;
import org.pragmatica.http.server.HttpServer;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;
import org.pragmatica.net.tcp.security.CertificateBundle;


public interface AppHttpEvents extends ClusterFsmEvent {
    record StartRequested() implements AppHttpEvents {}

    record H1Ready(HttpServer server) implements AppHttpEvents {}

    record H3Ready(HttpServer server) implements AppHttpEvents {}

    record RouteTablePublished(RouteTable routes) implements AppHttpEvents {}

    record CertRotationRequested(CertificateBundle bundle) implements AppHttpEvents {}

    /// A rotation's report of the listeners it bound. `discarded` is the report's own verdict cell: the handler of a state that
    /// closes the pair (`Stopped`, `Starting`) sets it inside the dispatch, and the rotation reads it after the dispatch
    /// returned, so the verdict is the one the dispatch produced and not whatever state the machine has moved to since (#3952).
    record CertRotationApplied(Option<HttpServer> newServer,
                               Option<HttpServer> newH3,
                               RouteTable routes,
                               AtomicBoolean discarded) implements AppHttpEvents {
        public CertRotationApplied(Option<HttpServer> newServer, Option<HttpServer> newH3, RouteTable routes) {
            this(newServer, newH3, routes, new AtomicBoolean());
        }

        @Contract
        public void discard() {
            discarded.set(true);
        }

        public boolean wasDiscarded() {
            return discarded.get();
        }
    }

    record StopRequested() implements AppHttpEvents {}
}
