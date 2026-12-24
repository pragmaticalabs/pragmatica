// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.lang.reflect.Method;
import java.io.IOException;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.function.Consumer;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import org.pragmatica.aether.config.AppHttpConfig;
import org.pragmatica.aether.config.HttpProtocol;
import org.pragmatica.aether.config.SliceConfig;
import org.pragmatica.aether.environment.DiscoveryProvider;
import org.pragmatica.aether.environment.EnvironmentIntegration;
import org.pragmatica.aether.environment.PeerInfo;
import org.pragmatica.aether.metrics.ComprehensiveSnapshotCollector;
import org.pragmatica.aether.node.deployment.DeploymentWiring;
import org.pragmatica.aether.node.AetherNode.StartStage;
import org.pragmatica.aether.node.health.CoreSwimHealthDetector;
import org.pragmatica.aether.resource.ResourceProvider;
import org.pragmatica.aether.slice.SliceRuntime;
import org.pragmatica.aether.worker.metrics.WorkerMetricsAggregator;
import org.pragmatica.config.ConfigService;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.dht.DHTConfig;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.net.tcp.TlsConfig;
import org.pragmatica.net.tcp.security.CertificateProvider;
import org.pragmatica.net.tcp.security.CertificateRenewalScheduler;
import org.pragmatica.net.tcp.security.SelfSignedCertificateProvider;
import org.pragmatica.testlogging.LogCapture;

import org.apache.logging.log4j.Level;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.fail;
import static org.pragmatica.net.tcp.NodeAddress.nodeAddress;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// #4273 (C-4273-STICKY): a `stop()` racing `start()` leaves nothing running once the start settles, and (C-LC-R1) the stop waits for
/// the teardown of a component it found starting within its stop step's bound, or names it as torn down late. One test per interleaving: the stop claimed after the start passed its stop-claim gate but before any component started; the
/// stop claimed while a component is starting (the snapshot collector, the certificate renewal scheduler and the deployment wiring, each
/// held inside its start window); the stop after the start resolved; the stop before the formation effects and while they run.
///
/// "Running" per component, each through an existing observation: the management and app HTTP listeners (a TCP connect to their
/// port), the cluster node's transport (its UDP port cannot be bound by another socket), the snapshot collector and the worker metrics
/// aggregator (the last of their own started/stopped log lines), the slice invoker (`SliceRuntime.trySliceInvoker`) and the periodic
/// tasks (`PeriodicTasks.armedCount`), the certificate renewal scheduler and the deployment wiring (the last of their own started/stopped
/// log lines). Discovery registration: the register/deregister calls a recording provider saw; the startup banner: its own log line.
class AetherNodeStartStopRaceTest {
    private static final long STOP_RETURN_BOUND_MS = AetherNode.STOP_BUDGET.millis() + 10_000L;
    private static final long START_SETTLE_BOUND_MS = 20_000L;
    private static final Duration LOGGED_BOUND = Duration.ofSeconds(30);
    private static final String NODE_STARTING = "Starting Aether node ";
    private static final String COLLECTOR_STARTED = "Comprehensive snapshot collection started";
    private static final String COLLECTOR_STOPPED = "Comprehensive snapshot collection stopped";
    private static final String AGGREGATOR_STARTED = "Started per-slice metrics broadcaster";
    private static final String AGGREGATOR_STOPPED = "Stopped per-slice metrics broadcaster";
    private static final String FORMATION_COMPLETE = "cluster formation complete";
    private static final String BANNER_DISCOVERY = "|  Discovery:";
    private static final String FORMED_HELD = "Start stage FORMED held";
    private static final String ELECTION_KICK_HELD = "Start stage ELECTION_KICK held";
    private static final String REGISTER = "registerSelf";
    private static final String REGISTERED = "Registered self with discovery provider";
    private static final String CERT_RENEWAL_STARTED = "Certificate renewal scheduler started";
    private static final String CERT_RENEWAL_STOPPED = "Certificate renewal scheduler stopped";
    private static final String WIRING_STARTED = "Deployment wiring started";
    private static final String WIRING_STOPPED = "Deployment wiring stopped";
    private static final String FORMATION_REFUSED = "Formation side effects refused or withdrawn by a stop";
    private static final Duration NO_BANNER_WINDOW = Duration.ofSeconds(3);
    private static final byte[] CLUSTER_SECRET = "start-stop-race-cluster-secret".getBytes(StandardCharsets.UTF_8);
    private static final String DEREGISTER = "deregisterSelf";
    private static final String APP_HTTP_LOGGER = "org.pragmatica.aether.http";
    private static final String APP_HTTP_STOPPED = "App HTTP server stopped";
    private static final String INVOKER_LOGGER = "org.pragmatica.aether.invoke";
    private static final String INVOKER_STOPPING = "Stopping SliceInvoker";
    private static final String DEREGISTER_THREW = "the discovery provider threw on deregister";
    private static final String REGISTRATION_REFUSED = "Failed to register with discovery";
    private static final Cause NOT_SUPPORTED = Causes.cause("the discovery provider refused the call");
    /// How long a stop is watched not to pass the step that owes a teardown; under every step bound, so the release lands inside it.
    private static final Duration HELD_WINDOW = Duration.ofSeconds(1);

