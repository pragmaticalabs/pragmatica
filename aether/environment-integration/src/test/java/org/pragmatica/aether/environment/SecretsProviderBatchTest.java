// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.environment;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.utils.Causes;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;

/// #4548: a batch with an unresolvable secret succeeded with a map that lacked it.
class SecretsProviderBatchTest {
    private static final SecretsProvider PROVIDER = path -> path.startsWith("db/")
                                                            ? Promise.success("value-of-" + path)
                                                            : Causes.cause("no such entry").promise();

    @Test
    void resolveSecrets_someUnresolvable_failsNamingEachAndNoValue() {
        PROVIDER.resolveSecrets(List.of("db/password", "mail/token", "api/key"))
                .await()
                .onSuccess(resolved -> fail("succeeded with " + resolved.keySet()))
                .onFailure(cause -> assertThat(cause.message()).contains("mail/token")
                                                               .contains("api/key")
                                                               .contains("no such entry")
                                                               .doesNotContain("value-of-"));
    }

    @Test
    void resolveSecrets_allResolvable_returnsEveryValue() {
        PROVIDER.resolveSecrets(List.of("db/password", "db/user", "db/user"))
                .await()
                .onFailure(cause -> fail(cause.message()))
                .onSuccess(resolved -> assertThat(resolved).isEqualTo(Map.of("db/password",
                                                                             "value-of-db/password",
                                                                             "db/user",
                                                                             "value-of-db/user")));
    }
}
