// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.

package org.pragmatica.aether.slice.blueprint;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.pragmatica.lang.Option;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.pragmatica.aether.slice.blueprint.DeploymentConfig.CanaryStageConfig;

import static org.assertj.core.api.Assertions.assertThat;

/// Tests for BlueprintParser using TOML format.
///
///
/// Note: Routing is no longer parsed in blueprints - routes are self-registered
/// by slices during activation via RouteRegistry.
class BlueprintParserTest {

    @Nested
    class SuccessCases {

        @Test
        void parse_succeeds_withCompleteValidDsl() {
            var dsl = """
                    id = "org.example:my-app:1.0.0"

                    [[slices]]
                    artifact = "org.example:user-service:1.0.0"
                    instances = 4

                    [[slices]]
                    artifact = "org.example:order-service:1.0.0"
                    instances = 3

                    [[slices]]
                    artifact = "org.example:payment-service:1.0.0"
                    """;

            BlueprintParser.parse(dsl)
                           .onFailureRun(Assertions::fail)
                           .onSuccess(blueprint -> {
                               assertThat(blueprint.id().asString()).isEqualTo("org.example:my-app:1.0.0");
                               assertThat(blueprint.slices()).hasSize(3);

                               // Find slices by artifact (order is not guaranteed in TOML)
                               var userService = blueprint.slices().stream()
                                   .filter(s -> s.artifact().asString().contains("user-service"))
                                   .findFirst().orElseThrow();
                               assertThat(userService.instances()).isEqualTo(4);

                               var orderService = blueprint.slices().stream()
                                   .filter(s -> s.artifact().asString().contains("order-service"))
                                   .findFirst().orElseThrow();
                               assertThat(orderService.instances()).isEqualTo(3);

                               var paymentService = blueprint.slices().stream()
                                   .filter(s -> s.artifact().asString().contains("payment-service"))
                                   .findFirst().orElseThrow();
                               assertThat(paymentService.instances()).isEqualTo(SliceSpec.DEFAULT_INSTANCES);
                           });
        }

        @Test
        void parse_succeeds_withMinimalDsl() {
            var dsl = """
                    id = "org.example:minimal:1.0.0"

                    [[slices]]
                    artifact = "org.example:service:1.0.0"
                    """;

            BlueprintParser.parse(dsl)
                           .onFailureRun(Assertions::fail)
                           .onSuccess(blueprint -> {
                               assertThat(blueprint.id().asString()).isEqualTo("org.example:minimal:1.0.0");
                               assertThat(blueprint.slices()).hasSize(1);
                           });
        }

        @Test
        void parse_parsesPerSliceOverrides_whenPresent() {
            var dsl = """
                    id = "org.example:scaled-app:1.0.0"

                    [[slices]]
                    artifact = "org.example:service:1.0.0"
                    instances = 4
                    minAvailable = 2
                    maxInstances = 6
                    scaleUpThreshold = 1.8
                    scaleDownThreshold = 0.3
                    """;

            BlueprintParser.parse(dsl)
                           .onFailureRun(Assertions::fail)
                           .onSuccess(blueprint -> {
                               var spec = blueprint.slices().getFirst();

                               assertThat(spec.maxInstances()).isEqualTo(Option.some(6));
                               assertThat(spec.scaleUpThreshold()).isEqualTo(Option.some(1.8));
                               assertThat(spec.scaleDownThreshold()).isEqualTo(Option.some(0.3));
                           });
        }

        @Test
        void parse_defaultsOverridesToNone_whenAbsent() {
            var dsl = """
                    id = "org.example:plain-app:1.0.0"

                    [[slices]]
                    artifact = "org.example:service:1.0.0"
                    instances = 4
                    """;

            BlueprintParser.parse(dsl)
                           .onFailureRun(Assertions::fail)
                           .onSuccess(blueprint -> {
                               var spec = blueprint.slices().getFirst();

                               assertThat(spec.maxInstances()).isEqualTo(Option.none());
                               assertThat(spec.scaleUpThreshold()).isEqualTo(Option.none());
                               assertThat(spec.scaleDownThreshold()).isEqualTo(Option.none());
                           });
        }