    @TempDir
    Path tempDir;

    private AetherNode node;
    private int managementPort;
    private int appHttpPort;
    private int clusterPort;
    private final List<CountDownLatch> holds = new ArrayList<>();
    private final List<LogCapture> captures = new ArrayList<>();
    private LogCapture nodeLog;
    private LogCapture collectorLog;
    private LogCapture aggregatorLog;
    private final List<String> registrationCalls = new CopyOnWriteArrayList<>();
    private Supplier<Promise<Unit>> registration = Promise::unitPromise;
    private Supplier<Promise<Unit>> deregistration = Promise::unitPromise;
    private Supplier<Promise<Unit>> watchingStop = Promise::unitPromise;

    @AfterEach
    void tearDown() {
        holds.forEach(CountDownLatch::countDown);
        Option.option(node).onPresent(built -> built.stop()
                                                    .await(timeSpan(STOP_RETURN_BOUND_MS).millis()));
        captures.forEach(LogCapture::close);
        ConfigService.clear();
        ResourceProvider.clear();
    }

    /// Stop claimed after `start()` read the stop claim (the gate), before any component started: the start fails with
    /// `StartAfterStop` and starts nothing. (A stop before the `start()` call itself is `AetherNodeStopJoinTest#start_afterStop_failsNamingTheNode`.)
    @Test
    @Timeout(value = 120, unit = SECONDS)
    void stop_beforeAnyComponentStarted_startFailsAndNothingRuns() {
        boot();
        var release = hold(StartStage.COMPONENTS);
        var start = startAsync();

        awaitLogged(nodeLog, NODE_STARTING);

        var stopped = stopWithinBound();

        release.countDown();

        var started = settled(start);

        assertThat(stopped.isSuccess()).as("control: the stop succeeds").isTrue();
        assertNothingRuns();
        assertThat(started.isFailure()).as("a start whose components a stop claimed first fails").isTrue();
        started.onFailure(cause -> assertThat(cause).as("the start fails as a start after stop")
                                                    .isInstanceOf(AetherNode.StartAfterStop.class));
    }

    /// Stop claimed while the snapshot collector is starting (its start has run, its start step has not finished): `stop()` returns
    /// within its bound while the start is still held, and once the start is released and settles no component is left running.
    @Test
    @Timeout(value = 120, unit = SECONDS)
    void stop_whileAComponentIsStarting_returnsWithoutWaitingAndNothingRunsAfterTheStart() {
        boot();
        var release = hold(StartStage.SNAPSHOT_COLLECTOR);
        var start = startAsync();

        awaitLogged(collectorLog, COLLECTOR_STARTED);

        var stopped = stopWithinBound();

        assertThat(release.getCount()).as("the stop returned while the start was still held").isEqualTo(1L);
        release.countDown();
        settled(start);

        assertThat(stopped.isSuccess()).as("control: the stop succeeds").isTrue();
        assertNothingRuns();
    }

    /// Stop after the start resolved: everything the start started is stopped (today's path).
    @Test
    @Timeout(value = 120, unit = SECONDS)
    void stop_afterStarted_stopsEverything() {
        boot();
        node.start()
            .await(timeSpan(30).seconds())
            .onFailure(cause -> fail("start must succeed: " + cause.message()));

        assertThat(accepts(managementPort)).as("control: the management server listens").isTrue();
        assertThat(accepts(appHttpPort)).as("control: the app HTTP server listens").isTrue();
        assertThat(udpBound(clusterPort)).as("control: the cluster transport holds its port").isTrue();
        assertThat(lastLifecycle(collectorLog, COLLECTOR_STARTED, COLLECTOR_STOPPED)).as("control: the snapshot collector runs")
                                                                                     .isEqualTo(COLLECTOR_STARTED);

        assertThat(node.stop().await(timeSpan(STOP_RETURN_BOUND_MS).millis()).isSuccess()).as("control: the stop succeeds").isTrue();

        assertNothingRuns();
    }

