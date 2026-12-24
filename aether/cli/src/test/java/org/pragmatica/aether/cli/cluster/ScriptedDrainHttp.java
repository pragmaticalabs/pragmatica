// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.cli.cluster;

import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse.BodyHandler;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import org.pragmatica.aether.management.route.LeaderRefusal;
import org.pragmatica.http.HttpClientError;
import org.pragmatica.http.HttpOperations;
import org.pragmatica.http.HttpResult;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Promise;


/// A scripted management endpoint for the drain wait, speaking the shapes the REAL routes emit.
///
/// The lifecycle script is consumed one step per `GET /api/v1/nodes/lifecycle/{id}`; the last step repeats.
/// Every request is recorded as `METHOD /path`, so a test can state that a wait was (or was never) entered.
final class ScriptedDrainHttp implements HttpOperations {
    /// `NodeLifecycleRoutes.LifecycleEntry(nodeId, state, updatedAt)` — NodeLifecycleRoutes.java:98, built by
    /// `getNodeLifecycle` at :210 with `updatedAt = 0L`. The state is one of `NodeReportedState`'s three values
    /// (aether-metrics NodeReportedState.java:23-26).
    static Step lifecycle(String nodeId, String state) {
        return new Step.Reply(200, "{\"nodeId\":\"" + nodeId + "\",\"state\":\"" + state + "\",\"updatedAt\":0}");
    }

    /// `NodeLifecycleRoutes.LIFECYCLE_NOT_FOUND` (:42-46) rendered by `ProblemResponses.renderProblemBytes`
    /// (ProblemResponses.java:81) as a problem document with status 404 — the routing layer's wire shape. The
    /// route is `LEADER`-targeted, so this is the leader's soft-state readiness view, relayed by whichever live
    /// node was polled.
    static Step notFound(String nodeId) {
        return new Step.Reply(404,
                              "{\"type\":\"about:blank\",\"title\":\"Not Found\",\"status\":404,"
                             + "\"detail\":\"Node lifecycle not found\","
                             + "\"instance\":\"/api/v1/nodes/lifecycle/" + nodeId
                             + "\",\"requestId\":\"r-1\"}");
    }

    /// Transport failures are scripted as the RAW exception the JDK client throws, and reach the caller only
    /// through `HttpClientError.fromException` wrapped in a `CompletionException` exactly as
    /// `JdkHttpOperations.send` delivers it — so a step can only produce what the real client produces. (An
    /// earlier version scripted a ready-made `ConnectionFailed`, which the real client never delivered; the
    /// fixture specified the defect.)
    static Step connectionRefused() {
        return new Step.Fail(new java.net.ConnectException());
    }

    /// A mid-request transport failure (`IOException`, e.g. a reset) that a LIVE node produces too.
    static Step connectionReset() {
        return new Step.Fail(new java.io.IOException("Connection reset"));
    }

    /// A request that exceeded its timeout: a slow or partitioned node, NOT a halted one.
    static Step timedOut() {
        return new Step.Fail(new java.net.http.HttpTimeoutException("request timed out"));
    }

    /// `TransitionResult(success, nodeId, state, message)` — NodeLifecycleRoutes.java:100, as returned by an
    /// accepted `POST /api/v1/nodes/drain/{id}` (`drainInitiatedResult`).
    static Step drainAccepted(String nodeId) {
        return new Step.Reply(200,
                              "{\"success\":true,\"nodeId\":\"" + nodeId
                             + "\",\"state\":\"DRAINING\","
                             + "\"message\":\"Drain initiated\"}");
    }

    sealed interface Step {
        record Reply(int status, String body) implements Step {}

        record Fail(Throwable error) implements Step {}
    }

    private final Step drainResponse;
    private final List<Step> drainSequence = new CopyOnWriteArrayList<>();
    private final AtomicInteger drainCalls = new AtomicInteger();
    private final List<Step> lifecycleScript;
    private final AtomicInteger lifecycleCalls = new AtomicInteger();
    private final List<String> requests = new CopyOnWriteArrayList<>();
    private final List<String> requestsWithQuery = new CopyOnWriteArrayList<>();
    private final List<String> requestUris = new CopyOnWriteArrayList<>();

