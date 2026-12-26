// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.

package org.pragmatica.aether.config;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

class ConfigLoaderSecurityTest {

    private static final String MINIMAL_CLUSTER = """
        [cluster]
        environment = "docker"
        nodes = 3
        """;

    @Test
    void loadFromString_parsesSimpleApiKeysList() {
        var toml = MINIMAL_CLUSTER + """

            [app-http]
            enabled = "true"
            api_keys = ["key1", "key2"]
            """;

        ConfigLoader.loadFromString(toml)
            .onFailure(cause -> fail(cause.message()))
            .onSuccess(config -> {
                assertThat(config.appHttp().securityEnabled()).isTrue();
                assertThat(config.appHttp().apiKeyValues()).containsExactlyInAnyOrder("key1", "key2");
                assertThat(config.appHttp().apiKeys().get("key1").roles()).containsExactly("service");
            });
    }

    @Test
    void loadFromString_parsesRichApiKeysSections() {
        var toml = MINIMAL_CLUSTER + """

            [app-http]
            enabled = "true"

            [app-http.api-keys.secret-key-abc]
            name = "admin-service"
            roles = ["admin", "service"]

            [app-http.api-keys.secret-key-xyz]
            name = "read-only-svc"
            roles = ["service"]
            """;

        ConfigLoader.loadFromString(toml)
            .onFailure(cause -> fail(cause.message()))
            .onSuccess(config -> {
                assertThat(config.appHttp().securityEnabled()).isTrue();
                assertThat(config.appHttp().apiKeys()).hasSize(2);

                var adminEntry = config.appHttp().apiKeys().get("secret-key-abc");
                assertThat(adminEntry.name()).isEqualTo("admin-service");
                assertThat(adminEntry.roles()).containsExactlyInAnyOrder("admin", "service");

                var readOnlyEntry = config.appHttp().apiKeys().get("secret-key-xyz");
                assertThat(readOnlyEntry.name()).isEqualTo("read-only-svc");
                assertThat(readOnlyEntry.roles()).containsExactly("service");
            });
    }

    @Test
    void loadFromString_emptyApiKeysSecuredByDefault() {
        var toml = MINIMAL_CLUSTER + """

            [app-http]
            enabled = "true"
            """;

        // #290: secure by default — no api-keys and no explicit security_mode now yields API_KEY
        // (the bootstrap admin key supplies a credential at cluster formation).
        ConfigLoader.loadFromString(toml)
            .onFailure(cause -> fail(cause.message()))
            .onSuccess(config -> {
                assertThat(config.appHttp().securityEnabled()).isTrue();
                assertThat(config.appHttp().securityMode()).isEqualTo(SecurityMode.API_KEY);
                assertThat(config.appHttp().apiKeys()).isEmpty();
            });
    }

    @Test
    void loadFromString_parsesAppHttpPortAndEnabled() {
        var toml = MINIMAL_CLUSTER + """

            [app-http]
            enabled = "true"
            port = 9090
            """;

        ConfigLoader.loadFromString(toml)
            .onFailure(cause -> fail(cause.message()))
            .onSuccess(config -> {
                assertThat(config.appHttp().enabled()).isTrue();
                assertThat(config.appHttp().port()).isEqualTo(9090);
            });
    }

    @Test
    void loadFromString_parsesForwardTimeout() {
        var toml = MINIMAL_CLUSTER + """

            [app-http]
            enabled = "true"

            [timeouts.forwarding]
            app_timeout = "10s"
            """;

        ConfigLoader.loadFromString(toml)
            .onFailure(cause -> fail(cause.message()))
            .onSuccess(config -> {
                assertThat(config.timeouts().forwarding().appTimeout().millis()).isEqualTo(10000);
            });
    }

    /// #4766: a forwarded application request may take as long as one served where it arrived (the HTTP server's 60 s).
    /// The management pair is separate and keeps its own defaults.
    @Test
    void loadFromString_withoutForwardingTimeouts_appWaitsSixtySeconds() {
        ConfigLoader.loadFromString(MINIMAL_CLUSTER)
            .onFailure(cause -> fail(cause.message()))
            .onSuccess(config -> {
                var forwarding = config.timeouts().forwarding();

                assertThat(forwarding.appTimeout().millis()).isEqualTo(60_000);
                assertThat(forwarding.requestBudget().millis()).isEqualTo(60_000);
                assertThat(forwarding.managementTimeout().millis()).isEqualTo(5_000);
                assertThat(forwarding.managementRequestBudget().millis()).isEqualTo(10_000);
            });
    }