    /// Stop claimed while the formation effects are starting (held after the in-process effects, before the discovery registration): once
    /// the start settles and those effects' step has finished, its finish step deregistered the node, after the registration.
    @Test
    @Timeout(value = 120, unit = SECONDS)
    void stop_whileFormationResolves_leavesTheNodeDeregistered() {
        boot(Option.some(discoveryEnvironment()));
        var release = hold(StartStage.FORMED);
        var start = startAsync();

        awaitLogged(nodeLog, FORMED_HELD);

        var stopped = stopWithinBound();

        assertThat(release.getCount()).as("the stop returned while the start was still held").isEqualTo(1L);
        release.countDown();
        settled(start);
        // The startup banner runs after the formation side effects, in the same detached step.
        awaitLogged(nodeLog, BANNER_DISCOVERY);

        assertThat(stopped.isSuccess()).as("control: the stop succeeds").isTrue();
        assertThat(registrationCalls).as("control: the registration ran inside the starting window, and a deregister followed")
                                     .contains(REGISTER, DEREGISTER);
        assertThat(registrationCalls.getLast()).as("no registration lands after the stop's deregister: %s", registrationCalls)
                                               .isEqualTo(DEREGISTER);
    }

    /// Stop claimed while the certificate renewal scheduler is starting (a node with a certificate provider; its start has run, its start
    /// step has not finished): `stop()` returns while the start is held, and once the start settles the scheduler was stopped, by the
    /// start's finish step (the stop only marked it).
    @Test
    @Timeout(value = 120, unit = SECONDS)
    void stop_whileCertRenewalIsStarting_theStartTearsTheSchedulerDown() {
        boot(Option.none(), Option.some(certificateProvider()));
        var certLog = capture(LogCapture.capture(CertificateRenewalScheduler.class, Level.INFO, true));
        var release = hold(StartStage.CERT_RENEWAL);
        var start = startAsync();

        awaitLogged(certLog, CERT_RENEWAL_STARTED);

        var stopped = stopWithinBound();

        assertThat(release.getCount()).as("the stop returned while the start was still held").isEqualTo(1L);
        release.countDown();

        var started = settled(start);

        assertThat(stopped.isSuccess()).as("control: the stop succeeds").isTrue();
        assertThat(started.isFailure()).as("a start a stop interrupted fails").isTrue();
        assertThat(lastLifecycle(certLog, CERT_RENEWAL_STARTED, CERT_RENEWAL_STOPPED)).as("the certificate renewal scheduler was stopped after the release")
                                                                                     .isEqualTo(CERT_RENEWAL_STOPPED);
    }

    /// Stop claimed while the deployment wiring is starting (its start has run, its start step has not finished): `stop()` returns while
    /// the start is held, and once the start settles the wiring was stopped, by the start's finish step (the stop only marked it).
    @Test
    @Timeout(value = 120, unit = SECONDS)
    void stop_whileDeploymentWiringIsStarting_theStartTearsTheWiringDown() {
        boot();
        var wiringLog = capture(LogCapture.capture(DeploymentWiring.class, Level.INFO, true));
        var release = hold(StartStage.DEPLOYMENT_WIRING);
        var start = startAsync();

        awaitLogged(wiringLog, WIRING_STARTED);

        var stopped = stopWithinBound();

        assertThat(release.getCount()).as("the stop returned while the start was still held").isEqualTo(1L);
        release.countDown();

        var started = settled(start);

        assertThat(stopped.isSuccess()).as("control: the stop succeeds").isTrue();
        assertThat(started.isFailure()).as("a start a stop interrupted fails").isTrue();
        assertThat(lastLifecycle(wiringLog, WIRING_STARTED, WIRING_STOPPED)).as("the deployment wiring was stopped after the release")
                                                                           .isEqualTo(WIRING_STOPPED);
    }

