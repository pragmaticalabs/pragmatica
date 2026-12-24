// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.cli.cluster;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;
import java.util.function.Function;

import org.pragmatica.aether.cli.ExitCode;
import org.pragmatica.aether.environment.ClusterName;
import org.pragmatica.http.HttpOperations;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Causes;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.pragmatica.aether.cli.cluster.ScriptedDrainHttp.connectionReset;
import static org.pragmatica.aether.cli.cluster.ScriptedDrainHttp.drainAccepted;
import static org.pragmatica.aether.cli.cluster.ScriptedDrainHttp.fromDrainingRefused;
import static org.pragmatica.aether.cli.cluster.ScriptedDrainHttp.lifecycle;
import static org.pragmatica.aether.cli.cluster.ScriptedDrainHttp.notFound;
import static org.pragmatica.aether.cli.cluster.ScriptedDrainHttp.otherConflict;
import static org.pragmatica.aether.cli.cluster.ScriptedDrainHttp.serverError;
import static org.pragmatica.aether.cli.cluster.ScriptedDrainHttp.timedOut;
import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;
import static org.pragmatica.lang.Result.success;
import static org.assertj.core.api.Assertions.assertThat;


/// #1876: losing any one node does not stop the drain, the departure poll or the shutdown requests for the others.
/// The ledger records three node addresses; the management endpoint in force is the first one.
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class ClusterDestroyFailoverTest {
    private static final String A = "node-a";
    private static final String B = "node-b";
    private static final String C = "node-c";
    private static final String PRIMARY = "http://10.0.0.1:8080";
    private static final ClusterName CLUSTER = ClusterName.clusterName("failover").unwrap();

    private HttpOperations originalHttp;
    private String originalEndpoint;
    private PrintStream originalOut;
    private PrintStream originalErr;
    private Function<ClusterName, Result<Option<BootstrapState>>> originalLoader;
    private BiFunction<ClusterRegistry, ClusterName, Result<ClusterRegistry>> originalRemover;
    private Function<BootstrapState, Result<Unit>> originalResourceCleaner;
    private BiFunction<BootstrapState, ClusterName, Result<Unit>> originalSshKeySweeper;
    private ByteArrayOutputStream out;
    private ByteArrayOutputStream err;

    @BeforeEach
    void stub() {
        originalHttp = ClusterHttpClient.HTTP_OPS_REF.get();
        originalEndpoint = ClusterHttpClient.ENDPOINT_OVERRIDE.get();
        originalOut = System.out;
        originalErr = System.err;
        out = new ByteArrayOutputStream();
        err = new ByteArrayOutputStream();
        System.setOut(new PrintStream(out, true, StandardCharsets.UTF_8));
        System.setErr(new PrintStream(err, true, StandardCharsets.UTF_8));
        originalLoader = ClusterDestroyCommand.stateLoader;
        originalRemover = ClusterDestroyCommand.registryRemover;
        originalResourceCleaner = ClusterDestroyCommand.resourceCleaner;
        originalSshKeySweeper = ClusterDestroyCommand.sshKeySweeper;
        var ledger = BootstrapState.initialState(CLUSTER, "h", "now").withCollectedAddresses(List.of("10.0.0.1",
                                                                                                     "10.0.0.2",
                                                                                                     "10.0.0.3"));

        ClusterDestroyCommand.stateLoader = name -> success(some(ledger));
        ClusterDestroyCommand.registryRemover = (registry, name) -> success(registry);
        ClusterDestroyCommand.resourceCleaner = state -> Result.unitResult();
        ClusterDestroyCommand.sshKeySweeper = (state, name) -> Result.unitResult();
        ClusterHttpClient.setEndpointOverride(PRIMARY);
    }

    @AfterEach
    void restore() {
        System.setOut(originalOut);
        System.setErr(originalErr);
        ClusterHttpClient.HTTP_OPS_REF.set(originalHttp);
        ClusterHttpClient.ENDPOINT_OVERRIDE.set(originalEndpoint);
        ClusterDestroyCommand.stateLoader = originalLoader;
        ClusterDestroyCommand.registryRemover = originalRemover;
        ClusterDestroyCommand.resourceCleaner = originalResourceCleaner;
        ClusterDestroyCommand.sshKeySweeper = originalSshKeySweeper;
    }

    private String stdout() {
        return out.toString(StandardCharsets.UTF_8);
    }

    private String stderr() {
        return err.toString(StandardCharsets.UTF_8);
    }

    private static int destroy(ScriptedDrainHttp http, String... nodes) {
        ClusterHttpClient.HTTP_OPS_REF.set(http);
        var registry = ClusterRegistry.clusterRegistry(Path.of("unused-in-test.toml"), none(), List.of());

        return new ClusterDestroyCommand().destroyEnumerated(registry,
                                                             CLUSTER,
                                                             List.of(nodes))
                                          .fold(cause -> - 1, code -> code);
    }

    private static List<String> sentTo(ScriptedDrainHttp http, String host, String request) {
        return http.requestUris()
                   .stream()
                   .filter(line -> line.startsWith(request.split(" ") [0]
                                                  + " http://" + host
                                                  + ":8080" + request.split(" ") [1]))
                   .toList();
    }

    /// The red input: the endpoint refuses connections after its own node drains.
    @Test
    void destroy_endpointHaltsAfterItsOwnNodeDrains_theOthersAreDrainedThroughASibling() {
        var http = new ScriptedDrainHttp(drainAccepted(A), notFound(A)).withHostDyingAfter("POST /api/v1/nodes/drain/" + A);
        var code = destroy(http, A, B, C);

        assertThat(code).isEqualTo(ExitCode.SUCCESS);
        assertThat(stdout()).contains("Outcome: drained 3, held for quorum 0, failed 0");
        assertThat(sentTo(http, "10.0.0.2", "POST /api/v1/nodes/drain/" + B)).hasSize(1);
        assertThat(sentTo(http, "10.0.0.2", "POST /api/v1/nodes/drain/" + C)).hasSize(1);
        assertThat(sentTo(http, "10.0.0.2", "GET /api/v1/nodes/lifecycle/" + A)).as("the departure poll fails over too")
                  .hasSize(1);
        assertThat(http.requestUris()).as("the sibling that answers is kept")
                  .noneMatch(line -> line.contains("//10.0.0.3:8080/"));
    }

    @Test
    void destroy_endpointDiesBeforeTheShutdowns_theyAreSentThroughASibling() {
        var http = new ScriptedDrainHttp(otherConflict(A), notFound(A)).withHostDyingAfter("POST /api/v1/nodes/drain/" + C);

        destroy(http, A, B, C);
        for (var node : List.of(A, B, C)) {
            assertThat(sentTo(http, "10.0.0.2", "POST /api/v1/nodes/shutdown/" + node)).as(node).hasSize(1);
        }
    }

    /// The serving node is drained last. If the endpoint was lost before that, its halt is observed through the cluster,
    /// not by waiting for the sibling now in use to refuse connections.
    @Test
    void destroy_endpointLostBeforeTheServingNodesDrain_waitsThroughTheCluster() {
        var http = new ScriptedDrainHttp(drainAccepted(A), notFound(A)).withTransportAddress(A, "10.0.0.1:6000")
                                                                       .withTransportAddress(B, "10.0.0.2:6000")
                                                                       .withTransportAddress(C, "10.0.0.3:6000")
                                                                       .withHostDyingAfter("POST /api/v1/nodes/drain/" + C);
        var code = destroy(http, A, B, C);

        assertThat(http.drainOrder()).containsSubsequence(B, C, A);
        assertThat(code).isEqualTo(ExitCode.SUCCESS);
        assertThat(sentTo(http, "10.0.0.2", "GET /api/v1/nodes/lifecycle/" + A)).isNotEmpty();
    }

    /// A POST that timed out may have been accepted: the retry is refused because the node is draining, and that leads to
    /// the departure wait.
    @Test
    void destroy_drainTimedOutAfterBeingAccepted_theRefusedRetryLeadsToTheDepartureWait() {
        var http = new ScriptedDrainHttp(drainAccepted(A), lifecycle(A, "DRAINING"), notFound(A)).withDrainSequence(timedOut(),
                                                                                                                    fromDrainingRefused(A));
        var code = destroy(http, A);

        assertThat(code).isEqualTo(ExitCode.SUCCESS);
        assertThat(stdout()).contains("Node " + A + " drained.");
        assertThat(sentTo(http, "10.0.0.2", "POST /api/v1/nodes/drain/" + A)).hasSize(1);
    }

    @Test
    void destroy_retryRefusedAndTheNodeIsStillReady_isAFailure() {
        var http = new ScriptedDrainHttp(drainAccepted(A), lifecycle(A, "READY")).withDrainSequence(connectionReset(),
                                                                                                    otherConflict(A));

        assertThat(destroy(http, A)).isEqualTo(ExitCode.ERROR);
    }

    @Test
    void destroy_shutdownTimedOutAfterBeingAccepted_theRefusedRetryIsNotAFailure() {
        var http = new ScriptedDrainHttp(otherConflict(A), notFound(A)).withShutdownSequence(timedOut(), serverError());

        destroy(http, A);
        assertThat(stderr()).contains("1 of 1 drain operations failed").doesNotContain("shutdown operations failed");
        assertThat(sentTo(http, "10.0.0.2", "POST /api/v1/nodes/shutdown/" + A)).hasSize(1);
    }

    /// Fail over on a transport failure only, never on an HTTP answer.
    @Test
    void destroy_anHttpAnswer_isNeverRetriedOnASibling() {
        var http = new ScriptedDrainHttp(serverError(), notFound(A)).withShutdownResponse(serverError());

        destroy(http, A, B);
        assertThat(http.requestUris()).allMatch(line -> line.contains("//10.0.0.1:8080/"));
    }
}
