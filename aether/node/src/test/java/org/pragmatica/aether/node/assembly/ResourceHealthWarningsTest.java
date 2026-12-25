// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.assembly;

import java.io.IOException;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import org.pragmatica.aether.resource.HealthRequirement;
import org.pragmatica.aether.resource.ProvisionedResource;
import org.pragmatica.aether.resource.ResourceHealth;
import org.pragmatica.aether.resource.ResourceHealthMonitor;
import org.pragmatica.aether.resource.ResourceHolder;
import org.pragmatica.aether.resource.db.DatabaseConnectorConfig;
import org.pragmatica.aether.resource.db.async.AsyncSqlConnectorFactory;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.testing.UnresponsivePostgres;
import org.pragmatica.utility.warning.OperatorWarning;
import org.pragmatica.utility.warning.OperatorWarningCode;
import org.pragmatica.utility.warning.OperatorWarningSink;

import org.junit.jupiter.api.Test;

import static org.pragmatica.aether.resource.db.DatabaseConnectorConfig.databaseConnectorConfigBuilder;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.assertj.core.api.Assertions.assertThat;


/// #3943: the warning pair an operator reads. Every opened warning is closed, whether the resource answers again or its
/// slices let it go. The resources are fakes; the monitor that reports the changes is the real one.
class ResourceHealthWarningsTest {
    private static final NodeId SELF = NodeId.nodeId("node-1").unwrap();
    private static final String SUBJECT = "node-1/database.main";

    private static final ResourceHealth DEAD = ResourceHealth.Unhealthy.unhealthy(Causes.cause("connection refused"));

    private static final ResourceHealth ALIVE = ResourceHealth.Healthy.healthy();
    private static final TimeSpan GUARD = timeSpan(30).seconds();

    private final BlockingQueue<OperatorWarning> raised = new LinkedBlockingQueue<>();
    private final Map<String, ResourceHealth> answers = new ConcurrentHashMap<>();
    private volatile List<ProvisionedResource> open = List.of();

    private final ResourceHealthMonitor monitor = ResourceHealthMonitor.resourceHealthMonitor(() -> open,
                                                                                              ResourceHealthWarnings.resourceHealthWarnings(SELF,
                                                                                                                                            OperatorWarningSink.handingOffTo(raised::add)),
                                                                                              Clock.systemUTC());

    @Test
    void changed_unhealthyThenHealthy_raisesThePair() throws InterruptedException {
        open = List.of(resource("a", "orders", "billing"));
        failAll("a");
        var warning = next();

        assertThat(warning.code()).isEqualTo(OperatorWarningCode.RESOURCE_UNHEALTHY);
        assertThat(warning.subject()).isEqualTo(SUBJECT);
        assertThat(warning.message()).contains("sql", "database.main", "billing, orders", "connection refused");
        answers.put("a", ALIVE);
        monitor.tick();
        var recovery = next();

        assertThat(recovery.code()).isEqualTo(OperatorWarningCode.RESOURCE_HEALTHY);
        assertThat(recovery.subject()).isEqualTo(SUBJECT);
        assertThat(recovery.message()).contains("answers again");
        assertNoMore();
    }

    /// The event is served by `GET /api/events`; an exception's text can name hosts and users, so it stays in the node's log.
    @Test
    void changed_failureCarriesAnExceptionText_eventCarriesTheClientText() throws InterruptedException {
        var cause = Causes.fromThrowable(new IOException("db-internal-7 refused user admin"));

        open = List.of(resource("a", "orders"));
        failAll(ResourceHealth.Unhealthy.unhealthy(cause), "a");
        assertThat(next().message()).contains("sql",
                                              "database.main",
                                              "orders",
                                              cause.clientMessage())
                  .doesNotContain("db-internal-7");
    }

