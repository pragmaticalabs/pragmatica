// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.blueprint;

import org.pragmatica.lang.Cause;

import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;


/// #4448: every key and table of a blueprint is read by the parser or refused.
class BlueprintUnreadNameTest {
    private static final String HEADER = """
            id = "org.example:app:1.0.0"

            [[slices]]
            artifact = "org.example:service:1.0.0"
            """;

    /// Every name the parser reads, each written once.
    private static final String EVERY_READ_NAME = HEADER
                                                + """
            instances = 3
            minAvailable = 2
            maxInstances = 5
            scaleUpThreshold = 0.8
            scaleDownThreshold = 0.2

            [security]
            override_policy = "full"

            [security.overrides]
            "GET /a" = "public"

            [deployment]
            strategy = "canary"
            schema_required = true
            max_error_rate = 0.02
            max_latency_ms = 100
            drain_timeout_ms = 1000

            [[deployment.canary.stages]]
            traffic_percent = 10
            observation_minutes = 5
            """;

    @Test
    void parse_accepts_everyReadName() {
        assertThat(BlueprintParser.parse(EVERY_READ_NAME).fold(Cause::message, _ -> "accepted")).isEqualTo("accepted");
    }

    @Test
    void parse_refuses_anUnreadName_namingItAndTheNearestOne() {
        var softly = new SoftAssertions();

        assertRefused(softly, HEADER + "instanses = 3", "[[slices]][0] instanses", "[[slices]][0] instances");
        assertRefused(softly,
                      HEADER + "[deployment]\nstrategy = \"canary\"\ncanary = { stages = [{ trafic_percent = 10 }] }",
                      "[[deployment.canary.stages]][0] trafic_percent",
                      "[[deployment.canary.stages]][0] traffic_percent");
        assertRefused(softly,
                      HEADER + "[deployment]\nstrategy = \"rolling\"\ncanary = { stage = 1 }",
                      "[deployment.canary] stage",
                      "[deployment.canary] stages");
        assertRefused(softly, HEADER + "[[slice]]\nartifact = \"org.example:other:1.0.0\"", "[[slice]]", "[[slices]]");
        assertRefused(softly,
                      "\"deployment.strategy\" = \"canary\"\n" + HEADER,
                      "\"deployment.strategy\"",
                      "[deployment] strategy");
        assertRefused(softly,
                      HEADER + "[deployment]\nmax_latency_ms = 100",
                      "[deployment] max_latency_ms",
                      "strategy or schema_required");
        softly.assertAll();
    }

    @Test
    void parse_accepts_anEmptyHeaderAboveReadStages() {
        var dsl = HEADER
                + """
                [deployment]
                strategy = "canary"

                [deployment.canary]

                [[deployment.canary.stages]]
                traffic_percent = 10
                observation_minutes = 5
                """;

        assertThat(BlueprintParser.parse(dsl).fold(Cause::message, _ -> "accepted")).isEqualTo("accepted");
    }

    @Test
    void parse_refuses_anEmptyHeaderAboveNothingRead() {
        var softly = new SoftAssertions();

        assertRefused(softly,
                      HEADER + "[deployment.canary]\n[[deployment.canary.stages]]\ntraffic_percent = 10",
                      "'[deployment.canary]'",
                      "[[deployment.canary.stages]]");
        assertRefused(softly, HEADER + "[extra]\n[[extra.things]]\nname = \"a\"", "'[extra]'", "[[extra.things]]");
        assertRefused(softly,
                      HEADER + "[deployment]\nstrategy = \"canary\"\n[deployment.other]",
                      "'[deployment.other]'",
                      "not read");
        softly.assertAll();
    }

    private static void assertRefused(SoftAssertions softly, String dsl, String name, String alsoSaid) {
        softly.assertThat(BlueprintParser.parse(dsl).fold(Cause::message, _ -> "accepted"))
              .as(dsl)
              .contains(name)
              .contains(alsoSaid);
    }
}
