// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.blueprint;

import java.util.List;

import org.pragmatica.lang.Cause;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;


/// A submitted blueprint is refused for a value that cannot be applied; re-reading a stored one is not.
class StoredBlueprintReadTest {
    private static final String HEADER = """
            id = "org.example:app:1.0.0"

            [[slices]]
            artifact = "org.example:service:1.0.0"

            """;

    private static final List<String> UNAPPLIABLE = List.of("[security.overrides]\n\"GET /a\" = \"authentificated\"",
                                                            "[security]\noverrides = { \"GET /a\" = \"public\" }",
                                                            "[deployment.canary]\nstages = [1]",
                                                            "[deployment]\nstrategy = \"canary\"\ncanary = 5",
                                                            "[[deployment.canary.stages]]\ntraffic_percent = \"10\"",
                                                            "[deployment]\nmax_latency_ms = \"slow\"",
                                                            "[[deployment]]\nschema_required = false",
                                                            "[[security]]\noverride_policy = \"full\"",
                                                            "[[security.overrides]]\n\"GET /a\" = \"public\"",
                                                            "[[deployment.canary]]\nstages = 1");

    @Test
    void parse_refuses_whatParseStoredStillReads() {
        for (var sections : UNAPPLIABLE) {
            assertThat(BlueprintParser.parse(HEADER + sections).isFailure()).describedAs("submit %s", sections).isTrue();
            assertThat(BlueprintParser.parseStored(HEADER + sections).isSuccess()).describedAs("stored %s", sections)
                      .isTrue();
        }
    }

    @Test
    void parse_accepts_everyApplicableSpelling() {
        var sections = """
            [deployment]
            strategy = "canary"
            max_error_rate = 0.5
            max_latency_ms = 100

            [[deployment.canary.stages]]
            traffic_percent = 10
            observation_minutes = 2

            [security]
            override_policy = "full"

            [security.overrides]
            "GET /a" = "PUBLIC"
            "GET /b" = "optional"
            "GET /c" = "authenticated"
            "GET /d" = "api_key"
            "GET /e" = "bearer_token"
            "GET /f" = "ROLE:admin"
            """;

        assertThat(BlueprintParser.parse(HEADER + sections).isSuccess()).isTrue();
    }

    @Test
    void parse_carries_unquotedDottedKeys() {
        var written = """
            deployment.strategy = "canary"
            deployment.schema_required = false
            deployment.canary = { stages = [{ traffic_percent = 10, observation_minutes = 2 }] }
            security.override_policy = "full"
            """;
        var blueprint = BlueprintParser.parse(written + HEADER).unwrap();
        var deployment = blueprint.deploymentConfig().unwrap();

        assertThat(deployment.schemaRequired()).isFalse();
        assertThat(deployment.canaryStages()).containsExactly(DeploymentConfig.CanaryStageConfig.canaryStageConfig(10, 2));
        assertThat(blueprint.securityOverrides().policy()).isEqualTo(SecurityOverridePolicy.FULL);
    }

    @Test
    void parse_refusesRootSpellings_thatAreNotRead() {
        for (var written : List.of("deployment = 5",
                                   "security = { override_policy = \"full\" }",
                                   "\"security.overrides\" = { \"GET /x\" = \"role:admin\" }",
                                   "\"deployment.canary\" = { stages = 1 }")) {
            var dsl = written + "\n" + HEADER;
            var key = written.substring(0, written.indexOf(' '));

            assertThat(BlueprintParser.parse(dsl).fold(Cause::message, _ -> "accepted")).describedAs("submit %s",
                                                                                                     written)
                      .contains("'" + key + "'");
            assertThat(BlueprintParser.parseStored(dsl).isSuccess()).describedAs("stored %s", written).isTrue();
        }
    }
}