        @Test
        void parse_succeeds_withCommentsAndBlankLines() {
            var dsl = """
                    # Application blueprint
                    id = "org.example:with-comments:1.0.0"

                    # First service
                    [[slices]]
                    artifact = "org.example:service-a:1.0.0"
                    instances = 4  # Four instances

                    # Second service
                    [[slices]]
                    artifact = "org.example:service-b:1.0.0"
                    """;

            BlueprintParser.parse(dsl)
                           .onFailureRun(Assertions::fail)
                           .onSuccess(blueprint -> {
                               assertThat(blueprint.slices()).hasSize(2);

                               var serviceA = blueprint.slices().stream()
                                   .filter(s -> s.artifact().asString().contains("service-a"))
                                   .findFirst().orElseThrow();
                               assertThat(serviceA.instances()).isEqualTo(4);

                               var serviceB = blueprint.slices().stream()
                                   .filter(s -> s.artifact().asString().contains("service-b"))
                                   .findFirst().orElseThrow();
                               assertThat(serviceB.instances()).isEqualTo(SliceSpec.DEFAULT_INSTANCES);
                           });
        }

        @Test
        void parse_succeeds_withQualifiedVersions() {
            var dsl = """
                    id = "org.example:qualified:1.0.0"

                    [[slices]]
                    artifact = "org.example:service:1.0.0-SNAPSHOT"
                    instances = 4

                    [[slices]]
                    artifact = "org.example:other:2.0.0-alpha1"
                    """;

            BlueprintParser.parse(dsl)
                           .onFailureRun(Assertions::fail)
                           .onSuccess(blueprint -> {
                               assertThat(blueprint.slices()).hasSize(2);

                               var service = blueprint.slices().stream()
                                   .filter(s -> s.artifact().asString().contains("service:1.0.0-SNAPSHOT"))
                                   .findFirst().orElseThrow();
                               assertThat(service.artifact().asString())
                                       .isEqualTo("org.example:service:1.0.0-SNAPSHOT");

                               var other = blueprint.slices().stream()
                                   .filter(s -> s.artifact().asString().contains("other"))
                                   .findFirst().orElseThrow();
                               assertThat(other.artifact().asString())
                                       .isEqualTo("org.example:other:2.0.0-alpha1");
                           });
        }

        @Test
        void parseFile_succeeds_withValidFile() throws IOException {
            var tempFile = Files.createTempFile("blueprint", ".toml");
            try {
                var dsl = """
                        id = "org.example:from-file:1.0.0"

                        [[slices]]
                        artifact = "org.example:service:1.0.0"
                        """;
                Files.writeString(tempFile, dsl);

                BlueprintParser.parseFile(tempFile)
                               .onFailureRun(Assertions::fail)
                               .onSuccess(blueprint -> {
                                   assertThat(blueprint.id().asString()).isEqualTo("org.example:from-file:1.0.0");
                                   assertThat(blueprint.slices()).hasSize(1);
                               });
            } finally {
                Files.deleteIfExists(tempFile);
            }
        }

        @Test
        void parse_ignoresUnknownSections() {
            var dsl = """
                    id = "org.example:with-unknown:1.0.0"

                    [[slices]]
                    artifact = "org.example:service:1.0.0"

                    [metadata]
                    author = "test"
                    version = "1.0"
                    """;

            BlueprintParser.parse(dsl)
                           .onFailureRun(Assertions::fail)
                           .onSuccess(blueprint -> {
                               assertThat(blueprint.id().asString()).isEqualTo("org.example:with-unknown:1.0.0");
                               assertThat(blueprint.slices()).hasSize(1);
                               // Metadata section is ignored
                           });
        }

