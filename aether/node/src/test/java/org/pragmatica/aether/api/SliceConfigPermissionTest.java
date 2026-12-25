// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.api;

import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.pragmatica.aether.config.ApiKeyEntry;
import org.pragmatica.aether.http.handler.HttpRequestContext;
import org.pragmatica.aether.http.handler.security.AuthorizationRole;
import org.pragmatica.aether.http.handler.security.RoleEnforcer;
import org.pragmatica.aether.http.handler.security.SecurityContext;
import org.pragmatica.aether.http.handler.security.SecurityPolicy;
import org.pragmatica.aether.http.security.SecurityValidator;
import org.pragmatica.aether.management.route.ManagementRoute;
import org.pragmatica.lang.Result;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

/// Reading the configuration values a slice runs with needs an ADMIN key.
class SliceConfigPermissionTest {
    private static final String CONFIG_PATH = ManagementRoute.SLICE_CONFIG.assemble(List.of("org.example:my-slice:1.0.0")).unwrap();
    private static final String SLICES_PATH = ManagementRoute.SLICES_LIST.assemble(List.of()).unwrap();

    private static final SecurityValidator VALIDATOR =
        SecurityValidator.apiKeyValidator(Map.of("VIEWER-key", ApiKeyEntry.apiKeyEntry("view", Set.of("service"), "VIEWER"),
                                                 "OPERATOR-key", ApiKeyEntry.apiKeyEntry("ops", Set.of("service"), "OPERATOR"),
                                                 "ADMIN-key", ApiKeyEntry.apiKeyEntry("root", Set.of("service"), "ADMIN")));

    @ParameterizedTest
    @ValueSource(strings = {"VIEWER", "OPERATOR"})
    void sliceConfig_isRefused_belowAdmin(String role) {
        get(role, CONFIG_PATH)
            .onSuccess(sc -> fail("slice config was admitted as " + sc.authorizationRole()))
            .onFailure(cause -> assertThat(cause).isInstanceOf(RoleEnforcer.AuthorizationError.AccessDenied.class));
    }

    @Test
    void sliceConfig_isAdmitted_withAdminKey() {
        get("ADMIN", CONFIG_PATH)
            .onFailure(cause -> fail("ADMIN key was refused: " + cause.message()))
            .onSuccess(sc -> assertThat(sc.authorizationRole()).isEqualTo(AuthorizationRole.ADMIN));
    }

    /// Control: the same VIEWER key is a working credential, so the refusal above is about the config route.
    @Test
    void sliceList_isAdmitted_withViewerKey() {
        get("VIEWER", SLICES_PATH)
            .onFailure(cause -> fail("VIEWER key was refused on the slice list: " + cause.message()))
            .onSuccess(sc -> assertThat(sc.authorizationRole()).isEqualTo(AuthorizationRole.VIEWER));
    }

    private static Result<SecurityContext> get(String role, String path) {
        var request = HttpRequestContext.httpRequestContext(path,
                                                            "GET",
                                                            Map.of(),
                                                            Map.of("X-API-Key", List.of(role + "-key")),
                                                            new byte[0],
                                                            "mgmt");

        return VALIDATOR.context(request, SecurityPolicy.apiKeyRequired())
                        .flatMap(sc -> RoleEnforcer.enforce(sc, ManagementServerImpl.resolvePermission("GET", path)));
    }
}
