// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.cli.cluster;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Stream;

import org.pragmatica.aether.environment.ClusterName;
import org.pragmatica.aether.management.route.ManagementRoute;
import org.pragmatica.http.HttpClientError;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;

import tools.jackson.databind.JsonNode;


/// The management endpoints one `cluster destroy` may send through, and the only way its node requests (endpoint lookup,
/// drain, departure poll, shutdown) are sent (#1876). Every node forwards these to the leader, and the node behind the
/// endpoint in use is one of those being drained, so losing it must not strand the others.
///
/// A request goes to the endpoint in use. A transport failure moves it to the next one, and the endpoint that answers is
/// kept. An HTTP answer to the request is final: it never moves it. When no endpoint can take over, the one in use stays
/// as it was. The API key is the one destroy installed for this cluster, whichever of its nodes is asked.
///
/// A recorded address may since have been given to something else, so no address but the one the destroy started on is
/// sent a request before it has shown that it serves this cluster ([#membership]). One that does not is passed over,
/// whatever it answered.
///
/// Not thread-safe: a destroy sends one request at a time.
final class DestroyRequests {
    private final List<String> endpoints;
    private final Option<ClusterName> cluster;
    private final Set<String> enumeratedNodes;
    private final Set<String> passedOver = new HashSet<>();
    private int current;

    private DestroyRequests(List<String> endpoints, Option<ClusterName> cluster, Set<String> enumeratedNodes) {
        this.endpoints = endpoints;
        this.cluster = cluster;
        this.enumeratedNodes = enumeratedNodes;
    }

    /// `endpoint` is the one in force; `siblings` are the other node addresses the bootstrap ledger recorded. `cluster`
    /// and `enumeratedNodes` are what a sibling is held against.
    static DestroyRequests destroyRequests(Result<String> endpoint,
                                           List<String> siblings,
                                           ClusterName cluster,
                                           List<String> enumeratedNodes) {
        return new DestroyRequests(endpoint.map(inUse -> Stream.concat(Stream.of(inUse),
                                                                       siblings.stream())
                                                               .distinct()
                                                               .toList())
                                           .or(List.of()),
                                   Option.some(cluster),
                                   Set.copyOf(enumeratedNodes));
    }

    /// No sibling list: every request goes to whatever endpoint is in force.
    static DestroyRequests currentEndpointOnly() {
        return new DestroyRequests(List.of(), Option.none(), Set.of());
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

    /// Whether there is another recorded address to move to.
    boolean hasSiblings() {
        return endpoints.size() > 1;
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
            if (adopted((first + step) % endpoints.size())) {
                mayHaveBeenAccepted |= mayHaveReachedServer(answer);
                answer = request.get();
            }
        }

        if (current != first) {
            settleEndpoint(first, lost, isTransportFailure(answer));
        }

        return Sent.sent(answer, mayHaveBeenAccepted);
    }

    /// Puts endpoint `index` in use and says whether a request may be sent there. The first one is the address the destroy
    /// started on; every other has to pass [#membership].
    private boolean adopted(int index) {
        use(index);

        return index == 0 || membership().onFailure(this::passOver)
                                       .isSuccess();
    }

    /// Success only when the endpoint in use lists at least one of the enumerated nodes and names the cluster being
    /// destroyed. The name is needed because node ids repeat between clusters bootstrapped from one template. At least
    /// one, not all: nodes leave the listing as they are drained and replacements join it.
    private Result<Unit> membership() {
        return Result.all(ClusterHttpClient.fetch(ManagementRoute.NODE_LIFECYCLE_LIST).flatMap(ClusterDestroyCommand.MAPPER::readTree),
                          ClusterHttpClient.fetch(ManagementRoute.CLUSTER_STATUS).flatMap(ClusterDestroyCommand.MAPPER::readTree))
                     .flatMap(this::requireThisCluster);
    }

    private Result<Unit> requireThisCluster(JsonNode listing, JsonNode status) {
        var name = status.path("clusterName").asText("");
        var listsKnownNode = ClusterDestroyCommand.extractNodeIds(listing).stream().anyMatch(enumeratedNodes::contains);

        return listsKnownNode && cluster.map(ClusterName::value)
                                        .filter(name::equals)
                                        .isPresent()
               ? Result.unitResult()
               : new NotThisCluster(name, listsKnownNode).result();
    }

    private record NotThisCluster(String clusterName, boolean listsKnownNode) implements Cause {
        @Override
        public String message() {
            return "it answers for cluster '" + clusterName
                 + "' and lists " + (listsKnownNode
                                     ? "some"
                                     : "none")
                 + " of the nodes being destroyed";
        }
    }

    /// Once per address: a departure poll would otherwise repeat this line every interval.
    @Contract
    private void passOver(Cause cause) {
        if (passedOver.add(endpoints.get(current))) {
            System.out.printf("  %s is not used in place of the lost endpoint: %s.%n",
                              endpoints.get(current),
                              cause.message());
        }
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