    ScriptedDrainHttp(Step drainResponse, Step... lifecycleScript) {
        this.drainResponse = drainResponse;
        this.lifecycleScript = List.of(lifecycleScript);
    }

    private final Map<String, String> transportAddresses = new java.util.concurrent.ConcurrentHashMap<>();

    /// `GET /api/v1/nodes/endpoint/{id}` answers `NodeEndpointResponse(nodeId, address, reachable)`
    /// (ManagementApiResponses.java:47-60) — the node's cluster-transport `host:port`.
    ScriptedDrainHttp withTransportAddress(String nodeId, String hostPort) {
        transportAddresses.put(nodeId, hostPort);

        return this;
    }

    private static final String LISTING = "/api/v1/nodes/lifecycle";
    private static final String STATUS = "/api/v1/cluster/status";

    private final Map<String, Membership> hostMemberships = new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<String, Step> hostAnswers = new java.util.concurrent.ConcurrentHashMap<>();
    private volatile Membership membership;

    /// What a node answers when asked who it belongs to: `ClusterStatusResponse.clusterName` on the status route and
    /// the node ids on the lifecycle listing.
    private record Membership(String clusterName, List<String> nodeIds) {
        Step listing() {
            return new Step.Reply(200,
                                  nodeIds.stream()
                                         .map(id -> "{\"nodeId\":\"" + id + "\",\"state\":\"READY\"}")
                                         .collect(java.util.stream.Collectors.joining(",", "[", "]")));
        }

        Step status() {
            return new Step.Reply(200, "{\"clusterName\":\"" + clusterName + "\"}");
        }
    }

    /// Every host is a member of `clusterName` holding `nodeIds`, unless [#withHostCluster] says otherwise. Without
    /// either, the listing and status routes consume the lifecycle script like any other GET.
    ScriptedDrainHttp withCluster(String clusterName, String... nodeIds) {
        membership = new Membership(clusterName, List.of(nodeIds));

        return this;
    }

    /// `host` belongs to this cluster instead of the one [#withCluster] names.
    ScriptedDrainHttp withHostCluster(String host, String clusterName, String... nodeIds) {
        hostMemberships.put(host, new Membership(clusterName, List.of(nodeIds)));

        return this;
    }

    /// `host` is not a node at all: whatever it is asked, it answers `step`.
    ScriptedDrainHttp withHostAnswering(String host, Step step) {
        hostAnswers.put(host, step);

        return this;
    }

    private Step getStep(String host, String path) {
        var member = hostMemberships.getOrDefault(host, membership);

        if (member != null && path.equals(LISTING)) {
            return member.listing();
        }

        if (member != null && path.equals(STATUS)) {
            return member.status();
        }

        return path.startsWith("/api/v1/nodes/endpoint/")
               ? endpointStep(path.substring("/api/v1/nodes/endpoint/".length()))
               : nextLifecycleStep();
    }

    private Step answer(HttpRequest request) {
        var host = request.uri().getHost();
        var path = request.uri().getPath();
        var fixed = hostAnswers.get(host);

        if (fixed != null) {
            return fixed;
        }

        return request.method()
                      .equals("POST")
               ? postStep(path)
               : getStep(host, path);
    }

    /// Node ids in the order their drain was requested.
    List<String> drainOrder() {
        return requests.stream()
                       .filter(r -> r.startsWith("POST /api/v1/nodes/drain/"))
                       .map(r -> r.substring("POST /api/v1/nodes/drain/".length()))
                       .toList();
    }

    /// Every request as `METHOD scheme://host:port/path?query`: where it was SENT.
    List<String> requestUris() {
        return List.copyOf(requestUris);
    }

    List<String> requests() {
        return List.copyOf(requests);
    }

