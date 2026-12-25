// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.resource.db;

import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.resource.ResourceHealth;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.resource.db.DatabaseConnectorConfig.databaseConnectorConfigBuilder;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// The parts of the health check that need no server.
class ConnectionHealthTest {
    private static final TimeSpan GUARD = timeSpan(30).seconds();

    /// A node out of file descriptors cannot even start an event loop. That is an answer too, not an exception.
    @Test
    void health_probeCannotStart_isUnhealthyWithTheCause() {
        var health = ConnectionHealth.health(ConnectionHealthTest::outOfFileDescriptors).await(GUARD).unwrap();

        assertThat(health).isInstanceOfSatisfying(ResourceHealth.Unhealthy.class,
                                                  unhealthy -> assertThat(unhealthy.cause().message()).contains("too many open files"));
    }

    @Test
    void jdbcProbe_closeFailsAfterAValidAnswer_succeeds() {
        ConnectionHealth.jdbcProbe(ConnectionHealthTest.class,
                                   config("jdbc:postgresql://a/db"),
                                   (_, _) -> validConnectionThatFailsToClose())
                        .await(GUARD)
                        .onFailure(cause -> Assertions.fail(cause.message()));
    }

    /// The PostgreSQL driver waits `connectTimeout` for each host in turn: with the whole limit spent on a dead first
    /// host, the live second one, which the pool would use, is never asked.
    @Test
    void jdbcProbe_urlNamesTwoHosts_leavesTimeForTheSecond() {
        assertThat(urlOpenedFor("jdbc:postgresql://a:1,b:2/db?connectTimeout=60")).endsWith("&connectTimeout=2");
    }

    @Test
    void jdbcProbe_urlNamesOneHost_givesItTheWholeLimit() {
        assertThat(urlOpenedFor("jdbc:postgresql://a:1/db")).endsWith("&connectTimeout=5");
    }

    /// Other drivers read these names in other units, or refuse them.
    @Test
    void jdbcProbe_notPostgres_leavesTheUrlAlone() {
        assertThat(urlOpenedFor("jdbc:mysql://a:1/db")).isEqualTo("jdbc:mysql://a:1/db");
    }

    private static String urlOpenedFor(String configuredUrl) {
        var opened = new AtomicReference<String>();

        ConnectionHealth.jdbcProbe(ConnectionHealthTest.class,
                                   config(configuredUrl),
                                   (url, _) -> openedFor(url, opened))
                        .await(GUARD);

        return opened.get();
    }

    private static Connection openedFor(String url, AtomicReference<String> opened) {
        opened.set(url);

        return validConnectionThatFailsToClose();
    }

    private static Promise<Unit> outOfFileDescriptors() {
        throw new IllegalStateException("too many open files");
    }

    private static Connection validConnectionThatFailsToClose() {
        return (Connection) Proxy.newProxyInstance(ConnectionHealthTest.class.getClassLoader(),
                                                   new Class<?>[] {Connection.class},
                                                   (_, method, _) -> switch (method.getName()) {
                                                       case "isValid" -> true;
                                                       case "close" -> throw new SQLException("close failed");
                                                       default -> throw new UnsupportedOperationException(method.getName());
                                                   });
    }

    private static DatabaseConnectorConfig config(String jdbcUrl) {
        return databaseConnectorConfigBuilder().withJdbcUrl(jdbcUrl)
                                               .withUsername("user")
                                               .withPassword("password")
                                               .build()
                                               .unwrap();
    }
}
