// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.forge;

import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandler;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;

import org.pragmatica.http.HttpClientError;
import org.pragmatica.http.HttpOperations;
import org.pragmatica.http.HttpResult;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;

import static org.pragmatica.lang.io.TimeSpan.fromDuration;


/// #1553: sends through `client` and ends every exchange at a wall-clock deadline, the request's own
/// timeout, which covers the headers and the body. `HttpRequest.timeout` alone ends at the response
/// headers, so a stalled body would never resolve. Ending an exchange cancels the very future `sendAsync`
/// returned, which closes its connection; cancelling a stage derived from it would not.
record DeadlineHttpOperations(HttpClient client) implements HttpOperations {
    private static final Duration DEFAULT_DEADLINE = Duration.ofSeconds(30);

    static DeadlineHttpOperations deadlineHttpOperations(HttpClient client) {
        return new DeadlineHttpOperations(client);
    }

    @Override
    public <T> Promise<HttpResult<T>> send(HttpRequest request, BodyHandler<T> handler) {
        // lift: a synchronous throw from sendAsync fails the promise instead of leaving it unresolved
        return Result.lift(HttpClientError::fromException,
                           () -> client.sendAsync(request, handler))
                     .fold(Cause::promise,
                           exchange -> answered(exchange,
                                                request.timeout().orElse(DEFAULT_DEADLINE)));
    }

    private static <T> Promise<HttpResult<T>> answered(CompletableFuture<HttpResponse<T>> exchange, Duration deadline) {
        var answer = Promise.<HttpResult<T>> promise();

        exchange.whenComplete((response, failure) -> settle(answer, response, failure));

        return answer.timeout(fromDuration(deadline))
                     .withResult(_ -> exchange.cancel(true));
    }

    @Contract
    private static <T> void settle(Promise<HttpResult<T>> answer, HttpResponse<T> response, Throwable failure) {
        Option.option(failure)
              .onPresent(error -> answer.fail(HttpClientError.fromException(error)))
              .onEmpty(() -> answer.succeed(HttpResult.httpResult(response)));
    }
}
