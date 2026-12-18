// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.resource.db.jooq.async;

import org.junit.jupiter.api.Test;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.aether.resource.db.jooq.JooqConnector;
import org.pragmatica.postgres.net.Connectible;
import org.pragmatica.postgres.net.ConnectibleBuilder;
import org.pragmatica.postgres.net.netty.NettyConnectibleBuilder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.resource.db.DatabaseConnectorConfig.databaseConnectorConfigBuilder;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// #769 consumer-level pin: `AsyncJooqConnectorFactory.connector` must hand the effective (override-resolved)
/// host/port/database of `DatabaseConnectorConfig` to the builder it is given. Goes red if `DatabaseConnectorConfig`'s
/// override-precedence fix (#769) is reverted.
class AsyncJooqConnectorFactoryEndpointTest {
    private static final TimeSpan TIMEOUT = timeSpan(10).seconds();

    @Test
    void connector_withAsyncUrlOverride_appliesTheOverrideHostPortDatabase() {
        var config = databaseConnectorConfigBuilder().withName("db")
                                                   .withHost("discrete-host")
                                                   .withPort(1)
                                                   .withDatabase("discrete-db")
                                                   .withAsyncUrl("postgresql://override-host:6543/override-db")
                                                   .withUsername("u")
                                                   .withPassword("p")
                                                   .build()
                                                   .unwrap();
        var builder = new InspectableBuilder();

        var outcome = AsyncJooqConnectorFactory.connector(config,
                                                          builder,
                                                          AsyncJooqConnectorFactoryEndpointTest::failingConnector)
                                               .await(TIMEOUT);

        var properties = builder.configuration();

        assertThat(outcome.isFailure()).as("assembly stops at the injected failure, nothing connects").isTrue();
        assertThat(properties.hostname()).isEqualTo("override-host");
        assertThat(properties.port()).isEqualTo(6543);
        assertThat(properties.database()).isEqualTo("override-db");
    }

    private static JooqConnector failingConnector(Connectible pool) {
        throw new IllegalStateException("connector failed (injected by the test)");
    }

    private static final class InspectableBuilder extends NettyConnectibleBuilder {
        ConnectibleBuilder.ConnectibleConfiguration configuration() {
            return properties;
        }
    }
}
