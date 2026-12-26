// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.api;

import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;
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

/// Applying a cluster configuration needs an ADMIN key. The requests run the two decisions
/// `ManagementServerImpl#validateManagementSecurity` runs: the configured-key validator, then
/// `RoleEnforcer.enforce` against `ManagementServerImpl#resolvePermission`.
class ClusterConfigApplyPermissionTest {
    private static final String OPERATOR_KEY = "operator-key-value-1";
    private static final String ADMIN_KEY = "admin-key-value-1";
    private static final String APPLY_PATH = ManagementRoute.CLUSTER_CONFIG_APPLY.assemble(List.of()).unwrap();
    private static final String PREVIEW_PATH = ManagementRoute.CLUSTER_CONFIG_PREVIEW.assemble(List.of()).unwrap();
    private static final String SCALE_PATH = ManagementRoute.CLUSTER_SCALE.assemble(List.of()).unwrap();

    private static final SecurityValidator VALIDATOR =
        SecurityValidator.apiKeyValidator(Map.of(OPERATOR_KEY, ApiKeyEntry.apiKeyEntry("ops", Set.of("service"), "OPERATOR"),
                                                 ADMIN_KEY, ApiKeyEntry.apiKeyEntry("root", Set.of("service"), "ADMIN")));

    @Test
    void apply_isRefused_withOperatorKey() {
        post(OPERATOR_KEY, APPLY_PATH)
            .onSuccess(sc -> fail("cluster config apply was admitted as " + sc.authorizationRole()))
            .onFailure(cause -> assertThat(cause).isInstanceOf(RoleEnforcer.AuthorizationError.AccessDenied.class));
    }

    @Test
    void apply_isAdmitted_withAdminKey() {
        post(ADMIN_KEY, APPLY_PATH)
            .onFailure(cause -> fail("ADMIN key was refused: " + cause.message()))
            .onSuccess(sc -> assertThat(sc.authorizationRole()).isEqualTo(AuthorizationRole.ADMIN));
    }

    /// #4480: a preview answers what an apply would do, so it takes the role the apply takes.
    @Test
    void preview_isRefused_withOperatorKey_andAdmitted_withAdminKey() {
        post(OPERATOR_KEY, PREVIEW_PATH)
            .onSuccess(sc -> fail("cluster config preview was admitted as " + sc.authorizationRole()))
            .onFailure(cause -> assertThat(cause).isInstanceOf(RoleEnforcer.AuthorizationError.AccessDenied.class));

        post(ADMIN_KEY, PREVIEW_PATH)
            .onFailure(cause -> fail("ADMIN key was refused: " + cause.message()))
            .onSuccess(sc -> assertThat(sc.authorizationRole()).isEqualTo(AuthorizationRole.ADMIN));
    }

    /// Control: the same OPERATOR key is a working credential, so the refusal above is about the apply route.
    @Test
    void scale_isAdmitted_withOperatorKey() {
        post(OPERATOR_KEY, SCALE_PATH)
            .onFailure(cause -> fail("OPERATOR key was refused on scale: " + cause.message()))
            .onSuccess(sc -> assertThat(sc.authorizationRole()).isEqualTo(AuthorizationRole.OPERATOR));
    }

    private static Result<SecurityContext> post(String apiKey, String path) {
        var request = HttpRequestContext.httpRequestContext(path,
                                                            "POST",
                                                            Map.of(),
                                                            Map.of("X-API-Key", List.of(apiKey)),
                                                            new byte[0],
                                                            "mgmt");

        return VALIDATOR.context(request, SecurityPolicy.apiKeyRequired())
                        .flatMap(sc -> RoleEnforcer.enforce(sc, ManagementServerImpl.resolvePermission("POST", path)));
    }
}
