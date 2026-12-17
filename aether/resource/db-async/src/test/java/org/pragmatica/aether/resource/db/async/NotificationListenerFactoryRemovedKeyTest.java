// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.

package org.pragmatica.aether.resource.db.async;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.slice.PgNotificationConfig;
import org.pragmatica.config.ConfigService;
import org.pragmatica.config.ConfigurationProvider;
import org.pragmatica.config.ProviderBasedConfigService;
import org.pragmatica.config.source.TomlConfigSource;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.io.TimeSpan;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/// #3927 (C-3927-1 part 2): the notification listener resolves its datasource section through the global
/// `ConfigService`; `r2dbc_url` there is refused by name like on every other datasource loader, never bound and ignored.
class NotificationListenerFactoryRemovedKeyTest {
    private static final String DB = "[db]\nname = \"db\"\nasync_url = \"postgresql://u:p@h:5432/d\"\n";

    @BeforeEach
    @AfterEach
    void clearGlobalConfigService() {
        ConfigService.clear();
    }

    @Test
    void provision_r2dbcUrlInDatasourceSection_isRefusedByName() {
        var provider = ConfigurationProvider.builder()
                                            .withSource(TomlConfigSource.tomlConfigSource(DB + "r2dbc_url = \"r2dbc:postgresql://h:5432/d\"\n")
                                                                        .unwrap())
                                            .build();
        ConfigService.setInstance(ProviderBasedConfigService.providerBasedConfigService(provider));

        var result = new NotificationListenerFactory().provision(PgNotificationConfig.pgNotificationConfig("db", List.of("ch1")))
                                                      .await(TimeSpan.timeSpan(5).seconds());

        assertThat(result.isFailure()).as("r2dbc_url must not be accepted").isTrue();
        result.onFailure(cause -> assertThat(chain(cause)).contains("RemovedConfigKey")
                                                          .contains("r2dbc_url")
                                                          .contains("removed")
                                                          .contains("async_url")
                                                          .contains("jdbc_url"));
    }

    private static String chain(Cause cause) {
        var names = new StringBuilder();

        for (var current = cause; current != null; current = current.source().or((Cause) null)) {
            names.append(current.getClass().getSimpleName()).append('/').append(current.message()).append('|');
        }

        return names.toString();
    }
}
