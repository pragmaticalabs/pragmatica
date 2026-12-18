// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.ember;

import org.pragmatica.aether.ember.EmberConfig.EmberConfigError.RenamedKey;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;


/// #2385: Forge's API port is read from `forge_port`. The old `dashboard_port` key has no alias (pre-GA) and is
/// refused at load with a typed error naming the new key: ignoring it would silently run Forge on the default port.
class EmberConfigForgePortTest {
    @Test
    void loadFromString_forgePort_isReadFromCluster() {
        assertThat(EmberConfig.loadFromString("[cluster]\nforge_port = 8988\n").unwrap().forgePort()).isEqualTo(8988);
    }

    /// The invalid LB port is a backstop: were `withForgePort` to drop its value, validation would stop on `lb_port`
    /// instead, so neither outcome starts a cluster.
    @Test
    void ember_withForgePort_isTheForgePortThatIsValidated() {
        Ember.cluster(3)
             .withForgePort(0)
             .withLb(0)
             .start()
             .onSuccess(instance -> fail("forge port 0 must refuse the start, started " + instance))
             .onFailure(cause -> assertThat(cause.message()).contains("forge_port"));
    }

    @Test
    void loadFromString_forgePortAbsent_defaultsTo8888() {
        assertThat(EmberConfig.loadFromString("[cluster]\nnodes = 3\n").unwrap().forgePort()).isEqualTo(8888);
        assertThat(EmberConfig.DEFAULT_FORGE_PORT).isEqualTo(8888);
    }

    @Test
    void loadFromString_dashboardPort_isRefusedNamingForgePort() {
        EmberConfig.loadFromString("[cluster]\nnodes = 3\ndashboard_port = 8988\n")
                   .onSuccess(config -> fail("dashboard_port must refuse the load, loaded " + config))
                   .onFailure(cause -> assertThat(cause).isEqualTo(new RenamedKey("cluster", "dashboard_port", "forge_port")))
                   .onFailure(cause -> assertThat(cause.message()).contains("dashboard_port")
                                                                  .contains("forge_port"));
    }

    @Test
    void loadFromString_dashboardPortBesideForgePort_isStillRefused() {
        EmberConfig.loadFromString("[cluster]\nforge_port = 8988\ndashboard_port = 8988\n")
                   .onSuccess(config -> fail("a leftover dashboard_port must refuse the load, loaded " + config))
                   .onFailure(cause -> assertThat(cause).isInstanceOf(RenamedKey.class));
    }

    @Test
    void loadFromString_dashboardPortOutsideCluster_isNotTheRenamedKey() {
        assertThat(EmberConfig.loadFromString("[lb]\ndashboard_port = 8988\n").unwrap().forgePort()).isEqualTo(8888);
    }

    @Test
    void loadFromString_invalidForgePort_namesForgePort() {
        EmberConfig.loadFromString("[cluster]\nforge_port = 70000\n")
                   .onSuccess(config -> fail("forge_port = 70000 must refuse the load, loaded " + config))
                   .onFailure(cause -> assertThat(cause.message()).contains("forge_port"));
        EmberConfig.loadFromString("[cluster]\nmanagement_port = 5150\nforge_port = 5150\n")
                   .onSuccess(config -> fail("equal management_port and forge_port must refuse the load, loaded " + config))
                   .onFailure(cause -> assertThat(cause.message()).contains("forge_port"));
    }

    /// C-DEL-1218 (3): Forge has no embedded H2. Today `[database] enabled = true` loads and starts nothing, so the
    /// setting is silently ignored; the load refuses it instead and names the key.
    @Test
    void loadFromString_databaseEnabledTrue_isRefused() {
        EmberConfig.loadFromString("[cluster]\nnodes = 3\n\n[database]\nenabled = true\n")
                   .onSuccess(config -> fail("[database] enabled = true must refuse the load, loaded " + config))
                   .onFailure(cause -> assertThat(cause.message()).contains("enabled")
                                                                  .contains("H2"));
    }

    @Test
    void loadFromString_databasePersistent_isRefused() {
        EmberConfig.loadFromString("[cluster]\nnodes = 3\n\n[database]\npersistent = true\n")
                   .onSuccess(config -> fail("[database] persistent must refuse the load, loaded " + config))
                   .onFailure(cause -> assertThat(cause.message()).contains("persistent")
                                                                  .contains("H2"));
    }

    @Test
    void loadFromString_databaseInitScript_isRefused() {
        EmberConfig.loadFromString("[cluster]\nnodes = 3\n\n[database]\ninit_script = \"schema.sql\"\n")
                   .onSuccess(config -> fail("[database] init_script must refuse the load, loaded " + config))
                   .onFailure(cause -> assertThat(cause.message()).contains("init_script")
                                                                  .contains("H2"));
    }

    /// The refusal is of the H2 keys only (#1047): the `[database]` section is also the datasource record, whose
    /// `name`, `port`, `host` and `username` must keep loading, as must `enabled = false`.
    @Test
    void loadFromString_datasourceDatabaseSection_loads() {
        assertThat(EmberConfig.loadFromString("[cluster]\nnodes = 3\n\n[database]\nname = \"app\"\nport = 5432\n"
                                              + "host = \"db.internal\"\nusername = \"app\"\n")
                              .isSuccess()).isTrue();
        assertThat(EmberConfig.loadFromString("[cluster]\nnodes = 3\n\n[database]\nenabled = false\n")
                              .isSuccess()).isTrue();
    }
}