    /// Stop claimed once formation resolved and before any formation effect ran (formation resolving late, after the stop): once the
    /// start settles and the formation effects' step has finished, none of them ran: no election kick (observed through the released
    /// [StartStage#ELECTION_KICK] hold, whose line prints only when the kick runs), no discovery registration and no startup banner (the
    /// event-loop metrics registration sits in the same refused step and never runs under QUIC; see the PR's effect table).
    @Test
    @Timeout(value = 120, unit = SECONDS)
    void stop_beforeFormationEffects_noFormationEffectRuns() {
        boot(Option.some(discoveryEnvironment()));
        var release = hold(StartStage.FORMATION);

        hold(StartStage.ELECTION_KICK).countDown();
        var start = startAsync();

        awaitLoggedContaining(nodeLog, FORMATION_COMPLETE);

        var stopped = stopWithinBound();

        assertThat(release.getCount()).as("the stop returned while the start was still held").isEqualTo(1L);
        release.countDown();
        settled(start);
        awaitLogged(nodeLog, FORMATION_REFUSED);

        assertThat(stopped.isSuccess()).as("control: the stop succeeds").isTrue();
        assertThat(logged(nodeLog, ELECTION_KICK_HELD)).as("no election kick runs after a stop that came before the formation effects")
                                                       .isFalse();
        assertThat(registrationCalls).as("no discovery registration runs after a stop that came before the formation effects")
                                     .doesNotContain(REGISTER);
        await().during(NO_BANNER_WINDOW)
               .atMost(NO_BANNER_WINDOW.plusSeconds(2))
               .untilAsserted(() -> assertThat(logged(nodeLog, BANNER_DISCOVERY)).as("no startup banner prints after a stop that came before the formation effects")
                                                                                 .isFalse());
    }

    /// C-LC-R1: a stop whose management server step finds the server starting waits, inside that step's bound, for the teardown the start
    /// owes: no later step runs before the release, and the stop resolves clean with the listener down.
    @Test
    @Timeout(value = 120, unit = SECONDS)
    void stop_whileTheManagementServerIsStarting_waitsForItsTeardownWithinTheStepsBound() {
        boot();
        var appHttpLog = capture(LogCapture.capture(APP_HTTP_LOGGER, Level.INFO, true));
        var invokerLog = capture(LogCapture.capture(INVOKER_LOGGER, Level.INFO, true));
        var release = hold(StartStage.MANAGEMENT_SERVER);
        var start = startAsync();

        awaitLogged(nodeLog, held(StartStage.MANAGEMENT_SERVER));

        var stop = stopAsync();

        awaitLogged(appHttpLog, APP_HTTP_STOPPED);
        assertNotLoggedDuringTheHold(invokerLog, INVOKER_STOPPING, "the step after the listeners ran while the management server was still starting");
        release.countDown();

        var report = reportOf(stop);

        assertThat(accepts(managementPort)).as("the management server listens on %d after the stop resolved", managementPort).isFalse();
        assertThat(report.failures()).as("the stop's failures").isEmpty();
        assertThat(settled(start).isFailure()).as("a start a stop interrupted fails").isTrue();
        assertNothingRuns();
    }

    /// C-LC-R1: a teardown that outlasts its stop step's bound is never silent: the stop resolves with that step's failure naming the
    /// component as torn down late, and the teardown's outcome is logged once the start lets it run.
    @ParameterizedTest(name = "{0}")
    @CsvSource({"SNAPSHOT_COLLECTOR, Node components, snapshot collector",
                "CERT_RENEWAL, Node components, certificate renewal scheduler",
                "FORMED, Node components, formation effects",
                "DEPLOYMENT_WIRING, Deployment wiring, deployment wiring",
                "MANAGEMENT_SERVER, Management server, management server"})
    @Timeout(value = 120, unit = SECONDS)
    void stop_whoseStepBoundEndsBeforeTheStart_namesTheComponentLate_andItsOutcomeIsLogged(StartStage stage, String step, String component) {
        boot(Option.some(discoveryEnvironment()), Option.some(certificateProvider()));
        var stopLog = capture(LogCapture.capture(NodeStopSequence.class, Level.INFO, true));
        var release = hold(stage);
        var start = startAsync();

        awaitLogged(nodeLog, held(stage));

        var report = reportOf(stopAsync());

        assertThat(release.getCount()).as("the stop returned while the start was still held").isEqualTo(1L);
        assertThat(report.failures()).as("the step that owes the teardown names %s as torn down late", component)
                                     .anySatisfy(failure -> assertThat(failure.describe()).startsWith(step + ": ")
                                                                                         .contains(component + " is torn down late"));
        assertThat(logged(stopLog, component + " was torn down late")).as("control: no late outcome before the release").isFalse();

        release.countDown();
        settled(start);
        awaitLogged(stopLog, component + " was torn down late");
        assertThat(accepts(managementPort)).as("the management server listens on %d after the late teardown", managementPort).isFalse();
    }

