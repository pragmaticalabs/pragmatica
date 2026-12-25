// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.cli.cluster;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;
import java.util.function.Function;

import org.pragmatica.aether.cli.cluster.CreatedResource.ProvisionedVm;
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

import static org.pragmatica.aether.cli.cluster.ScriptedDrainHttp.connectionRefused;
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
    private BiFunction<BootstrapState, ClusterName, Result<Unit>> originalVmSweeper;
    private final AtomicInteger providerCalls = new AtomicInteger();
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
        originalVmSweeper = ClusterDestroyCommand.vmSweeper;
        var ledger = BootstrapState.initialState(CLUSTER, "h", "now")
                                   .withSource("core-source",
                                               SourceCleanupHandle.sourceCleanupHandle("hetzner",
                                                                                       none(),
                                                                                       Map.of()))
                                   .withCollectedAddresses(List.of("10.0.0.1", "10.0.0.2", "10.0.0.3"));

        ClusterDestroyCommand.stateLoader = name -> success(some(ledger));
        ClusterDestroyCommand.registryRemover = (registry, name) -> success(registry);
        ClusterDestroyCommand.resourceCleaner = state -> countProviderCall();
        ClusterDestroyCommand.sshKeySweeper = (state, name) -> countProviderCall();
        ClusterDestroyCommand.vmSweeper = (state, name) -> countProviderCall();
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
        ClusterDestroyCommand.vmSweeper = originalVmSweeper;
    }

    private Result<Unit> countProviderCall() {
        providerCalls.incrementAndGet();

        return Result.unitResult();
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

    private static int performForcedDestroy(ScriptedDrainHttp http) {
        var command = new ClusterDestroyCommand();

        command.setForceUndrained(true);

        return perform(command, http);
    }

    private static int perform(ClusterDestroyCommand command, ScriptedDrainHttp http) {
        ClusterHttpClient.HTTP_OPS_REF.set(http);
        var registry = ClusterRegistry.clusterRegistry(Path.of("unused-in-test.toml"), none(), List.of());

        return command.performDestruction(registry,
                                          CLUSTER,
                                          success(PRIMARY))
                      .fold(cause -> - 1, code -> code);
    }

    private static int performDestroy(ScriptedDrainHttp http) {
        ClusterHttpClient.HTTP_OPS_REF.set(http);
        var registry = ClusterRegistry.clusterRegistry(Path.of("unused-in-test.toml"), none(), List.of());

        return new ClusterDestroyCommand().performDestruction(registry,
                                                              CLUSTER,
                                                              success(PRIMARY))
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
        var http = new ScriptedDrainHttp(drainAccepted(A), notFound(A)).withCluster("failover", A, B, C)
                                                                       .withHostDyingAfter("POST /api/v1/nodes/drain/" + A);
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
        var http = new ScriptedDrainHttp(otherConflict(A), notFound(A)).withCluster("failover", A, B, C)
                                                                       .withHostDyingAfter("POST /api/v1/nodes/drain/" + C);

        destroy(http, A, B, C);
        for (var node : List.of(A, B, C)) {
            assertThat(sentTo(http, "10.0.0.2", "POST /api/v1/nodes/shutdown/" + node)).as(node).hasSize(1);
        }
    }

    /// The serving node is drained last. If the endpoint was lost before that, its halt is observed through the cluster,
    /// not by waiting for the sibling now in use to refuse connections.
    @Test
    void destroy_endpointLostBeforeTheServingNodesDrain_waitsThroughTheCluster() {
        var http = new ScriptedDrainHttp(drainAccepted(A), notFound(A)).withCluster("failover", A, B, C)
                                                                       .withTransportAddress(A, "10.0.0.1:6000")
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
        var http = new ScriptedDrainHttp(drainAccepted(A), lifecycle(A, "DRAINING"), notFound(A)).withCluster("failover",
                                                                                                              A,
                                                                                                              B,
                                                                                                              C)
                                                                                                 .withDrainSequence(timedOut(),
                                                                                                                    fromDrainingRefused(A));
        var code = destroy(http, A);

        assertThat(code).isEqualTo(ExitCode.SUCCESS);
        assertThat(stdout()).contains("Node " + A + " drained.");
        assertThat(sentTo(http, "10.0.0.2", "POST /api/v1/nodes/drain/" + A)).hasSize(1);
    }

    @Test
    void destroy_retryRefusedAndTheNodeIsStillReady_isAFailure() {
        var http = new ScriptedDrainHttp(drainAccepted(A), lifecycle(A, "READY")).withCluster("failover", A, B, C)
                                                                                 .withDrainSequence(connectionReset(),
                                                                                                    otherConflict(A));

        assertThat(destroy(http, A)).isEqualTo(ExitCode.ERROR);
    }

    @Test
    void destroy_shutdownTimedOutAfterBeingAccepted_theRefusedRetryIsNotAFailure() {
        var http = new ScriptedDrainHttp(otherConflict(A), notFound(A)).withCluster("failover", A, B, C)
                                                                       .withShutdownSequence(timedOut(),
                                                                                             serverError());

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

    /// A recorded address can be taken over by something else. Its 404 says nothing about the node: it is skipped and
    /// the departure is read from the next node.
    @Test
    void destroy_staleAddressAnswering404_isNotReadAsTheNodesDeparture() {
        var http = new ScriptedDrainHttp(drainAccepted(A), lifecycle(A, "DRAINING"), notFound(A)).withCluster("failover",
                                                                                                              A)
                                                                                                 .withHostAnswering("10.0.0.2",
                                                                                                                    new ScriptedDrainHttp.Step.Reply(404,
                                                                                                                                                     "<html>nginx</html>"))
                                                                                                 .withHostDyingAfter("POST /api/v1/nodes/drain/" + A);

        assertThat(destroy(http, A)).isEqualTo(ExitCode.SUCCESS);
        assertThat(sentTo(http, "10.0.0.2", "GET /api/v1/nodes/lifecycle/" + A)).isEmpty();
        assertThat(sentTo(http, "10.0.0.3", "GET /api/v1/nodes/lifecycle/" + A)).hasSize(2);
    }

    @Test
    void destroy_staleAddressAnsweringAnotherStatus_isSkippedForTheSiblingBehindIt() {
        var http = new ScriptedDrainHttp(drainAccepted(A), notFound(A)).withCluster("failover", A, B)
                                                                       .withHostAnswering("10.0.0.2",
                                                                                          serverError())
                                                                       .withHostDyingAfter("POST /api/v1/nodes/drain/" + A);

        assertThat(destroy(http, A, B)).isEqualTo(ExitCode.SUCCESS);
        assertThat(http.requestUris()).noneMatch(line -> line.startsWith("POST http://10.0.0.2:8080/"));
        assertThat(sentTo(http, "10.0.0.3", "POST /api/v1/nodes/drain/" + B)).hasSize(1);
    }

    /// Node ids repeat between clusters bootstrapped from one template, so the cluster name decides.
    @Test
    void destroy_addressNowServingAnotherClusterWithTheSameNodeIds_isNeverSentACommand() {
        var http = new ScriptedDrainHttp(otherConflict(A), notFound(A)).withCluster("failover", A, B)
                                                                       .withHostCluster("10.0.0.2", "other", A, B)
                                                                       .withHostDyingAfter("POST /api/v1/nodes/drain/" + A);

        destroy(http, A, B);
        assertThat(http.requestUris()).noneMatch(line -> line.startsWith("POST http://10.0.0.2:8080/"));
        assertThat(sentTo(http, "10.0.0.3", "POST /api/v1/nodes/drain/" + B)).hasSize(1);
    }

    /// A node that names no cluster is not taken for a member, however many of the nodes it lists.
    @Test
    void destroy_addressNamingNoCluster_isNeverSentACommand() {
        var http = new ScriptedDrainHttp(otherConflict(A), notFound(A)).withCluster("failover", A, B)
                                                                       .withHostCluster("10.0.0.2", "", A, B)
                                                                       .withHostDyingAfter("POST /api/v1/nodes/drain/" + A);

        destroy(http, A, B);
        assertThat(http.requestUris()).noneMatch(line -> line.startsWith("POST http://10.0.0.2:8080/"));
        assertThat(sentTo(http, "10.0.0.3", "POST /api/v1/nodes/drain/" + B)).hasSize(1);
    }

    /// The drain was sent once without an answer and the retry was refused; the node is gone, which does not say that
    /// it was drained.
    @Test
    void destroy_nodeGoneAfterADrainOfUnknownAcceptance_isReportedDepartedNotDrained() {
        var http = new ScriptedDrainHttp(drainAccepted(A), notFound(A)).withCluster("failover", A)
                                                                       .withDrainSequence(connectionReset(),
                                                                                          serverError());

        assertThat(destroy(http, A)).isEqualTo(ExitCode.SUCCESS);
        assertThat(stdout()).contains("Node " + A + " departed.")
                  .doesNotContain("Node " + A + " drained.")
                  .contains("Outcome: drained 0, departed 1 (drain not confirmed), held for quorum 0, failed 0");
    }

    /// DRAINING is what an earlier drain leaves too, so it does not show that a shutdown sent without an answer was
    /// accepted.
    @Test
    void destroy_shutdownRefusedOnRetryWhileTheNodeStillDrains_isUnconfirmed() {
        var http = new ScriptedDrainHttp(fromDrainingRefused(A), lifecycle(A, "DRAINING")).withCluster("failover", A)
                                                                                          .withShutdownSequence(timedOut(),
                                                                                                                serverError());

        assertThat(destroy(http, A)).isEqualTo(ExitCode.ERROR);
        assertThat(stderr()).contains("1 of 1 shutdown operations failed").contains("unconfirmed");
    }

    @Test
    void destroy_servingNodeUnidentifiedWithSiblings_doesNotPredictFailedRequests() {
        var http = new ScriptedDrainHttp(drainAccepted(A), notFound(A)).withCluster("failover", A, B);

        destroy(http, A, B);
        assertThat(stderr()).doesNotContain("requests can then fail");
    }

    /// A refused connection proves the first attempt never left, so a refused retry is not explained by it.
    @Test
    void destroy_retryRefusedAfterARefusedConnection_isAFailure() {
        var http = new ScriptedDrainHttp(drainAccepted(A), notFound(A)).withCluster("failover", A)
                                                                       .withDrainSequence(connectionRefused(),
                                                                                          serverError());

        assertThat(destroy(http, A)).isEqualTo(ExitCode.ERROR);
    }

    @Test
    void destroy_deadRecordedEndpointAndAnotherClusterAtTheFallbacks_isRefusedWithNothingDrained() {
        var http = new ScriptedDrainHttp(drainAccepted(A), notFound(A)).withCluster("other", A, B)
                                                                       .withDeadHost("10.0.0.1");

        assertThat(performDestroy(http)).isEqualTo(ExitCode.ERROR);
        assertThat(http.requestUris()).noneMatch(line -> line.startsWith("POST "));
        assertThat(providerCalls).hasValue(0);
        assertThat(stderr()).contains("http://10.0.0.1:8080: ")
                  .contains("http://10.0.0.2:8080: it names cluster 'other'")
                  .contains("http://10.0.0.3:8080: it names cluster 'other'");
    }

    @Test
    void destroy_deadRecordedEndpointAndThisClusterAtAFallback_drainsThroughTheFallback() {
        var http = new ScriptedDrainHttp(drainAccepted(A), notFound(A)).withCluster("failover", A)
                                                                       .withDeadHost("10.0.0.1");

        assertThat(performDestroy(http)).isEqualTo(ExitCode.SUCCESS);
        assertThat(sentTo(http, "10.0.0.2", "GET /api/v1/cluster/status")).isNotEmpty();
        assertThat(sentTo(http, "10.0.0.2", "POST /api/v1/nodes/drain/" + A)).hasSize(1);
    }

    /// The rule does not depend on where the address came from: the recorded endpoint is asked too.
    @Test
    void destroy_recordedEndpointServingAnotherCluster_isSkippedForASiblingOfThisOne() {
        var http = new ScriptedDrainHttp(drainAccepted(A), notFound(A)).withCluster("failover", A)
                                                                       .withHostCluster("10.0.0.1", "other", A);

        assertThat(performDestroy(http)).isEqualTo(ExitCode.SUCCESS);
        assertThat(http.requestUris()).noneMatch(line -> line.startsWith("POST http://10.0.0.1:8080/"));
        assertThat(sentTo(http, "10.0.0.2", "POST /api/v1/nodes/drain/" + A)).hasSize(1);
    }

    /// A node that names no cluster (an older version) is not taken for a member.
    @Test
    void destroy_noAddressNamingItsCluster_isRefusedWithNothingDrained() {
        var http = new ScriptedDrainHttp(drainAccepted(A), notFound(A)).withCluster("", A);

        assertThat(performDestroy(http)).isEqualTo(ExitCode.ERROR);
        assertThat(http.requestUris()).noneMatch(line -> line.startsWith("POST "));
        assertThat(providerCalls).hasValue(0);
        assertThat(stderr()).contains("http://10.0.0.1:8080: it names no cluster");
    }

    /// `--force-undrained` over an identity refusal: what a provider is asked to delete comes from this cluster's own
    /// ledger. The address answers as another cluster and lists its own nodes; none of them reaches a call of any kind.
    @Test
    void destroy_forcedAfterAnotherClusterAnswered_handsTheProviderOnlyThisClustersLedgerAndName() {
        var ledger = BootstrapState.initialState(CLUSTER, "h", "now").withResource(ProvisionedVm.provisionedVm("hetzner",
                                                                                                               "vm-mine",
                                                                                                               "core-source",
                                                                                                               "core"));
        var handed = new ArrayList<BootstrapState>();
        var named = new ArrayList<ClusterName>();

        ClusterDestroyCommand.stateLoader = name -> success(some(ledger));
        ClusterDestroyCommand.resourceCleaner = state -> handed(handed, state);
        ClusterDestroyCommand.sshKeySweeper = (state, name) -> handed(handed, state).onSuccess(_ -> named.add(name));
        ClusterDestroyCommand.vmSweeper = (state, name) -> handed(handed, state).onSuccess(_ -> named.add(name));
        var http = new ScriptedDrainHttp(drainAccepted(A), notFound(A)).withCluster("other", "foreign-a", "foreign-b");

        assertThat(performForcedDestroy(http)).isEqualTo(ExitCode.SUCCESS);
        assertThat(http.requestUris()).noneMatch(line -> line.startsWith("POST ") || line.contains("foreign-"));
        assertThat(handed).isNotEmpty().containsOnly(ledger);
        assertThat(named).containsOnly(CLUSTER);
    }

    @Test
    void destroy_forcedAfterAnotherClusterAnswered_saysTheNameWasNotConfirmedAndNothingWasDrained() {
        var http = new ScriptedDrainHttp(drainAccepted(A), notFound(A)).withCluster("other", A, B);

        assertThat(performForcedDestroy(http)).isEqualTo(ExitCode.SUCCESS);
        assertThat(stdout()).contains("The cluster did not confirm its name 'failover'").contains("NOTHING was drained");
    }

    /// With no address left that serves this cluster, the request object goes back to the one it had proved, so no
    /// command reaches the last address it asked.
    @Test
    void destroy_everySiblingForeignMidDestroy_noCommandReachesThem() {
        var http = new ScriptedDrainHttp(otherConflict(A), notFound(A)).withCluster("failover", A, B)
                                                                       .withHostCluster("10.0.0.2", "other", A, B)
                                                                       .withHostCluster("10.0.0.3", "other", A, B)
                                                                       .withHostDyingAfter("POST /api/v1/nodes/drain/" + A);

        assertThat(destroy(http, A, B)).isEqualTo(ExitCode.ERROR);
        assertThat(http.requestUris()).noneMatch(line -> line.startsWith("POST http://10.0.0.2:8080/"));
        assertThat(http.requestUris()).noneMatch(line -> line.startsWith("POST http://10.0.0.3:8080/"));
    }

    /// A registry entry renamed by hand has no ledger under its new name, so a forced destroy knows of no machine.
    /// It must not call that a destroyed cluster, and the entry has to survive for the old name to be restored.
    @Test
    void destroy_forcedWithNoLedgerUnderThisName_saysNothingWasDeletedAndKeepsTheEntry() {
        var removed = new ArrayList<ClusterName>();

        ClusterDestroyCommand.stateLoader = name -> success(none());
        ClusterDestroyCommand.registryRemover = (registry, name) -> {
            removed.add(name);

            return success(registry);
        };
        var http = new ScriptedDrainHttp(drainAccepted(A), notFound(A)).withCluster("oldname", A);

        assertThat(performForcedDestroy(http)).isEqualTo(ExitCode.ERROR);
        assertThat(providerCalls).hasValue(0);
        assertThat(removed).isEmpty();
        assertThat(stderr()).contains("NOTHING was deleted").contains("restore the old name");
        // The provider is never queried here, so the text must not read as a search that came back empty: an operator who
        // believes it removes the entry with --keep-resources and loses the only pointer to servers still running.
        assertThat(stderr()).contains("this machine has no record of the cluster's servers")
                  .contains("the provider was not asked")
                  .contains("Check the provider console for its servers before --keep-resources")
                  .doesNotContain("no server was found");
        assertThat(stdout()).doesNotContain("destroyed successfully");
    }

    /// The cleanup deletes the ledger before the registry entry is removed, so a re-run after a failed save looks like
    /// a renamed entry: it is refused the same way, and `--keep-resources` is what removes the entry.
    @Test
    void destroy_rerunAfterAFailedRegistrySave_isRefusedUntilKeepResourcesRemovesTheEntry() {
        var removed = new ArrayList<ClusterName>();

        ClusterDestroyCommand.stateLoader = name -> success(none());
        ClusterDestroyCommand.registryRemover = (registry, name) -> {
            removed.add(name);

            return success(registry);
        };
        var gone = new ScriptedDrainHttp(drainAccepted(A), notFound(A)).withDeadHost("10.0.0.1");
        var keepResources = new ClusterDestroyCommand();

        keepResources.setForceUndrained(true);
        keepResources.setKeepResources(true);
        assertThat(performForcedDestroy(gone)).isEqualTo(ExitCode.ERROR);
        assertThat(removed).isEmpty();
        assertThat(stderr()).contains("already gone").contains("--keep-resources");
        assertThat(perform(keepResources, gone)).isEqualTo(ExitCode.SUCCESS);
        assertThat(removed).containsExactly(CLUSTER);
        assertThat(providerCalls).hasValue(0);
        assertThat(stdout()).doesNotContain("VMs are deleted");
    }

    /// #4531 — the name-confirmed path: the cluster answers and is drained, and this machine has no ledger. Nothing says
    /// what it rented, so nothing is looked for at the provider; the registry entry is the pointer that must survive.
    @Test
    void destroy_confirmedNameWithNoLedger_keepsTheEntryAndExitsNonZero() {
        var removed = new ArrayList<ClusterName>();

        ClusterDestroyCommand.stateLoader = name -> success(none());
        ClusterDestroyCommand.registryRemover = (registry, name) -> {
            removed.add(name);

            return success(registry);
        };
        var http = new ScriptedDrainHttp(drainAccepted(A), notFound(A)).withCluster("failover", A);

        assertThat(performDestroy(http)).isEqualTo(4);
        assertThat(providerCalls).hasValue(0);
        assertThat(removed).isEmpty();
        assertThat(stderr()).contains("no bootstrap ledger")
                  .contains("NOTHING was looked for or deleted at the provider")
                  .contains("aether-cluster=failover")
                  .contains("tools/cloud-reaper.sh --cluster failover")
                  .contains("aether cluster destroy --cluster failover --yes --force-undrained --keep-resources");
        assertThat(stdout()).doesNotContain("destroyed successfully")
                  .contains("Registry entry: KEPT")
                  .doesNotContain("then retry");
    }

    /// #4531 — a ledger that records nothing and names no Hetzner source gives the destroy nothing to search, and a
    /// second run would read the same ledger.
    @Test
    void destroy_emptyLedgerWithNothingToSearch_keepsTheEntryAndAdvisesNoRetry() {
        var removed = new ArrayList<ClusterName>();
        var ledger = BootstrapState.initialState(CLUSTER, "h", "now");

        ClusterDestroyCommand.stateLoader = name -> success(some(ledger));
        ClusterDestroyCommand.registryRemover = (registry, name) -> {
            removed.add(name);

            return success(registry);
        };
        var http = new ScriptedDrainHttp(drainAccepted(A), notFound(A)).withCluster("failover", A);

        assertThat(performDestroy(http)).isEqualTo(4);
        assertThat(removed).isEmpty();
        assertThat(providerCalls).hasValue(0);
        assertThat(stderr()).contains("NOTHING was looked for or deleted at the provider")
                  .contains("aether cluster destroy --cluster failover --yes --force-undrained --keep-resources");
        assertThat(stdout()).contains("Registry entry: KEPT").doesNotContain("then retry");
    }

    /// The control for the two above: while the ledger is there and can be worked through, a second run can succeed
    /// and the summary says so.
    @Test
    void destroy_cleanupFailedWithItsLedger_advisesTheRetry() {
        var ledger = BootstrapState.initialState(CLUSTER, "h", "now").withResource(ProvisionedVm.provisionedVm("hetzner",
                                                                                                               "vm-mine",
                                                                                                               "core-source",
                                                                                                               "core"));
        List<Result<Option<BootstrapState>>> loads = List.of(success(some(ledger)),
                                                             Causes.cause("torn ledger").result());

        ClusterDestroyCommand.resourceCleaner = state -> Causes.cause("api error").result();
        for (var load : loads) {
            out.reset();
            ClusterDestroyCommand.stateLoader = name -> load;
            var http = new ScriptedDrainHttp(drainAccepted(A), notFound(A)).withCluster("failover", A);

            assertThat(performDestroy(http)).isEqualTo(4);
            assertThat(stdout()).contains("then retry 'aether cluster destroy --cluster failover --yes'");
        }
    }

    /// The control for the test above: with `--keep-resources` the operator has said what happens to the resources, so
    /// the same destroy succeeds and removes the entry.
    @Test
    void destroy_confirmedNameWithNoLedger_keepResources_removesTheEntry() {
        var removed = new ArrayList<ClusterName>();

        ClusterDestroyCommand.stateLoader = name -> success(none());
        ClusterDestroyCommand.registryRemover = (registry, name) -> {
            removed.add(name);

            return success(registry);
        };
        var command = new ClusterDestroyCommand();

        command.setKeepResources(true);
        assertThat(perform(command, new ScriptedDrainHttp(drainAccepted(A), notFound(A)).withCluster("failover", A))).isEqualTo(ExitCode.SUCCESS);
        assertThat(removed).containsExactly(CLUSTER);
        assertThat(providerCalls).hasValue(0);
    }

    private static Result<Unit> handed(List<BootstrapState> handed, BootstrapState state) {
        handed.add(state);

        return Result.unitResult();
    }
}
