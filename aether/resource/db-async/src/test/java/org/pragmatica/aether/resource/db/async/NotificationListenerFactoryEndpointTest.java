// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.resource.db.async;

import java.io.DataInputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.portbind.HeldPort;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.resource.db.DatabaseConnectorConfig.databaseConnectorConfigBuilder;

/// #769 consumer-level pin: the plain Connectible of a notification listener must be built from the effective
/// (override-resolved) host/port/database of `DatabaseConnectorConfig`. The Connectible hides what it was built from, so
/// the pin is behavioural: the discrete host does not resolve and the discrete port is closed, so only the async_url
/// override reaches the test's endpoint, and the database of the override is read off the startup message it receives.
/// Goes red if `DatabaseConnectorConfig`'s override-precedence fix (#769) is reverted.
class NotificationListenerFactoryEndpointTest {
    private static final int ACCEPT_TIMEOUT_MILLIS = 10_000;
    private static final TimeSpan GUARD = TimeSpan.fromDuration(Duration.ofSeconds(10));

    @Test
    void provisionWith_withAsyncUrlOverride_connectsToTheOverrideHostPortDatabase() throws IOException {
        try (var endpoint = HeldPort.tcp(50, InetAddress.getLoopbackAddress())) {
            var config = databaseConnectorConfigBuilder().withName("listener-override")
                                                       .withHost("discrete-host.invalid")
                                                       .withPort(1)
                                                       .withDatabase("discrete-db")
                                                       .withAsyncUrl("postgresql://127.0.0.1:" + endpoint.getLocalPort()
                                                                     + "/override-db")
                                                       .withUsername("u")
                                                       .withPassword("p")
                                                       .build()
                                                       .unwrap();

            var provisioning = NotificationListenerFactory.provisionWith(config, List.of("c"));
            var startup = startupMessageReceivedBy(endpoint);

            assertThat(startup).as("the override endpoint received a startup message").contains("override-db");
            assertThat(startup).as("the discrete database was not used").doesNotContain("discrete-db");
            assertThat(provisioning.await(GUARD).isFailure()).as("the endpoint never answers, so the provision fails").isTrue();
        }
    }

    private static String startupMessageReceivedBy(ServerSocket endpoint) throws IOException {
        endpoint.setSoTimeout(ACCEPT_TIMEOUT_MILLIS);

        try (Socket connection = endpoint.accept()) {
            return readStartupMessage(connection);
        }
    }

    private static String readStartupMessage(Socket connection) throws IOException {
        var in = new DataInputStream(connection.getInputStream());
        var body = new byte[in.readInt() - Integer.BYTES];

        in.readFully(body);

        return new String(body, StandardCharsets.UTF_8);
    }
}