    /// #4329: a stop that finds the SWIM failure detector starting (its port bound, its protocol not built yet) waits, inside the components'
    /// bound, for the teardown the start owes: no later step runs before the release, and the port is free when the stop resolves.
    @Test
    @Timeout(value = 120, unit = SECONDS)
    void stop_whileTheSwimDetectorIsStarting_waitsForItsPortToBeReleased() {
        boot();
        var invokerLog = capture(LogCapture.capture(INVOKER_LOGGER, Level.INFO, true));
        var reached = new CountDownLatch(1);
        var release = holdSwimStart(reached);
        var start = startAsync();

        awaitReached(reached);

        var swimPort = swimDetector().swimPort();

        assertThat(udpBound(swimPort)).as("control: the held start has bound the SWIM port %d", swimPort).isTrue();

        var stop = stopAsync();

        assertNotLoggedDuringTheHold(invokerLog, INVOKER_STOPPING, "the step after the components ran while the SWIM detector was still starting");
        release.countDown();

        var report = reportOf(stop);

        assertThat(udpBound(swimPort)).as("the SWIM port %d is bound after the stop resolved", swimPort).isFalse();
        assertThat(report.failures()).as("the stop's failures").isEmpty();
        settled(start);
    }

    /// #4329: a SWIM start that outlasts the components' bound is never silent: the report names the detector as torn down late, and the
    /// outcome of its teardown is logged once the start lets it run.
    @Test
    @Timeout(value = 120, unit = SECONDS)
    void stop_whoseBoundEndsBeforeTheSwimStart_namesTheDetectorLate_andItsOutcomeIsLogged() {
        boot();
        var stopLog = capture(LogCapture.capture(NodeStopSequence.class, Level.INFO, true));
        var reached = new CountDownLatch(1);
        var release = holdSwimStart(reached);
        var start = startAsync();

        awaitReached(reached);

        var swimPort = swimDetector().swimPort();
        var report = reportOf(stopAsync());

        assertThat(release.getCount()).as("the stop returned while the SWIM start was still held").isEqualTo(1L);
        assertThat(report.failures()).as("the components' step names the SWIM detector as torn down late")
                                     .anySatisfy(failure -> assertThat(failure.describe()).startsWith("Node components: ")
                                                                                         .contains("SWIM failure detector is torn down late"));
        release.countDown();
        settled(start);
        awaitLogged(stopLog, "SWIM failure detector was torn down late");
        assertThat(udpBound(swimPort)).as("the SWIM port %d is bound after the late teardown", swimPort).isFalse();
    }

    /// C-LC-R1: the formation effects' withdrawal (the discovery deregistration) settles before the stop resolves when the start is
    /// released inside the step's bound.
    @Test
    @Timeout(value = 120, unit = SECONDS)
    void stop_whileTheFormationEffectsAreStarting_resolvesOnlyAfterTheirWithdrawal() {
        var report = stopReleasedDuringTheFormationEffects();

        assertThat(registrationCalls).as("the withdrawal ran before the stop resolved").containsExactly(REGISTER, DEREGISTER);
        assertThat(report.failures()).as("the stop's failures").isEmpty();
    }

    /// C-LC-R1: a teardown that throws inside its step's bound is that step's failure in the report.
    @Test
    @Timeout(value = 120, unit = SECONDS)
    void stop_whileTheFormationEffectsAreStarting_reportsAThrowingWithdrawal() {
        deregistration = AetherNodeStartStopRaceTest::throwingDeregistration;

        var report = stopReleasedDuringTheFormationEffects();

        assertThat(registrationCalls).as("control: the withdrawal ran").contains(DEREGISTER);
        assertThat(report.failures()).as("the throwing teardown is in the report")
                                     .anySatisfy(failure -> assertThat(failure.describe()).startsWith("Node components: ")
                                                                                         .contains(DEREGISTER_THREW));
    }