    /// PostgreSQL quotes what it refused in the MESSAGE of its error. The refusal here takes the async connector's own
    /// health path, so the cause is the one a node gets.
    @Test
    void changed_serverRefusesTheLogin_eventCarriesNoServerText() throws IOException, InterruptedException {
        try (var server = UnresponsivePostgres.refusing("28000",
                                                        "no pg_hba.conf entry for host \"10.20.30.40\", user \"alice\", database \"payroll\"")) {
            var factory = new AsyncSqlConnectorFactory();
            var connector = factory.provision(config(server)).await(GUARD).unwrap();
            var health = factory.health(connector).await(GUARD).unwrap();

            assertThat(health).isInstanceOfSatisfying(ResourceHealth.Unhealthy.class,
                                                      unhealthy -> assertThat(unhealthy.cause().message()).contains("10.20.30.40",
                                                                                                                    "alice",
                                                                                                                    "payroll"));
            open = List.of(resource("a", "orders"));
            failAll(health, "a");
            assertThat(next().message()).contains("database.main", "FATAL: SQLSTATE=28000")
                      .doesNotContain("10.20.30.40", "alice", "payroll", "pg_hba");
            connector.stop().await(GUARD).unwrap();
        }
    }

    @Test
    void changed_releasedWhileUnhealthy_closesTheWarning() throws InterruptedException {
        open = List.of(resource("a", "orders"));
        failAll("a");
        assertThat(next().code()).isEqualTo(OperatorWarningCode.RESOURCE_UNHEALTHY);
        open = List.of();
        monitor.tick();
        var recovery = next();

        assertThat(recovery.code()).isEqualTo(OperatorWarningCode.RESOURCE_HEALTHY);
        assertThat(recovery.subject()).isEqualTo(SUBJECT);
        assertThat(recovery.message()).contains("was released");
        assertNoMore();
    }

    @Test
    void changed_twoResourcesOfOneSection_recoverOnceAfterTheLast() throws InterruptedException {
        open = List.of(resource("a", "orders"), resource("b", "billing"));
        failAll("a", "b");
        assertThat(List.of(next().code(), next().code())).containsOnly(OperatorWarningCode.RESOURCE_UNHEALTHY);
        answers.put("a", ALIVE);
        monitor.tick();
        assertNoMore();
        answers.put("b", ALIVE);
        monitor.tick();
        assertThat(next().code()).isEqualTo(OperatorWarningCode.RESOURCE_HEALTHY);
        assertNoMore();
    }

    private static DatabaseConnectorConfig config(UnresponsivePostgres server) {
        return databaseConnectorConfigBuilder().withAsyncUrl("postgresql://" + server.host()
                                                            + ":" + server.port()
                                                            + "/payroll")
                                             .withUsername("alice")
                                             .withPassword("password")
                                             .build()
                                             .unwrap();
    }

    private void failAll(String... ids) {
        failAll(DEAD, ids);
    }

    private void failAll(ResourceHealth failure, String... ids) {
        List.of(ids).forEach(id -> answers.put(id, failure));
        IntStream.range(0, ResourceHealthMonitor.FAILURES_TO_UNHEALTHY).forEach(_ -> monitor.tick());
    }

    private OperatorWarning next() throws InterruptedException {
        var warning = raised.poll(10, TimeUnit.SECONDS);

        assertThat(warning).as("a warning is raised").isNotNull();

        return warning;
    }

    /// The hand-off keeps the order, so a warning raised after the awaited one would follow it at once.
    private void assertNoMore() throws InterruptedException {
        assertThat(raised.poll(200, TimeUnit.MILLISECONDS)).isNull();
    }

    private ProvisionedResource resource(String id, String... slices) {
        return ProvisionedResource.provisionedResource(id,
                                                       "sql",
                                                       List.of(slices)
                                                           .stream()
                                                           .map(slice -> ResourceHolder.resourceHolder(slice,
                                                                                                       "database.main",
                                                                                                       HealthRequirement.WARN))
                                                           .toList(),
                                                       () -> Promise.success(answers.getOrDefault(id, ALIVE)));
    }
}