        @Test
        void parse_fails_withNoSlices() {
            var dsl = """
                    id = "org.example:empty:1.0.0"
                    """;

            BlueprintParser.parse(dsl)
                           .onSuccessRun(Assertions::fail)
                           .onFailure(cause -> assertThat(cause.message()).contains("empty"));
        }
    }

    @Nested
    class FailureCases {

        @Test
        void parse_fails_whenMissingId() {
            var dsl = """
                    [[slices]]
                    artifact = "org.example:service:1.0.0"
                    """;

            BlueprintParser.parse(dsl)
                           .onSuccessRun(Assertions::fail)
                           .onFailure(cause ->
                                              assertThat(cause.message()).contains("Missing blueprint id")
                                     );
        }

        @Test
        void parse_fails_whenMaxInstancesBelowInstances() {
            var dsl = """
                    id = "org.example:bad-max:1.0.0"

                    [[slices]]
                    artifact = "org.example:service:1.0.0"
                    instances = 4
                    maxInstances = 2
                    """;

            BlueprintParser.parse(dsl)
                           .onSuccessRun(Assertions::fail)
                           .onFailure(cause -> assertThat(cause.message()).contains("maxInstances"));
        }

        @Test
        void parse_fails_whenInvalidBlueprintId() {
            var dsl = """
                    id = "INVALID_ID"

                    [[slices]]
                    artifact = "org.example:service:1.0.0"
                    """;

            BlueprintParser.parse(dsl)
                           .onSuccessRun(Assertions::fail)
                           .onFailure(cause ->
                                              assertThat(cause.message()).contains("Invalid")
                                     );
        }

        @Test
        void parse_fails_whenMissingArtifact() {
            var dsl = """
                    id = "org.example:test:1.0.0"

                    [[slices]]
                    instances = 4
                    """;

            BlueprintParser.parse(dsl)
                           .onSuccessRun(Assertions::fail)
                           .onFailure(cause ->
                                              assertThat(cause.message()).contains("Missing artifact")
                                     );
        }

        @Test
        void parse_fails_whenInvalidArtifactFormat() {
            var dsl = """
                    id = "org.example:test:1.0.0"

                    [[slices]]
                    artifact = "not-a-valid-artifact"
                    """;

            BlueprintParser.parse(dsl)
                           .onSuccessRun(Assertions::fail)
                           .onFailure(cause ->
                                              assertThat(cause.message()).contains("Invalid artifact")
                                     );
        }

        @Test
        void parseFile_fails_whenFileDoesNotExist() {
            var nonExistentFile = Path.of("/nonexistent/blueprint.toml");

            BlueprintParser.parseFile(nonExistentFile)
                           .onSuccessRun(Assertions::fail)
                           .onFailure(cause ->
                                              assertThat(cause.message()).contains("Failed to read file")
                                     );
        }

        @Test
        void parse_fails_whenEmptyContent() {
            BlueprintParser.parse("")
                           .onSuccessRun(Assertions::fail)
                           .onFailure(cause ->
                                              assertThat(cause.message()).contains("Missing blueprint id")
                                     );
        }

        @Test
        void parse_fails_whenNullContent() {
            BlueprintParser.parse(null)
                           .onSuccessRun(Assertions::fail)
                           .onFailure(cause ->
                                              assertThat(cause.message()).contains("Missing blueprint id")
                                     );
        }
    }

    /// #1495: a blueprint slice runs at least three instances; omitting `instances` means three.
    @Nested
    class InstanceFloorCases {

        @Test
        void parse_instancesTwo_refusedWithInstancesBelowMinimum() {
            assertRefusedBelowMinimum(2);
        }

        @Test
        void parse_instancesOne_refusedWithInstancesBelowMinimum() {
            assertRefusedBelowMinimum(1);
        }

        @Test
        void parse_instancesZero_refusedWithInstancesBelowMinimum() {
            assertRefusedBelowMinimum(0);
        }