    /// Every request as `METHOD path?query` — `requests()` strips the query, which the #1720 `force` flag lives in.
    List<String> requestsWithQuery() {
        return List.copyOf(requestsWithQuery);
    }

    long lifecycleGets() {
        return requests.stream()
                       .filter(r -> r.startsWith("GET /api/v1/nodes/lifecycle/"))
                       .count();
    }

    long drainPosts() {
        return requests.stream()
                       .filter(r -> r.startsWith("POST /api/v1/nodes/drain/"))
                       .count();
    }

    @Override
    public <T> Promise<HttpResult<T>> send(HttpRequest request, BodyHandler<T> handler) {
        requests.add(request.method() + " " + request.uri().getPath());
        requestUris.add(request.method() + " " + request.uri());
        requestsWithQuery.add(request.method()
                             + " " + request.uri().getPath() + (request.uri().getRawQuery() == null
                                                                ? ""
                                                                : "?" + request.uri().getRawQuery()));
        var path = request.uri().getPath();

        if (deadHosts.contains(request.uri().getHost())) {
            return respond(connectionRefused());
        }

        var step = answer(request);

        if ((request.method() + " " + path).equals(lastRequestOfDyingHost)) {
            deadHosts.add(request.uri().getHost());
        }

        return respond(step);
    }

    private final java.util.Set<String> deadHosts = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private volatile String lastRequestOfDyingHost = "";

    /// `host` refuses every connection from the start.
    ScriptedDrainHttp withDeadHost(String host) {
        deadHosts.add(host);

        return this;
    }

    /// The host that receives `request` (`METHOD /path`) answers it and refuses every connection from then on: the
    /// management endpoint whose own node has just been drained, or has just died.
    ScriptedDrainHttp withHostDyingAfter(String request) {
        lastRequestOfDyingHost = request;

        return this;
    }

    private Step shutdownResponse = new Step.Reply(200, "{\"success\":true,\"message\":\"ok\"}");

    /// The answer to every `POST /api/v1/nodes/shutdown/{id}`; success unless set.
    ScriptedDrainHttp withShutdownResponse(Step step) {
        shutdownResponse = step;

        return this;
    }

    private Step postStep(String path) {
        return path.startsWith("/api/v1/nodes/drain/")
               ? nextDrainStep()
               : nextShutdownStep();
    }

    private final List<Step> shutdownSequence = new CopyOnWriteArrayList<>();
    private final AtomicInteger shutdownCalls = new AtomicInteger();

    /// Successive answers to the shutdown POST; the last one repeats.
    ScriptedDrainHttp withShutdownSequence(Step... steps) {
        shutdownSequence.addAll(List.of(steps));

        return this;
    }

    private Step nextShutdownStep() {
        return shutdownSequence.isEmpty()
               ? shutdownResponse
               : shutdownSequence.get(Math.min(shutdownCalls.getAndIncrement(), shutdownSequence.size() - 1));
    }

    /// Successive answers to the drain POST; the last one repeats. Without a sequence every POST gets `drainResponse`.
    ScriptedDrainHttp withDrainSequence(Step... steps) {
        drainSequence.addAll(List.of(steps));

        return this;
    }

    private Step nextDrainStep() {
        if (drainSequence.isEmpty()) {
            return drainResponse;
        }

        return drainSequence.get(Math.min(drainCalls.getAndIncrement(), drainSequence.size() - 1));
    }

    /// The 409 problem document the slice-floor guard answers (#1720), as `ProblemResponses` renders it.
    static Step sliceFloorRefused(String nodeId) {
        return new Step.Reply(409,
                              "{\"type\":\"about:blank\",\"title\":\"Conflict\",\"status\":409,"
                             + "\"detail\":\"Cannot drain node " + nodeId
                             + ": it would leave com.example:slice-a:1.0.0 with 1"
                             + " ACTIVE instance(s), below its minAvailable 2. Re-run with force=true to override, which takes"
                             + " the slice below its floor.\",\"instance\":\"/api/v1/nodes/drain/" + nodeId
                             + "\",\"requestId\":\"r-1\"}");
    }

