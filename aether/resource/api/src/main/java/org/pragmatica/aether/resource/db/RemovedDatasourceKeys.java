// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.resource.db;

import org.pragmatica.aether.resource.ResourceProvisioningError;
import org.pragmatica.config.ConfigService;
import org.pragmatica.config.ConfigurationProvider;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;

import static org.pragmatica.lang.Result.success;


/// Refuses the datasource keys that were removed with the transport they configured (#3927, C-3927-1 part 2):
/// `r2dbc_url`, the R2DBC transport's URL. [DatabaseConnectorConfig] is not `@StrictKeys` (forge.toml's `[database]`
/// carries Ember's own keys into the same composite), so an unknown key is ignored by the binder; a key that used to
/// mean something must not be, because a section that still sets it would silently connect somewhere other than the
/// operator wrote. The cause is [ResourceProvisioningError.RemovedConfigKey].
///
/// Every datasource loader a node ships calls this before binding: the slice composite and the global
/// [ConfigService] path of the resource provider, and the datasource connection provider's own global path. The
/// composite path reads the file-backed layers only ([ConfigurationProvider#staticKeys()], as [MisplacedPoolScope]
/// does); the global path asks the service for the key.
public final class RemovedDatasourceKeys {
    /// The removed key, as the binder spelled it (a record component `r2dbcUrl` binds to `r2dbc_url`).
    public static final String R2DBC_URL = "r2dbc_url";

    private static final String REPLACEMENT = "Use `async_url` (postgres-async) or `jdbc_url` (JDBC): no R2DBC transport ships (#3927).";

    private RemovedDatasourceKeys() {}

    public static Result<Unit> refuseRemovedKeys(ConfigurationProvider provider, String section) {
        return refuseR2dbcUrl(provider.staticKeys()
                                      .contains(section + "." + R2DBC_URL),
                              section);
    }

    public static Result<Unit> refuseRemovedKeys(ConfigService service, String section, Class<?> configClass) {
        return DatabaseConnectorConfig.class.equals(configClass)
               ? refuseR2dbcUrl(service.getString(section + "." + R2DBC_URL)
                                       .isPresent(),
                                section)
               : success(Unit.unit());
    }

    private static Result<Unit> refuseR2dbcUrl(boolean present, String section) {
        return present
               ? ResourceProvisioningError.removedConfigKey(section, R2DBC_URL, REPLACEMENT)
                                          .result()
               : success(Unit.unit());
    }
}