        @Test
        void parse_instancesNegative_refusedWithInstancesBelowMinimum() {
            assertRefusedBelowMinimum(-1);
        }

        @Test
        void parse_instancesOmitted_defaultsToThreeWithMinAvailableTwo() {
            var dsl = """
                    id = "org.example:floor:1.0.0"

                    [[slices]]
                    artifact = "org.example:service:1.0.0"
                    """;

            BlueprintParser.parse(dsl)
                           .onFailureRun(Assertions::fail)
                           .onSuccess(blueprint -> {
                               var spec = blueprint.slices().getFirst();

                               assertThat(spec.instances()).isEqualTo(3);
                               assertThat(spec.minAvailable()).isEqualTo(2);
                           });
        }

        @Test
        void parse_instancesThree_accepted() {
            BlueprintParser.parse(sliceWithInstances(3))
                           .onFailureRun(Assertions::fail)
                           .onSuccess(blueprint -> assertThat(blueprint.slices().getFirst().instances()).isEqualTo(3));
        }

        @Test
        void parse_minAvailableAboveInstances_refused() {
            var dsl = """
                    id = "org.example:floor:1.0.0"

                    [[slices]]
                    artifact = "org.example:service:1.0.0"
                    instances = 3
                    minAvailable = 4
                    """;

            BlueprintParser.parse(dsl)
                           .onSuccessRun(Assertions::fail)
                           .onFailure(cause -> assertThat(cause.message()).contains("minAvailable=4, instances=3"));
        }

        private static void assertRefusedBelowMinimum(int instances) {
            BlueprintParser.parse(sliceWithInstances(instances))
                           .onSuccessRun(Assertions::fail)
                           .onFailure(cause -> assertThat(cause)
                                   .isInstanceOfSatisfying(SliceSpecError.InstancesBelowMinimum.class,
                                                           error -> {
                                                               assertThat(error.instances()).isEqualTo(instances);
                                                               assertThat(error.artifact().asString())
                                                                       .isEqualTo("org.example:service:1.0.0");
                                                               assertThat(error.message())
                                                                       .isEqualTo("Slice org.example:service:1.0.0 declares instances = "
                                                                                  + instances
                                                                                  + "; a blueprint slice must run at least 3 instances");
                                                           }));
        }

        private static String sliceWithInstances(int instances) {
            return """
                    id = "org.example:floor:1.0.0"

                    [[slices]]
                    artifact = "org.example:service:1.0.0"
                    instances = %d
                    """.formatted(instances);
        }
    }

    @Nested
    class SecurityOverridesCases {

        @Test
        void parse_parsesSecurityOverrides_withOverridesSection() {
            var dsl = """
                    id = "org.example:with-overrides:1.0.0"

                    [[slices]]
                    artifact = "org.example:service:1.0.0"

                    [security]
                    override_policy = "strengthen_only"

                    [security.overrides]
                    "GET /api/v1/urls/*" = "authenticated"
                    "POST /api/v1/admin/*" = "role:admin"
                    """;

            BlueprintParser.parse(dsl)
                           .onFailureRun(Assertions::fail)
                           .onSuccess(blueprint -> {
                               var overrides = blueprint.securityOverrides();
                               assertThat(overrides.isEmpty()).isFalse();
                               assertThat(overrides.entries()).hasSize(2);
                               assertThat(overrides.policy()).isEqualTo(SecurityOverridePolicy.STRENGTHEN_ONLY);
                           });
        }

        @Test
        void parse_parsesFullPolicy() {
            var dsl = """
                    id = "org.example:full-policy:1.0.0"

                    [[slices]]
                    artifact = "org.example:service:1.0.0"

                    [security]
                    override_policy = "full"

                    [security.overrides]
                    "GET /api/v1/public/*" = "public"
                    """;

            BlueprintParser.parse(dsl)
                           .onFailureRun(Assertions::fail)
                           .onSuccess(blueprint -> {
                               assertThat(blueprint.securityOverrides().policy())
                                   .isEqualTo(SecurityOverridePolicy.FULL);
                               assertThat(blueprint.securityOverrides().entries()).hasSize(1);
                           });
        }