    /// A provider that refuses both calls (every cloud node today: nothing sets `selfServerId`): this node was never registered, so the failed
    /// deregistration, returned or thrown, is logged with its cause and the stop's report is clean.
    @ParameterizedTest(name = "deregistration throws: {0}")
    @ValueSource(booleans = {false, true})
    @Timeout(value = 120, unit = SECONDS)
    void stop_ofANodeDiscoveryNeverRegistered_logsTheFailedDeregistration_andReportsClean(boolean throwing) {
        registration = NOT_SUPPORTED::promise;
        deregistration = throwing
                         ? AetherNodeStartStopRaceTest::throwingDeregistration
                         : NOT_SUPPORTED::promise;

        var stopLog = capture(LogCapture.capture(NodeStopSequence.class, Level.INFO, true));
        var report = stopOnceRegistrationLogged(REGISTRATION_REFUSED);

        assertThat(registrationCalls).as("control: both calls were made").containsExactly(REGISTER, DEREGISTER);
        assertThat(report.failures()).as("the stop's failures").isEmpty();
        assertThat(logged(stopLog, "Discovery deregistration failed")).as("the failure is logged").isTrue();
    }

    /// The other side of the row above: a registration that succeeded, then a refused deregistration, leaves the node registered, so the
    /// report carries it under the component's name.
    @Test
    @Timeout(value = 120, unit = SECONDS)
    void stop_ofARegisteredNode_reportsTheFailedDeregistration_underItsComponent() {
        deregistration = NOT_SUPPORTED::promise;

        var report = stopOnceRegistrationLogged(REGISTERED);

        assertThat(registrationCalls).as("control: both calls were made").containsExactly(REGISTER, DEREGISTER);
        assertThat(report.failures()).as("the failed deregistration is in the report, by name").singleElement()
                                     .satisfies(failure -> assertThat(failure.describe()).startsWith("Node components: ")
                                                                                         .contains("formation effects")
                                                                                         .contains(NOT_SUPPORTED.message()));
    }

    /// No wait in the stop is unbounded: a provider whose `stopWatching` never resolves is cut at the step's bound and named.
    @Test
    @Timeout(value = 120, unit = SECONDS)
    void stop_whoseDiscoveryWatchingNeverStops_returnsWithinItsBound_andNamesIt() {
        var neverStopped = Promise.<Unit> promise();

        watchingStop = () -> neverStopped;

        var report = stopOnceRegistrationLogged(REGISTERED);

        assertThat(report.failures()).as("the wait that was cut is in the report, by name").singleElement()
                                     .satisfies(failure -> assertThat(failure.describe()).startsWith("Node components: ")
                                                                                         .contains("discovery watching is torn down late"));
    }

    /// Boots with the discovery environment, waits for the registration's outcome (the line it logs), then stops.
    private StopReport stopOnceRegistrationLogged(String outcome) {
        boot(Option.some(discoveryEnvironment()));

        var start = startAsync();

        awaitLogged(nodeLog, outcome);
        assertThat(settled(start).isSuccess()).as("control: the start succeeds").isTrue();

        return reportOf(stopAsync());
    }

    private StopReport stopReleasedDuringTheFormationEffects() {
        boot(Option.some(discoveryEnvironment()));
        var appHttpLog = capture(LogCapture.capture(APP_HTTP_LOGGER, Level.INFO, true));
        var release = hold(StartStage.FORMED);

        startAsync();
        awaitLogged(nodeLog, FORMED_HELD);

        var stop = stopAsync();

        awaitLogged(collectorLog, COLLECTOR_STOPPED);
        assertNotLoggedDuringTheHold(appHttpLog, APP_HTTP_STOPPED, "the listeners' step ran while the formation effects were still starting");
        release.countDown();

        return reportOf(stop);
    }

    private static Promise<Unit> throwingDeregistration() {
        throw new IllegalStateException(DEREGISTER_THREW);
    }

    private static String held(StartStage stage) {
        return "Start stage " + stage + " held";
    }

    private static void assertNotLoggedDuringTheHold(LogCapture capture, String prefix, String description) {
        await().during(HELD_WINDOW)
               .atMost(HELD_WINDOW.plusSeconds(1))
               .untilAsserted(() -> assertThat(logged(capture, prefix)).as(description).isFalse());
    }

    private CompletableFuture<Result<StopReport>> stopAsync() {
        return CompletableFuture.supplyAsync(() -> node.stop().await(timeSpan(STOP_RETURN_BOUND_MS).millis()));
    }

    private static StopReport reportOf(CompletableFuture<Result<StopReport>> stop) {
        return stop.join()
                   .onFailure(cause -> fail("the stop must resolve with a report: " + cause.message()))
                   .unwrap();
    }

    private static boolean logged(LogCapture capture, String prefix) {
        return capture.messages()
                      .stream()
                      .anyMatch(message -> message.startsWith(prefix));
    }

