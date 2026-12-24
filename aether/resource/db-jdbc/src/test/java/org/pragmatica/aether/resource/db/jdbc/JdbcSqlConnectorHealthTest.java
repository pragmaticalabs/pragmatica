// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.resource.db.jdbc;

import java.io.IOException;
import java.sql.DriverManager;
import java.time.Duration;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.postgresql.ds.PGSimpleDataSource;
import org.pragmatica.aether.resource.ResourceHealth;
import org.pragmatica.aether.resource.db.DatabaseConnectorConfig;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.testing.PollUntil;
import org.pragmatica.testing.UnresponsivePostgres;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.resource.db.DatabaseConnectorConfig.databaseConnectorConfigBuilder;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// What the factory's health check answers when the server accepts the connection and does not serve it. The probe has a
/// connection of its own, so these need neither a real database nor a pool that ever opened a connection.
@Timeout(60)
class JdbcSqlConnectorHealthTest {
    private static final TimeSpan GUARD = timeSpan(30).seconds();
    private static final Duration PROBE_ENDS_WITHIN = Duration.ofSeconds(7);
    private static final Duration SOCKET_CLOSED_WITHIN = Duration.ofSeconds(2);

    private int previousLoginTimeout;

    /// Every Hikari pool in the JVM sets this global. With it set, the PostgreSQL driver connects on a thread of its own,
    /// where a probe that gave up could not reach the connection it left behind.
    @BeforeEach
    void loginTimeoutAsHikariLeavesIt() {
        previousLoginTimeout = DriverManager.getLoginTimeout();
        DriverManager.setLoginTimeout(30);
    }

    @AfterEach
    void restoreLoginTimeout() {
        DriverManager.setLoginTimeout(previousLoginTimeout);
    }

    private static Promise<ResourceHealth> health(UnresponsivePostgres server) {
        return health(server, "");
    }

    private static Promise<ResourceHealth> health(UnresponsivePostgres server, String urlParameters) {
        return new JdbcSqlConnectorFactory().health(JdbcSqlConnector.jdbcSqlConnector(config(server, urlParameters), new PGSimpleDataSource()));
    }

    private static DatabaseConnectorConfig config(UnresponsivePostgres server, String urlParameters) {
        return databaseConnectorConfigBuilder().withJdbcUrl("jdbc:postgresql://" + server.host() + ":" + server.port() + "/db" + urlParameters)
                                               .withUsername("user")
                                               .withPassword("password")
                                               .build()
                                               .unwrap();
    }

    @Test
    void health_serverAcceptsButNeverAnswers_isUnhealthyWithinTheLimitAndLeavesNoConnection() throws IOException {
        try (var server = UnresponsivePostgres.silent()) {
            var started = System.nanoTime();
            var health = health(server).await(GUARD).unwrap();
            var took = Duration.ofNanos(System.nanoTime() - started);

            assertThat(health).isInstanceOf(ResourceHealth.Unhealthy.class);
            assertThat(took).isLessThan(PROBE_ENDS_WITHIN);
            assertThat(server.accepted()).as("connections the probe opened").isPositive();
            PollUntil.pollUntil(server::open, open -> open == 0, SOCKET_CLOSED_WITHIN)
                     .assertMet("the probe's connection closed once the probe gave up");
        }
    }

    /// A parameter of the URL wins over the same one in the driver's properties.
    @Test
    void health_urlSetsItsOwnTimeoutsAndServerNeverAnswers_leavesNoConnection() throws IOException {
        try (var server = UnresponsivePostgres.silent()) {
            var health = health(server, "?loginTimeout=30&socketTimeout=0").await(GUARD).unwrap();

            assertThat(health).isInstanceOf(ResourceHealth.Unhealthy.class);
            assertThat(server.accepted()).as("connections the probe opened").isPositive();
            PollUntil.pollUntil(server::open, open -> open == 0, SOCKET_CLOSED_WITHIN)
                     .assertMet("the probe's connection closed once the probe gave up");
        }
    }

    @Test
    void health_serverHasTooManyClients_isHealthy() throws IOException {
        try (var server = UnresponsivePostgres.refusing("53300", "sorry, too many clients already")) {
            var health = health(server).await(GUARD).unwrap();

            assertThat(health).isInstanceOf(ResourceHealth.Healthy.class);
        }
    }

    @Test
    void health_serverRefusesForAnotherReason_isUnhealthyWithTheServersCause() throws IOException {
        try (var server = UnresponsivePostgres.refusing("57P03", "the database system is starting up")) {
            var health = health(server).await(GUARD).unwrap();

            assertThat(health).isInstanceOfSatisfying(ResourceHealth.Unhealthy.class,
                                                      unhealthy -> assertThat(unhealthy.cause().message()).contains("the database system is starting up"));
        }
    }
}