        @Test
        void parse_defaultsToEmptyOverrides_withNoSecuritySection() {
            var dsl = """
                    id = "org.example:no-security:1.0.0"

                    [[slices]]
                    artifact = "org.example:service:1.0.0"
                    """;

            BlueprintParser.parse(dsl)
                           .onFailureRun(Assertions::fail)
                           .onSuccess(blueprint -> {
                               assertThat(blueprint.securityOverrides().isEmpty()).isTrue();
                               assertThat(blueprint.securityOverrides().policy())
                                   .isEqualTo(SecurityOverridePolicy.STRENGTHEN_ONLY);
                           });
        }

        @Test
        void parse_defaultsPolicy_withOverridesButNoPolicy() {
            var dsl = """
                    id = "org.example:default-policy:1.0.0"

                    [[slices]]
                    artifact = "org.example:service:1.0.0"

                    [security.overrides]
                    "GET /api/health" = "public"
                    """;

            BlueprintParser.parse(dsl)
                           .onFailureRun(Assertions::fail)
                           .onSuccess(blueprint -> {
                               assertThat(blueprint.securityOverrides().entries()).hasSize(1);
                               assertThat(blueprint.securityOverrides().policy())
                                   .isEqualTo(SecurityOverridePolicy.STRENGTHEN_ONLY);
                           });
        }
    }

    @Nested
    class SchemaRequiredCases {

        @Test
        void parse_schemaRequired_defaultsToTrue_withNoDeploymentSection() {
            var dsl = """
                    id = "org.example:no-deployment:1.0.0"

                    [[slices]]
                    artifact = "org.example:service:1.0.0"
                    """;

            BlueprintParser.parse(dsl)
                           .onFailureRun(Assertions::fail)
                           .onSuccess(blueprint ->
                                              assertThat(blueprint.deploymentConfig().isEmpty()).isTrue()
                                     );
        }

        @Test
        void parse_schemaRequired_defaultsToTrue_withDeploymentSection() {
            var dsl = """
                    id = "org.example:default-schema:1.0.0"

                    [[slices]]
                    artifact = "org.example:service:1.0.0"

                    [deployment]
                    strategy = "rolling"
                    """;

            BlueprintParser.parse(dsl)
                           .onFailureRun(Assertions::fail)
                           .onSuccess(blueprint -> {
                               assertThat(blueprint.deploymentConfig().isPresent()).isTrue();
                               assertThat(blueprint.deploymentConfig().unwrap().schemaRequired()).isTrue();
                           });
        }

        @Test
        void parse_schemaRequired_parsedAsFalse() {
            var dsl = """
                    id = "org.example:no-schema:1.0.0"

                    [[slices]]
                    artifact = "org.example:service:1.0.0"

                    [deployment]
                    strategy = "rolling"
                    schema_required = false
                    """;

            BlueprintParser.parse(dsl)
                           .onFailureRun(Assertions::fail)
                           .onSuccess(blueprint -> {
                               assertThat(blueprint.deploymentConfig().isPresent()).isTrue();
                               assertThat(blueprint.deploymentConfig().unwrap().schemaRequired()).isFalse();
                           });
        }

        @Test
        void parse_schemaRequired_parsedAsTrue_whenExplicit() {
            var dsl = """
                    id = "org.example:explicit-schema:1.0.0"

                    [[slices]]
                    artifact = "org.example:service:1.0.0"

                    [deployment]
                    strategy = "canary"
                    schema_required = true
                    """;

            BlueprintParser.parse(dsl)
                           .onFailureRun(Assertions::fail)
                           .onSuccess(blueprint -> {
                               assertThat(blueprint.deploymentConfig().isPresent()).isTrue();
                               assertThat(blueprint.deploymentConfig().unwrap().schemaRequired()).isTrue();
                           });
        }
    }