    @Test
    void loadFromString_keepsTheOperatorsForwardingTimeouts() {
        var toml = MINIMAL_CLUSTER + """

            [timeouts.forwarding]
            app_timeout = "7s"
            request_budget = "9s"
            """;

        ConfigLoader.loadFromString(toml)
            .onFailure(cause -> fail(cause.message()))
            .onSuccess(config -> {
                assertThat(config.timeouts().forwarding().appTimeout().millis()).isEqualTo(7_000);
                assertThat(config.timeouts().forwarding().requestBudget().millis()).isEqualTo(9_000);
            });
    }

    @Test
    void loadFromString_usesDefaultAppHttpWhenNotSpecified() {
        var toml = MINIMAL_CLUSTER;

        // #290: with no [app-http] section the app plane stays OFF (enabled=false) but the management
        // plane is secured by default (API_KEY), so the control plane is not served wide open.
        ConfigLoader.loadFromString(toml)
            .onFailure(cause -> fail(cause.message()))
            .onSuccess(config -> {
                assertThat(config.appHttp().enabled()).isFalse();
                assertThat(config.appHttp().securityEnabled()).isTrue();
                assertThat(config.appHttp().securityMode()).isEqualTo(SecurityMode.API_KEY);
                assertThat(config.appHttp().port()).isEqualTo(AppHttpConfig.DEFAULT_APP_HTTP_PORT);
            });
    }

    @Test
    void loadFromString_parsesAuthorizationRoleFromRichApiKeys() {
        var toml = MINIMAL_CLUSTER + """

            [app-http]
            enabled = "true"

            [app-http.api-keys.admin-key]
            name = "admin-service"
            roles = ["admin"]
            authorization_role = "ADMIN"

            [app-http.api-keys.viewer-key]
            name = "read-only"
            roles = ["service"]
            authorization_role = "VIEWER"

            [app-http.api-keys.operator-key]
            name = "ops-bot"
            roles = ["service"]
            authorization_role = "OPERATOR"
            """;

        ConfigLoader.loadFromString(toml)
            .onFailure(cause -> fail(cause.message()))
            .onSuccess(config -> {
                var adminEntry = config.appHttp().apiKeys().get("admin-key");
                assertThat(adminEntry.authorizationRole()).isEqualTo("ADMIN");

                var viewerEntry = config.appHttp().apiKeys().get("viewer-key");
                assertThat(viewerEntry.authorizationRole()).isEqualTo("VIEWER");

                var operatorEntry = config.appHttp().apiKeys().get("operator-key");
                assertThat(operatorEntry.authorizationRole()).isEqualTo("OPERATOR");
            });
    }

    @Test
    void loadFromString_defaultsAuthorizationRoleToViewerWhenOmitted() {
        var toml = MINIMAL_CLUSTER + """

            [app-http]
            enabled = "true"

            [app-http.api-keys.no-role-key]
            name = "legacy-service"
            roles = ["service"]
            """;

        ConfigLoader.loadFromString(toml)
            .onFailure(cause -> fail(cause.message()))
            .onSuccess(config -> {
                var entry = config.appHttp().apiKeys().get("no-role-key");
                assertThat(entry.authorizationRole()).isEqualTo("VIEWER");
            });
    }

    @Test
    void loadFromString_normalizesLowercaseAuthorizationRole() {
        var toml = MINIMAL_CLUSTER + """

            [app-http]
            enabled = "true"

            [app-http.api-keys.mixed-case-key]
            name = "mixed"
            roles = ["service"]
            authorization_role = "viewer"
            """;

        ConfigLoader.loadFromString(toml)
            .onFailure(cause -> fail(cause.message()))
            .onSuccess(config -> {
                var entry = config.appHttp().apiKeys().get("mixed-case-key");
                assertThat(entry.authorizationRole()).isEqualTo("VIEWER");
            });
    }

    @Test
    void loadFromString_simpleApiKeysDefaultToViewerAuthorizationRole() {
        var toml = MINIMAL_CLUSTER + """

            [app-http]
            enabled = "true"
            api_keys = ["simple-key"]
            """;

        ConfigLoader.loadFromString(toml)
            .onFailure(cause -> fail(cause.message()))
            .onSuccess(config -> {
                var entry = config.appHttp().apiKeys().get("simple-key");
                assertThat(entry.authorizationRole()).isEqualTo("VIEWER");
            });
    }

    @Test
    void loadFromString_parsesMaxRequestSize() {
        var toml = MINIMAL_CLUSTER + """

            [app-http]
            enabled = "true"
            max_request_size = "5MB"
            """;

        ConfigLoader.loadFromString(toml)
            .onFailure(cause -> fail(cause.message()))
            .onSuccess(config -> {
                assertThat(config.appHttp().maxRequestSize()).isEqualTo(5 * 1024 * 1024);
            });
    }

