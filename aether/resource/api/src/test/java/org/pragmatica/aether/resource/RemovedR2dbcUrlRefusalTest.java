// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.

package org.pragmatica.aether.resource;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.resource.SharedPoolFixtures.FakeConnector;
import org.pragmatica.aether.resource.SharedPoolFixtures.FakeShareableFactory;
import org.pragmatica.aether.resource.db.DatabaseConnectorConfig;
import org.pragmatica.aether.resource.db.DatasourceConnectionProvider;
import org.pragmatica.aether.resource.db.RemovedDatasourceKeys;
import org.pragmatica.aether.slice.ProvisioningContext;
import org.pragmatica.config.ConfigService;
import org.pragmatica.config.ConfigurationProvider;
import org.pragmatica.config.ProviderBasedConfigService;
import org.pragmatica.config.source.TomlConfigSource;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.resource.SharedPoolFixtures.TIMEOUT;

/// #3927 (C-3927-1 part 2): `r2dbc_url` was removed with the R2DBC transport. A datasource section that still sets it is
/// refused with the named cause `RemovedConfigKey` on every loader a node ships (the slice composite, the global
/// `ConfigService`, and the datasource connection provider), never bound and silently ignored.
class RemovedR2dbcUrlRefusalTest {
    private static final String CAUSE_NAME = "RemovedConfigKey";

    private static final String DB = "[db]\nname = \"db\"\nasync_url = \"postgresql://u:p@h:5432/d\"\n";

    private static final String WITH_REMOVED_KEY = DB + "r2dbc_url = \"r2dbc:postgresql://h:5432/d\"\n";

    private final FakeShareableFactory inner = new FakeShareableFactory();

    private final ResourceFactory<FakeConnector, DatabaseConnectorConfig> factory = new ResourceFactory<>() {
        @Override
        public Class<FakeConnector> resourceType() {
            return FakeConnector.class;
        }

        @Override
        public Class<DatabaseConnectorConfig> configType() {
            return DatabaseConnectorConfig.class;
        }

        @Override
        public Promise<FakeConnector> provision(DatabaseConnectorConfig config) {
            return Promise.success(inner.newPool());
        }
    };

    @BeforeEach
    @AfterEach
    void clearGlobalConfigService() {
        ConfigService.clear();
    }

    private static ConfigurationProvider provider(String toml) {
        return ConfigurationProvider.builder()
                                    .withSource(TomlConfigSource.tomlConfigSource(toml)
                                                                .unwrap())
                                    .build();
    }

    private Result<FakeConnector> provideThroughComposite(String toml) {
        var context = ProvisioningContext.provisioningContext()
                                         .withExtension(ConfigurationProvider.class, provider(toml))
                                         .withExtension(String.class, "slice-a");

        return SpiResourceProvider.spiResourceProvider(List.of(factory), (_, _) -> Result.success(null))
                                  .provide(FakeConnector.class, "db", context)
                                  .await(TIMEOUT);
    }

    private static String chain(Cause cause) {
        var names = new StringBuilder();

        for (var current = cause; current != null; current = current.source().or((Cause) null)) {
            names.append(current.getClass().getSimpleName()).append('/').append(current.message()).append('|');
        }

        return names.toString();
    }

    private static void assertRefusedByName(String chain) {
        assertThat(chain).contains(CAUSE_NAME)
                         .contains("r2dbc_url")
                         .contains("removed")
                         .contains("async_url")
                         .contains("jdbc_url");
    }

    @Test
    void compositeLoader_validConfigWithoutTheKey_provisions() {
        assertThat(provideThroughComposite(DB).isSuccess()).isTrue();
    }

    @Test
    void compositeLoader_r2dbcUrl_isRefused_byName() {
        var result = provideThroughComposite(WITH_REMOVED_KEY);

        assertThat(result.isFailure()).as("r2dbc_url must not be accepted").isTrue();
        result.onFailure(cause -> assertRefusedByName(chain(cause)));
    }

    @Test
    void globalConfigService_r2dbcUrl_isRefused_byName() {
        ConfigService.setInstance(ProviderBasedConfigService.providerBasedConfigService(provider(WITH_REMOVED_KEY)));

        var result = RemovedDatasourceKeys.loadFromConfigService("db", DatabaseConnectorConfig.class);

        assertThat(result.isFailure()).as("r2dbc_url must not be accepted").isTrue();
        result.onFailure(cause -> assertRefusedByName(chain(cause)));
    }

    @Test
    void globalConfigService_validConfigWithoutTheKey_binds() {
        ConfigService.setInstance(ProviderBasedConfigService.providerBasedConfigService(provider(DB)));

        assertThat(RemovedDatasourceKeys.loadFromConfigService("db", DatabaseConnectorConfig.class).isSuccess()).isTrue();
    }

    @Test
    void datasourceConnectionProvider_r2dbcUrl_isRefused_byName() {
        ConfigService.setInstance(ProviderBasedConfigService.providerBasedConfigService(provider(WITH_REMOVED_KEY)));

        var result = DatasourceConnectionProvider.datasourceConnectionProvider()
                                                 .connector("db")
                                                 .await(TIMEOUT);

        assertThat(result.isFailure()).as("r2dbc_url must not be accepted").isTrue();
        result.onFailure(cause -> assertRefusedByName(chain(cause)));
    }
}