    /// #4397: every TOML spelling of the deployment table reaches the deployment.
    @Nested
    class DeploymentSpellings {
        private static final String HEAD = "id = \"org.example:spelling:1.0.0\"\n";
        private static final String SLICES = "\n[[slices]]\nartifact = \"org.example:slice:1.0.0\"\n";
        private static final List<CanaryStageConfig> STAGES = List.of(CanaryStageConfig.canaryStageConfig(7, 3),
                                                                      CanaryStageConfig.canaryStageConfig(60, 9));
        private static final String INLINE_STAGES =
            "[{traffic_percent = 7, observation_minutes = 3}, {traffic_percent = 60, observation_minutes = 9}]";

        @Test
        void parse_readsDeployment_whenWrittenAsInlineTable() {
            assertSchemaNotRequired(HEAD + "deployment = { schema_required = false }\n" + SLICES);
        }

        @Test
        void parse_readsDeployment_whenWrittenAsInlineTableUnderQuotedKey() {
            assertSchemaNotRequired(HEAD + "\"deployment\" = { schema_required = false }\n" + SLICES);
        }

        @Test
        void parse_readsDeployment_whenWrittenAsDottedKey() {
            assertSchemaNotRequired(HEAD + "deployment.schema_required = false\n" + SLICES);
        }

        @Test
        void parse_readsDeployment_whenWrittenUnderQuotedHeader() {
            assertSchemaNotRequired(HEAD + SLICES + "[\"deployment\"]\nschema_required = false\n");
        }

        @Test
        void parse_readsStages_whenWholeDeploymentIsInline() {
            assertStages(HEAD + "deployment = { strategy = \"canary\", canary = { stages = " + INLINE_STAGES + " } }\n" + SLICES);
        }

        @Test
        void parse_readsStages_whenInlineTableUsesDottedKey() {
            assertStages(HEAD + "deployment = { strategy = \"canary\", canary.stages = " + INLINE_STAGES + " }\n" + SLICES);
        }

        @Test
        void parse_readsStages_whenCanaryIsAnInlineTableUnderTheHeader() {
            assertStages(HEAD + SLICES + "[deployment]\nstrategy = \"canary\"\ncanary = { stages = " + INLINE_STAGES + " }\n");
        }

        @Test
        void parse_readsStages_whenWrittenAsInlineArrayUnderSubTableHeader() {
            assertStages(HEAD + SLICES + "[deployment]\nstrategy = \"canary\"\n[deployment.canary]\nstages = " + INLINE_STAGES + "\n");
        }

        @Test
        void parse_refuses_whenInlineTableValueHasTheWrongType() {
            BlueprintParser.parse(HEAD + "deployment = { schema_required = \"no\" }\n" + SLICES)
                           .onSuccessRun(Assertions::fail);
        }

        @Test
        void declaresDeploymentTable_isTrue_forEveryInlineSpelling() {
            assertThat(BlueprintParser.declaresDeploymentTable("deployment = { schema_required = false }\n")).isTrue();
            assertThat(BlueprintParser.declaresDeploymentTable("deployment = {}\n")).isTrue();
        }

        private static void assertSchemaNotRequired(String dsl) {
            BlueprintParser.parse(dsl)
                           .onFailure(cause -> Assertions.fail(cause.message()))
                           .onSuccess(blueprint -> assertThat(blueprint.deploymentConfig()
                                                                       .map(DeploymentConfig::schemaRequired))
                               .isEqualTo(Option.some(false)));
        }

        private static void assertStages(String dsl) {
            BlueprintParser.parse(dsl)
                           .onFailure(cause -> Assertions.fail(cause.message()))
                           .onSuccess(blueprint -> assertThat(blueprint.deploymentConfig()
                                                                       .map(DeploymentConfig::canaryStages))
                               .isEqualTo(Option.some(STAGES)));
        }
    }
}
