// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.resource.db.async;

import java.io.IOException;
import java.time.Duration;

import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.pragmatica.aether.resource.ResourceHealth;
import org.pragmatica.aether.resource.db.DatabaseConnectorConfig;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.postgres.net.netty.NettyConnectibleBuilder;
import org.pragmatica.testing.PollUntil;
import org.pragmatica.testing.UnresponsivePostgres;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.resource.db.DatabaseConnectorConfig.databaseConnectorConfigBuilder;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// What the factory's health check answers when the server accepts the connection and does not serve it. The probe has a
/// connection of its own, so these need neither a real database nor a pool that ever opened a connection.
@Timeout(60)
class ConnectorHealthTest {
    private static final TimeSpan GUARD = timeSpan(30).seconds();
    private static final Duration PROBE_ENDS_WITHIN = Duration.ofSeconds(7);
    private static final Duration SOCKET_CLOSED_WITHIN = Duration.ofSeconds(2);

    enum Factory {
        SQL {
            @Override
            Promise<ResourceHealth> health(UnresponsivePostgres server) {
                return new AsyncSqlConnectorFactory().health(connector(config(server)));
            }
        },
        PG_SQL {
            @Override
            Promise<ResourceHealth> health(UnresponsivePostgres server) {
                return new PgSqlConnectorFactory().health(new PgSqlConnectorFactory.PgSqlConnectorWrapper(connector(config(server))));
            }
        };

        abstract Promise<ResourceHealth> health(UnresponsivePostgres server);
    }

    private static PgAsyncSqlConnector connector(DatabaseConnectorConfig config) {
        var builder = new NettyConnectibleBuilder();

        return PgAsyncSqlConnector.pgAsyncSqlConnector(config, builder.pool(), builder.plain());
    }

    private static DatabaseConnectorConfig config(UnresponsivePostgres server) {
        return databaseConnectorConfigBuilder().withAsyncUrl("postgresql://" + server.host() + ":" + server.port() + "/db")
                                               .withUsername("user")
                                               .withPassword("password")
                                               .build()
                                               .unwrap();
    }

    @ParameterizedTest
    @EnumSource
    void health_serverAcceptsButNeverAnswers_isUnhealthyWithinTheLimitAndLeavesNoConnection(Factory factory) throws IOException {
        try (var server = UnresponsivePostgres.silent()) {
            var started = System.nanoTime();
            var health = factory.health(server).await(GUARD).unwrap();
            var took = Duration.ofNanos(System.nanoTime() - started);

            assertThat(health).isInstanceOf(ResourceHealth.Unhealthy.class);
            assertThat(took).isLessThan(PROBE_ENDS_WITHIN);
            assertThat(server.accepted()).as("connections the probe opened").isPositive();
            PollUntil.pollUntil(server::open, open -> open == 0, SOCKET_CLOSED_WITHIN)
                     .assertMet("the probe's connection closed once the probe gave up");
        }
    }

    @ParameterizedTest
    @EnumSource
    void health_serverHasTooManyClients_isHealthy(Factory factory) throws IOException {
        try (var server = UnresponsivePostgres.refusing("53300", "sorry, too many clients already")) {
            var health = factory.health(server).await(GUARD).unwrap();

            assertThat(health).isInstanceOf(ResourceHealth.Healthy.class);
        }
    }

    @ParameterizedTest
    @EnumSource
    void health_serverRefusesForAnotherReason_isUnhealthyWithTheServersCause(Factory factory) throws IOException {
        try (var server = UnresponsivePostgres.refusing("57P03", "the database system is starting up")) {
            var health = factory.health(server).await(GUARD).unwrap();

            assertThat(health).isInstanceOfSatisfying(ResourceHealth.Unhealthy.class,
                                                      unhealthy -> assertThat(unhealthy.cause().message()).contains("the database system is starting up"));
        }
    }
}
