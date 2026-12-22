// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.forge;

import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse.BodyHandler;
import java.util.ArrayList;
import java.util.List;

import org.pragmatica.http.HttpOperations;
import org.pragmatica.http.HttpResult;
import org.pragmatica.lang.Promise;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;


/// #1553: [BoundedHttpOperations] admits a fixed number of unresolved requests and frees a slot only when
/// a request resolves.
class BoundedHttpOperationsTest {
    private static final HttpRequest REQUEST = HttpRequest.newBuilder(URI.create("http://localhost:1/")).build();

    @Test
    void send_allSlotsUnresolved_refusesUntilOneResolves() {
        var issued = new ArrayList<Promise<?>>();
        var bounded = BoundedHttpOperations.boundedHttpOperations(unanswered(issued), 2);
        var first = bounded.sendString(REQUEST);

        bounded.sendString(REQUEST);
        var refused = bounded.sendString(REQUEST);

        assertThat(refused.isResolved()).describedAs("a request over the bound is answered at once").isTrue();
        assertThat(issued).describedAs("a refused request never reaches the client").hasSize(2);
        issued.getFirst().cancel();
        first.await();
        var admitted = bounded.sendString(REQUEST);

        assertThat(issued).hasSize(3);
        assertThat(admitted.isResolved()).isFalse();
    }

    /// Records every request handed to the client and answers none of them.
    private static HttpOperations unanswered(List<Promise<?>> issued) {
        return new HttpOperations() {
            @Override
            public <T> Promise<HttpResult<T>> send(HttpRequest request, BodyHandler<T> handler) {
                Promise<HttpResult<T>> pending = Promise.promise();

                issued.add(pending);

                return pending;
            }
        };
    }
}