    /// A17: a plain TOML integer is a byte count. It was silently ignored (the 10 MiB default applied), because the
    /// int-sized data-size reader looked only for a string.
    @Test
    void loadFromString_parsesIntegerMaxRequestSizeAsBytes() {
        var toml = MINIMAL_CLUSTER + """

            [app-http]
            enabled = "true"
            max_request_size = 52428800
            """;

        ConfigLoader.loadFromString(toml)
            .onFailure(cause -> fail(cause.message()))
            .onSuccess(config -> assertThat(config.appHttp().maxRequestSize()).isEqualTo(52_428_800));
    }

    @Test
    void loadFromString_clampsOversizedIntegerMaxRequestSize() {
        var toml = MINIMAL_CLUSTER + """

            [app-http]
            enabled = "true"
            max_request_size = 8589934592
            """;

        ConfigLoader.loadFromString(toml)
            .onFailure(cause -> fail(cause.message()))
            .onSuccess(config -> assertThat(config.appHttp().maxRequestSize()).isEqualTo(Integer.MAX_VALUE));
    }

    @Test
    void loadFromString_parsesMinBodyRate() {
        var toml = MINIMAL_CLUSTER + """

            [app-http]
            enabled = "true"
            min_body_rate = "2KB"
            """;

        ConfigLoader.loadFromString(toml)
            .onFailure(cause -> fail(cause.message()))
            .onSuccess(config -> assertThat(config.appHttp().minBodyRate()).isEqualTo(2048));
    }

    @Test
    void loadFromString_usesDefaultMinBodyRate_whenNotSpecified() {
        var toml = MINIMAL_CLUSTER + """

            [app-http]
            enabled = "true"
            """;

        ConfigLoader.loadFromString(toml)
            .onFailure(cause -> fail(cause.message()))
            .onSuccess(config -> assertThat(config.appHttp().minBodyRate()).isEqualTo(AppHttpConfig.DEFAULT_MIN_BODY_RATE));
    }

    @Test
    void loadFromString_parsesReadTimeout() {
        var toml = MINIMAL_CLUSTER + """

            [app-http]
            enabled = "true"
            read_timeout = "15s"
            """;

        ConfigLoader.loadFromString(toml)
            .onFailure(cause -> fail(cause.message()))
            .onSuccess(config -> assertThat(config.appHttp().readTimeout().millis()).isEqualTo(15_000L));
    }

    @Test
    void loadFromString_usesDefaultReadTimeout_whenNotSpecified() {
        var toml = MINIMAL_CLUSTER + """

            [app-http]
            enabled = "true"
            """;

        ConfigLoader.loadFromString(toml)
            .onFailure(cause -> fail(cause.message()))
            .onSuccess(config -> assertThat(config.appHttp().readTimeout()).isEqualTo(AppHttpConfig.DEFAULT_READ_TIMEOUT));
    }

    @Test
    void loadFromString_usesDefaultMaxRequestSize_whenNotSpecified() {
        var toml = MINIMAL_CLUSTER + """

            [app-http]
            enabled = "true"
            """;

        ConfigLoader.loadFromString(toml)
            .onFailure(cause -> fail(cause.message()))
            .onSuccess(config -> {
                assertThat(config.appHttp().maxRequestSize()).isEqualTo(AppHttpConfig.DEFAULT_MAX_REQUEST_SIZE);
            });
    }

    @Test
    void loadFromString_parsesMaxRequestSizeInKB() {
        var toml = MINIMAL_CLUSTER + """

            [app-http]
            enabled = "true"
            max_request_size = "512KB"
            """;

        ConfigLoader.loadFromString(toml)
            .onFailure(cause -> fail(cause.message()))
            .onSuccess(config -> {
                assertThat(config.appHttp().maxRequestSize()).isEqualTo(512 * 1024);
            });
    }

    @Test
    void loadFromString_parsesMaxRequestSizeInGB() {
        var toml = MINIMAL_CLUSTER + """

            [app-http]
            enabled = "true"
            max_request_size = "1GB"
            """;

        ConfigLoader.loadFromString(toml)
            .onFailure(cause -> fail(cause.message()))
            .onSuccess(config -> {
                assertThat(config.appHttp().maxRequestSize()).isEqualTo(1024 * 1024 * 1024);
            });
    }

    @Test
    void loadFromString_parsesSecurityModeApiKey() {
        var toml = MINIMAL_CLUSTER + """

            [app-http]
            enabled = "true"
            security_mode = "api-key"
            api_keys = ["key1"]
            """;

        ConfigLoader.loadFromString(toml)
            .onFailure(cause -> fail(cause.message()))
            .onSuccess(config -> {
                assertThat(config.appHttp().securityMode()).isEqualTo(SecurityMode.API_KEY);
                assertThat(config.appHttp().securityEnabled()).isTrue();
            });
    }