    /// The 409 the core disruption budget answers (`NodeLifecycleRoutes#budgetExceededError`), as the management server renders it.
    static Step budgetRefused(String nodeId) {
        return new Step.Reply(409,
                              "{\"type\":\"urn:pragmatica:problem:refusal.budget-not-held\",\"title\":\"Conflict\",\"status\":409,"
                             + "\"detail\":\"Conflict: Disruption budget exceeded: draining " + nodeId
                             + " would leave 1 core-scoped operational nodes, minimum is 2 (role=core; worker drains bypass this guard)\","
                             + "\"instance\":\"/api/v1/nodes/drain/" + nodeId
                             + "\",\"requestId\":\"r-1\"}");
    }

    /// The drain of a node that is already draining (`NodeLifecycleRoutes#requireReadyState`): a 409 with no problem type.
    static Step fromDrainingRefused(String nodeId) {
        return new Step.Reply(409,
                              "{\"type\":\"about:blank\",\"title\":\"Conflict\",\"status\":409,"
                             + "\"detail\":\"Conflict: Cannot drain node " + nodeId
                             + " from DRAINING (must be READY)\","
                             + "\"instance\":\"/api/v1/nodes/drain/" + nodeId
                             + "\",\"requestId\":\"r-1\"}");
    }

    /// The server's typed refusal of a drain of the leader, built from the wording both sides share.
    static Step leaderDrainRefused(String nodeId) {
        return leaderRefusal(nodeId, "Cannot drain node " + nodeId + LeaderRefusal.DRAIN_REASON, "drain");
    }

    /// The server's typed refusal of a shutdown of the leader, built from the wording both sides share.
    static Step leaderShutdownRefused(String nodeId) {
        return leaderRefusal(nodeId, "Cannot shut down node " + nodeId + LeaderRefusal.SHUTDOWN_REASON, "shutdown");
    }

    private static Step leaderRefusal(String nodeId, String message, String route) {
        return new Step.Reply(409,
                              "{\"type\":\"about:blank\",\"title\":\"Conflict\",\"status\":409,"
                             + "\"detail\":\"Conflict: " + message
                             + " Move leadership first.\",\"instance\":\"/api/v1/nodes/" + route
                             + "/" + nodeId
                             + "\"}");
    }

    static Step otherConflict(String nodeId) {
        return new Step.Reply(409,
                              "{\"type\":\"about:blank\",\"title\":\"Conflict\",\"status\":409,"
                             + "\"detail\":\"Conflict: node " + nodeId
                             + " is not READY\",\"instance\":\"/api/v1/nodes/drain/" + nodeId
                             + "\"}");
    }

    static Step serverError() {
        return new Step.Reply(500, "{\"status\":500,\"detail\":\"internal error\"}");
    }

    private Step endpointStep(String nodeId) {
        var address = transportAddresses.get(nodeId);

        return address == null
               ? new Step.Reply(503, "{}")
               : new Step.Reply(200,
                                "{\"nodeId\":\"" + nodeId + "\",\"address\":\"" + address + "\",\"reachable\":true}");
    }

    private Step nextLifecycleStep() {
        var index = Math.min(lifecycleCalls.getAndIncrement(), lifecycleScript.size() - 1);

        return lifecycleScript.get(index);
    }

    @SuppressWarnings("unchecked")
    private static <T> Promise<HttpResult<T>> respond(Step step) {
        return switch (step) {
            case Step.Reply reply -> Promise.success(new HttpResult<>(reply.status(),
                                                                      HttpHeaders.of(Map.of(), (a, b) -> true),
                                                                      (T) reply.body()));
            case Step.Fail fail -> HttpClientError.fromException(new java.util.concurrent.CompletionException(fail.error())).<HttpResult<T>> promise();
        };
    }
}
