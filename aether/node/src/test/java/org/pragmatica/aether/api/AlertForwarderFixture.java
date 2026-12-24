// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.api;

import java.net.http.HttpRequest;
import java.net.http.HttpResponse.BodyHandler;
import java.util.List;

import org.pragmatica.aether.config.AlertConfig;
import org.pragmatica.http.HttpOperations;
import org.pragmatica.http.HttpResult;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.AsyncCloseable;
import org.pragmatica.lang.utils.OwnerLifetime;

/// A webhook forwarder over a client whose close the test decides, for the node tests: the factory that takes a client is this package's.
public final class AlertForwarderFixture {
    private AlertForwarderFixture() {}

    public static AlertForwarder forwarderWhoseClientCloses(Promise<Unit> closed) {
        return AlertForwarder.alertForwarder(AlertConfig.alertConfig(List.of("http://127.0.0.1:1/hook")),
                                             OwnerLifetime.ownerLifetime(),
                                             Option.some(ScriptedCloseClient.scriptedCloseClient(closed)));
    }

    private record ScriptedCloseClient(Promise<Unit> closed) implements HttpOperations, AsyncCloseable {
        static ScriptedCloseClient scriptedCloseClient(Promise<Unit> closed) {
            return new ScriptedCloseClient(closed);
        }

        @Override
        public <T> Promise<HttpResult<T>> send(HttpRequest request, BodyHandler<T> handler) {
            throw new AssertionError("the stop sends nothing");
        }

        @Override
        public Promise<Unit> close() {
            return closed;
        }
    }
}