    @Test
    void loadFromString_parsesSecurityModeNone() {
        var toml = MINIMAL_CLUSTER + """

            [app-http]
            enabled = "true"
            security_mode = "none"
            """;

        ConfigLoader.loadFromString(toml)
            .onFailure(cause -> fail(cause.message()))
            .onSuccess(config -> {
                assertThat(config.appHttp().securityMode()).isEqualTo(SecurityMode.NONE);
                assertThat(config.appHttp().securityEnabled()).isFalse();
            });
    }

    @Test
    void loadFromString_defaultsSecurityModeToApiKeyWhenNotSpecified() {
        var toml = MINIMAL_CLUSTER + """

            [app-http]
            enabled = "true"
            """;

        // #290: secure by default.
        ConfigLoader.loadFromString(toml)
            .onFailure(cause -> fail(cause.message()))
            .onSuccess(config -> {
                assertThat(config.appHttp().securityMode()).isEqualTo(SecurityMode.API_KEY);
            });
    }

    @Test
    void loadFromString_autoUpgradesSecurityModeWhenApiKeysPresent() {
        var toml = MINIMAL_CLUSTER + """

            [app-http]
            enabled = "true"
            api_keys = ["key1"]
            """;

        ConfigLoader.loadFromString(toml)
            .onFailure(cause -> fail(cause.message()))
            .onSuccess(config -> {
                // No explicit security_mode, but apiKeys present -> auto-upgrade to API_KEY
                assertThat(config.appHttp().securityMode()).isEqualTo(SecurityMode.API_KEY);
                assertThat(config.appHttp().securityEnabled()).isTrue();
            });
    }

    @Test
    void loadFromString_explicitNoneOverridesApiKeyAutoUpgrade() {
        var toml = MINIMAL_CLUSTER + """

            [app-http]
            enabled = "true"
            security_mode = "none"
            api_keys = ["key1"]
            """;

        ConfigLoader.loadFromString(toml)
            .onFailure(cause -> fail(cause.message()))
            .onSuccess(config -> {
                // Explicit "none" is honored even with apiKeys present
                // (keys are stored but not enforced)
                assertThat(config.appHttp().securityMode()).isEqualTo(SecurityMode.NONE);
                assertThat(config.appHttp().securityEnabled()).isFalse();
            });
    }

    @Test
    void loadFromString_richApiKeysDefaultNameAndRolesWhenOmitted() {
        var toml = MINIMAL_CLUSTER + """

            [app-http]
            enabled = "true"

            [app-http.api-keys.my-secret-key-value]
            """;

        ConfigLoader.loadFromString(toml)
            .onFailure(cause -> fail(cause.message()))
            .onSuccess(config -> {
                assertThat(config.appHttp().securityEnabled()).isTrue();
                var entry = config.appHttp().apiKeys().get("my-secret-key-value");
                assertThat(entry).isNotNull();
                // Default name is hash-derived, default role is service
                assertThat(entry.name()).isEqualTo("key-" + Integer.toHexString("my-secret-key-value".hashCode()));
                assertThat(entry.roles()).containsExactly("service");
            });
    }

    @Test
    void loadFromString_parsesProtocolH3() {
        var toml = MINIMAL_CLUSTER + """

            [app-http]
            enabled = "true"
            protocol = "h3"
            """;

        ConfigLoader.loadFromString(toml)
            .onFailure(cause -> fail(cause.message()))
            .onSuccess(config -> {
                assertThat(config.appHttp().httpProtocol()).isEqualTo(HttpProtocol.H3);
            });
    }

    @Test
    void loadFromString_parsesProtocolBoth() {
        var toml = MINIMAL_CLUSTER + """

            [app-http]
            enabled = "true"
            protocol = "both"
            """;

        ConfigLoader.loadFromString(toml)
            .onFailure(cause -> fail(cause.message()))
            .onSuccess(config -> {
                assertThat(config.appHttp().httpProtocol()).isEqualTo(HttpProtocol.BOTH);
            });
    }

    @Test
    void loadFromString_defaultsProtocolToH1() {
        var toml = MINIMAL_CLUSTER + """

            [app-http]
            enabled = "true"
            """;

        ConfigLoader.loadFromString(toml)
            .onFailure(cause -> fail(cause.message()))
            .onSuccess(config -> {
                assertThat(config.appHttp().httpProtocol()).isEqualTo(HttpProtocol.H1);
            });
    }
}
