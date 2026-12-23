// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.forge;

import java.net.http.HttpRequest;
import java.net.http.HttpResponse.BodyHandler;
import java.util.concurrent.Semaphore;

import org.pragmatica.http.HttpOperations;
import org.pragmatica.http.HttpResult;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Promise;


/// #1553: the bound on a harness's in-flight HTTP requests, and so on its connections. A caller interrupted
/// in `await()` abandons the wait but not the request, so a loop around it can issue requests without end.
/// A permit is held until the request itself resolves; with none free the request is refused, not queued.
record BoundedHttpOperations(HttpOperations delegate, Semaphore permits) implements HttpOperations {
    static BoundedHttpOperations boundedHttpOperations(HttpOperations delegate, int maxInFlight) {
        return new BoundedHttpOperations(delegate, new Semaphore(maxInFlight));
    }

    @Override
    public <T> Promise<HttpResult<T>> send(HttpRequest request, BodyHandler<T> handler) {
        if (!permits.tryAcquire()) {
            return Refused.TOO_MANY_IN_FLIGHT.promise();
        }

        return delegate.send(request, handler)
                       .withResult(_ -> permits.release());
    }

    enum Refused implements Cause {
        TOO_MANY_IN_FLIGHT("Request refused: too many requests still in flight");
        private final String message;
        Refused(String message) {
            this.message = message;
        }
        @Override
        public String message() {
            return message;
        }
    }
}
