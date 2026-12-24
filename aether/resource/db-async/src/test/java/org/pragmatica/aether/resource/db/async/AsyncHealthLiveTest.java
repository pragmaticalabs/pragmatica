// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.resource.db.async;

import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import org.pragmatica.aether.resource.ResourceHealth;
import org.pragmatica.aether.resource.db.DatabaseConnectorConfig;
import org.pragmatica.aether.resource.db.PoolConfig;
import org.pragmatica.aether.resource.db.SqlConnector;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.testing.DockerRequirement;
import org.pragmatica.testing.PollUntil;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.testcontainers.containers.PostgreSQLContainer;

import static org.pragmatica.aether.resource.db.DatabaseConnectorConfig.databaseConnectorConfigBuilder;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;


/// The health check against a real PostgreSQL that is killed, revived on the same port, paused and unpaused, while every
/// connection of the pool is leased. Prints how long each answer took.
@Timeout(value = 240, unit = TimeUnit.SECONDS)
class AsyncHealthLiveTest {
    private static final TimeSpan GUARD = timeSpan(30).seconds();
    private static final TimeSpan LEASED_WAIT = timeSpan(2).seconds();
    private static final Duration ANSWER_WITHIN = Duration.ofSeconds(7);
    private static final Duration HEALTHY_AGAIN_WITHIN = Duration.ofSeconds(60);
    private static final Duration POLL_INTERVAL = Duration.ofMillis(200);
    private static final int PROBES = 3;

    /// Keeps the container, and so its mapped port, alive while the server inside it is down.
    private static final String SUPERVISOR = "while true; do [ -f /tmp/down ] || docker-entrypoint.sh postgres; sleep 0.2; done";

    private static final String KILL = "touch /tmp/down && kill -9 $(head -n 1 \"$PGDATA/postmaster.pid\")";

    private final AsyncSqlConnectorFactory factory = new AsyncSqlConnectorFactory();
    private final Promise<Unit> release = Promise.promise();
    private PostgreSQLContainer<?> postgres;
    private SqlConnector connector;

    @AfterEach
    void cleanUp() {
        release.succeed(Unit.unit());
        if (connector != null) {
            factory.close(connector).await(GUARD);
        }

        if (postgres != null) {
            postgres.stop();
        }
    }

    @Test
    void health_databaseKilledRevivedPausedUnpaused_answersForTheServer() {
        startDatabaseAndLeaseThePool();
        assertEveryProbe("healthy", ResourceHealth.Healthy.class);
        inContainer(KILL);
        assertEveryProbe("killed", ResourceHealth.Unhealthy.class);
        inContainer("rm /tmp/down");
        assertHealthyAgain("revived");
        postgres.getDockerClient().pauseContainerCmd(postgres.getContainerId()).exec();
        assertEveryProbe("paused", ResourceHealth.Unhealthy.class);
        postgres.getDockerClient().unpauseContainerCmd(postgres.getContainerId()).exec();
        assertHealthyAgain("unpaused");
    }

    private void startDatabaseAndLeaseThePool() {
        assumeTrue(DockerRequirement.dockerAvailable(), "Docker is required for the live health check");
        postgres = new PostgreSQLContainer<>("postgres:16").withCommand("sh", "-c", SUPERVISOR);
        postgres.start();
        connector = factory.provision(config()).await(GUARD).unwrap();
        var leased = Promise.<Unit> promise();

        Thread.ofVirtual().start(() -> connector.transactional(_ -> holding(leased)));
        assertThat(leased.await(GUARD).isSuccess()).isTrue();
        assertThat(connector.queryOne("SELECT 1 AS n", row -> row.getInt("n")).await(LEASED_WAIT).isFailure()).isTrue();
    }

    private Promise<Unit> holding(Promise<Unit> leased) {
        leased.succeed(Unit.unit());

        return release;
    }

    private DatabaseConnectorConfig config() {
        var pool = PoolConfig.poolConfigBuilder()
                             .withMinConnections(1)
                             .withMaxConnections(1)
                             .withConnectionTimeout(org.pragmatica.lang.parse.TimeSpan.timeSpan("1s").unwrap())
                             .build()
                             .unwrap();

        return databaseConnectorConfigBuilder().withAsyncUrl("postgresql://" + postgres.getHost()
                                                            + ":" + postgres.getMappedPort(5432)
                                                            + "/" + postgres.getDatabaseName())
                                             .withUsername(postgres.getUsername())
                                             .withPassword(postgres.getPassword())
                                             .withPoolConfig(pool)
                                             .build()
                                             .unwrap();
    }

    private void inContainer(String command) {
        var result = Result.lift(Causes::fromThrowable, () -> postgres.execInContainer("sh", "-c", command)).unwrap();

        assertThat(result.getExitCode()).as(result.getStderr()).isZero();
    }

    private void assertEveryProbe(String state, Class<? extends ResourceHealth> expected) {
        IntStream.rangeClosed(1, PROBES).forEach(i -> assertThat(probe(state + " #" + i)).isInstanceOf(expected));
    }

    private void assertHealthyAgain(String state) {
        var report = PollUntil.pollUntil(() -> probe(state),
                                         ResourceHealth.Healthy.class::isInstance,
                                         HEALTHY_AGAIN_WITHIN,
                                         POLL_INTERVAL);

        System.out.println("MEASURED async " + state
                          + ": healthy after " + report.elapsed().toMillis()
                          + " ms, " + report.polls()
                          + " probes");
        assertThat(report.met()).isTrue();
    }

    private ResourceHealth probe(String state) {
        var started = System.nanoTime();
        var health = factory.health(connector).await(GUARD).unwrap();
        var took = elapsed(started);

        System.out.println("MEASURED async " + state + ": " + took.toMillis() + " ms " + health);
        assertThat(took).isLessThan(ANSWER_WITHIN);

        return health;
    }

    private static Duration elapsed(long sinceNanos) {
        return Duration.ofNanos(System.nanoTime() - sinceNanos);
    }
}
