// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.cli.cluster;

import java.util.List;
import java.util.function.Supplier;
import java.util.stream.Stream;

import org.pragmatica.aether.management.route.ManagementRoute;
import org.pragmatica.http.HttpClientError;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Result;


/// The management endpoints one `cluster destroy` may send through, and the only way its node requests (endpoint lookup,
/// drain, departure poll, shutdown) are sent (#1876). Every node forwards these to the leader, and the node behind the
/// endpoint in use is one of those being drained, so losing it must not strand the others.
///
/// A request goes to the endpoint in use. A transport failure moves it to the next one, and the endpoint that answers is
/// kept. An HTTP answer is final: it never moves a request. When no endpoint answers, the one in use stays as it was.
/// The API key is the one destroy installed for this cluster, whichever of its nodes is asked.
///
/// Not thread-safe: a destroy sends one request at a time.
final class DestroyRequests {
    private final List<String> endpoints;
    private int current;

    private DestroyRequests(List<String> endpoints) {
        this.endpoints = endpoints;
    }

    /// `endpoint` is the one in force; `siblings` are the other node addresses the bootstrap ledger recorded.
    static DestroyRequests destroyRequests(Result<String> endpoint, List<String> siblings) {
        return new DestroyRequests(endpoint.map(inUse -> Stream.concat(Stream.of(inUse),
                                                                       siblings.stream())
                                                               .distinct()
                                                               .toList())
                                           .or(List.of()));
    }

    /// No sibling list: every request goes to whatever endpoint is in force.
    static DestroyRequests currentEndpointOnly() {
        return new DestroyRequests(List.of());
    }

    /// A POST's answer. `mayHaveBeenAccepted` is set when this answer comes from a later endpoint than an attempt that
    /// failed after it may have reached a server (a timeout, a reset): that attempt may already have taken effect.
    record Sent(Result<String> answer, boolean mayHaveBeenAccepted) {
        static Sent sent(Result<String> answer, boolean mayHaveBeenAccepted) {
            return new Sent(answer, mayHaveBeenAccepted);
        }
    }

    Result<String> fetch(ManagementRoute route, String nodeId) {
        return send(() -> ClusterHttpClient.fetch(route, List.of(nodeId))).answer();
    }

    /// The operator drain or shutdown of one node, forced: a destroy takes every slice below its floor by definition (#1720).
    Sent post(ManagementRoute route, String nodeId) {
        return send(() -> ClusterHttpClient.post(route, List.of(nodeId), ClusterHttpClient.forceQuery(true), "{}"));
    }

    /// Whether the endpoint in use is still the one the destroy started on.
    boolean onFirstEndpoint() {
        return current == 0;
    }

    private Sent send(Supplier<Result<String>> request) {
        var first = current;
        var answer = request.get();
        var mayHaveBeenAccepted = false;
        var lost = answer;

        for (var step = 1; step < endpoints.size() && isTransportFailure(answer); step++) {
            mayHaveBeenAccepted |= mayHaveReachedServer(answer);
            use((first + step) % endpoints.size());
            answer = request.get();
        }

        if (current != first) {
            settleEndpoint(first, lost, isTransportFailure(answer));
        }

        return Sent.sent(answer, mayHaveBeenAccepted);
    }

    @Contract
    private void settleEndpoint(int first, Result<String> lost, boolean noneAnswered) {
        if (noneAnswered) {
            use(first);

            return;
        }

        System.out.printf("  %s did not answer (%s). This destroy now sends through %s.%n",
                          endpoints.get(first),
                          lost.fold(Cause::message, _ -> "no failure"),
                          endpoints.get(current));
    }

    @Contract
    private void use(int index) {
        current = index;
        ClusterHttpClient.setEndpointOverride(endpoints.get(index));
    }

    private static boolean isTransportFailure(Result<String> answer) {
        return answer.fold(DestroyRequests::isTransportFailure, _ -> false);
    }

    private static boolean isTransportFailure(Cause cause) {
        return switch (cause) {
            case HttpClientError.ConnectionFailed _, HttpClientError.Timeout _, HttpClientError.Failure _ -> true;
            default -> false;
        };
    }

    /// Only a refused connection or an unresolved host proves the request never left ([Cause#isTransient] on the client error).
    private static boolean mayHaveReachedServer(Result<String> answer) {
        return answer.fold(cause -> !cause.isTransient(), _ -> false);
    }
}