    private void assertNothingRuns() {
        assertThat(accepts(managementPort)).as("the management server does not listen on %d", managementPort).isFalse();
        assertThat(accepts(appHttpPort)).as("the app HTTP server does not listen on %d", appHttpPort).isFalse();
        assertThat(udpBound(clusterPort)).as("the cluster transport does not hold port %d", clusterPort).isFalse();
        assertThat(lastLifecycle(collectorLog, COLLECTOR_STARTED, COLLECTOR_STOPPED)).as("the snapshot collector does not run")
                                                                                     .isNotEqualTo(COLLECTOR_STARTED);
        assertThat(lastLifecycle(aggregatorLog, AGGREGATOR_STARTED, AGGREGATOR_STOPPED)).as("the worker metrics aggregator does not run")
                                                                                        .isNotEqualTo(AGGREGATOR_STARTED);
        assertThat(SliceRuntime.trySliceInvoker().isPresent()).as("no slice invoker is installed").isFalse();
        assertThat(node.periodicTasks().armedCount()).as("no periodic task is armed").isZero();
    }

    private CountDownLatch hold(StartStage stage) {
        var release = new CountDownLatch(1);

        holds.add(release);
        node.holdStart(stage, release);

        return release;
    }

    /// Holds the node's SWIM start between its bind and its protocol, through the detector's own #1308 test seam.
    private CountDownLatch holdSwimStart(CountDownLatch reached) {
        var release = new CountDownLatch(1);
        Supplier<Result<Unit>> hook = () -> heldSwimStart(reached, release);

        holds.add(release);
        Result.lift(() -> openedMethod(CoreSwimHealthDetector.class, "afterBindForTest", Supplier.class).invoke(swimDetector(), hook)).unwrap();

        return release;
    }

    private static Result<Unit> heldSwimStart(CountDownLatch reached, CountDownLatch release) {
        reached.countDown();
        awaitReached(release);

        return Result.unitResult();
    }

    private static void awaitReached(CountDownLatch latch) {
        assertThat(Result.lift(() -> latch.await(60, SECONDS)).unwrap()).as("the latch is counted down within 60 s").isTrue();
    }

    private CoreSwimHealthDetector swimDetector() {
        return (CoreSwimHealthDetector) Result.lift(() -> openedMethod(node.getClass(), "swimHealthDetector").invoke(node)).unwrap();
    }

    private static Method openedMethod(Class<?> owner, String name, Class<?>... parameters) throws NoSuchMethodException {
        var method = owner.getDeclaredMethod(name, parameters);

        method.setAccessible(true);

        return method;
    }

    private CompletableFuture<Result<Unit>> startAsync() {
        return CompletableFuture.supplyAsync(() -> node.start().await(timeSpan(START_SETTLE_BOUND_MS).millis()));
    }

    /// The stop runs on its own thread, so a stop that waits on the held start fails this bound instead of blocking the test.
    private Result<StopReport> stopWithinBound() {
        var stop = CompletableFuture.supplyAsync(() -> node.stop().await(timeSpan(STOP_RETURN_BOUND_MS).millis()));

        try {
            return stop.get(STOP_RETURN_BOUND_MS, TimeUnit.MILLISECONDS);
        } catch (Exception notReturned) {
            return fail("stop() did not return within " + STOP_RETURN_BOUND_MS + " ms while the start was held: " + notReturned);
        }
    }

    private static Result<Unit> settled(CompletableFuture<Result<Unit>> start) {
        try {
            return start.get(START_SETTLE_BOUND_MS + 5_000L, TimeUnit.MILLISECONDS);
        } catch (Exception notSettled) {
            return fail("start() did not settle: " + notSettled);
        }
    }

    private static void awaitLogged(LogCapture capture, String prefix) {
        await().atMost(LOGGED_BOUND)
               .until(() -> capture.messages()
                                   .stream()
                                   .anyMatch(message -> message.startsWith(prefix)));
    }

    private static void awaitLoggedContaining(LogCapture capture, String fragment) {
        await().atMost(LOGGED_BOUND)
               .until(() -> capture.messages()
                                   .stream()
                                   .anyMatch(message -> message.contains(fragment)));
    }

    private static String lastLifecycle(LogCapture capture, String started, String stopped) {
        return capture.messages()
                      .stream()
                      .filter(message -> message.startsWith(started) || message.startsWith(stopped))
                      .reduce((_, later) -> later)
                      .map(message -> message.startsWith(started)
                                      ? started
                                      : stopped)
                      .orElse(stopped);
    }

    private static boolean accepts(int port) {
        try (var socket = new Socket()) {
            socket.connect(new InetSocketAddress("localhost", port), 500);

            return true;
        } catch (IOException refused) {
            return false;
        }
    }

    private static boolean udpBound(int port) {
        try (var socket = new DatagramSocket(new InetSocketAddress("localhost", port))) {
            return false;
        } catch (IOException inUse) {
            return true;
        }
    }

    private void boot() {
        boot(Option.none());
    }

    private void boot(Option<EnvironmentIntegration> environment) {
        boot(environment, Option.none());
    }

    private void boot(Option<EnvironmentIntegration> environment, Option<CertificateProvider> certificateProvider) {
        var self = NodeId.nodeId("start-stop-race-" + UUID.randomUUID()).unwrap();

        managementPort = ClusterTestPorts.freeTcpAndUdpPort();
        appHttpPort = ClusterTestPorts.freeTcpAndUdpPort();
        clusterPort = ClusterTestPorts.freeClusterPort();
        node = AetherNode.aetherNode(config(self, environment, certificateProvider), () -> {})
                         .onFailure(cause -> fail("boot must succeed: " + cause.message()))
                         .unwrap();
        nodeLog = capture(LogCapture.capture(node.getClass(), Level.INFO, true));
        collectorLog = capture(LogCapture.capture(ComprehensiveSnapshotCollector.class, Level.INFO, true));
        aggregatorLog = capture(LogCapture.capture(WorkerMetricsAggregator.class, Level.DEBUG, true));
    }

    private LogCapture capture(LogCapture capture) {
        captures.add(capture);

        return capture;
    }

    private AetherNodeConfig config(NodeId self, Option<EnvironmentIntegration> environment, Option<CertificateProvider> certificateProvider) {
        var selfInfo = NodeInfo.nodeInfo(self, nodeAddress("localhost", clusterPort).unwrap());

        return AetherNodeConfig.builder()
                               .self(self)
                               .coreNodes(List.of(selfInfo))
                               .managementPort(managementPort)
                               .sliceConfig(SliceConfig.sliceConfig())
                               .artifactRepo(DHTConfig.FULL)
                               .coreMax(1)
                               .appHttp(AppHttpConfig.appHttpConfig(appHttpPort))
                               .tls(Option.none())
                               .quicTls(TlsConfig.selfSignedMutual())
                               .certificateProvider(certificateProvider)
                               .configProvider(Option.none())
                               .environment(environment)
                               .managementHttpProtocol(HttpProtocol.H1)
                               .storageConfig(HermeticStorage.writableNodeStorageIn(tempDir))
                               .build();
    }

    private static CertificateProvider certificateProvider() {
        return SelfSignedCertificateProvider.selfSignedCertificateProvider(CLUSTER_SECRET)
                                            .onFailure(cause -> fail("the certificate provider must build: " + cause.message()))
                                            .unwrap();
    }

    /// An environment whose only provider is a discovery provider recording the register and deregister calls it receives, in order.
    private EnvironmentIntegration discoveryEnvironment() {
        return EnvironmentIntegration.environmentIntegration(Option.none(),
                                                             Option.none(),
                                                             Option.none(),
                                                             Option.some(RecordingDiscovery.recordingDiscovery(registrationCalls,
                                                                                                               registration,
                                                                                                               deregistration,
                                                                                                               watchingStop)));
    }

    private record RecordingDiscovery(List<String> calls,
                                      Supplier<Promise<Unit>> registration,
                                      Supplier<Promise<Unit>> deregistration,
                                      Supplier<Promise<Unit>> watchingStop) implements DiscoveryProvider {
        static RecordingDiscovery recordingDiscovery(List<String> calls,
                                                     Supplier<Promise<Unit>> registration,
                                                     Supplier<Promise<Unit>> deregistration,
                                                     Supplier<Promise<Unit>> watchingStop) {
            return new RecordingDiscovery(calls, registration, deregistration, watchingStop);
        }

        @Override
        public Promise<List<PeerInfo>> discoverPeers() {
            return Promise.success(List.of());
        }

        @Override
        public Promise<Unit> watchPeers(Consumer<List<PeerInfo>> onChange) {
            return Promise.unitPromise();
        }

        @Override
        public Promise<Unit> stopWatching() {
            return watchingStop.get();
        }

        @Override
        public Promise<Unit> registerSelf(PeerInfo self) {
            calls.add(REGISTER);

            return registration.get();
        }

        @Override
        public Promise<Unit> deregisterSelf() {
            calls.add(DEREGISTER);

            return deregistration.get();
        }
    }
}
