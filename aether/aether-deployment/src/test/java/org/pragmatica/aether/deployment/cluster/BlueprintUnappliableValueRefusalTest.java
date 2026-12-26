// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.artifact.ArtifactId;
import org.pragmatica.aether.artifact.GroupId;
import org.pragmatica.aether.artifact.Version;
import org.pragmatica.aether.deployment.cluster.BlueprintPublishOwnershipTest.TestClusterNode;
import org.pragmatica.aether.deployment.cluster.BlueprintPublishOwnershipTest.TestKVStore;
import org.pragmatica.aether.resource.artifact.ArtifactFile;
import org.pragmatica.aether.resource.artifact.ArtifactStore;
import org.pragmatica.aether.slice.repository.Repository;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.Causes;

import static org.assertj.core.api.Assertions.assertThat;

/// A submitted `[deployment]` or `[security]` value that cannot be applied is refused, naming its key, on the body
/// publish, the artifact publish and validate.
class BlueprintUnappliableValueRefusalTest {
    private static final String COORDS = "org.example:app:1.0.0";
    private static final Cause NOT_IN_REPOSITORY = (Repository.Absent) () -> "Artifact not present in local repository";
    private static final Cause NOT_IN_STORE = Causes.cause("Artifact not present in artifact store");

    private static final String HEADER = """
            id = "org.example:app:1.0.0"

            [[slices]]
            artifact = "org.example:service:1.0.0"

            """;

    /// `root` holds keys written before the first header, `sections` follows the slices.
    private record Case(String root, String sections, String key) {
        Case(String sections, String key) {
            this("", sections, key);
        }

        String dsl() {
            return root + HEADER + sections;
        }
    }

    private static final List<Case> CASES = List.of(
        new Case("[deployment]\nschema_required = \"no\"", "deployment.schema_required"),
        new Case("[security]\noverride_policy = \"ful\"", "security.override_policy"),
        new Case("[security.overrides]\n\"GET /a\" = \"authentificated\"", "security.overrides.GET /a"),
        new Case("[security.overrides]\n\"GET /a\" = \"role:\"", "security.overrides.GET /a"),
        new Case("[security]\noverrides = { \"GET /a\" = \"public\" }", "security.overrides"),
        new Case("[deployment.canary]\nstages = [1]", "deployment.canary.stages"),
        new Case("[deployment]\nstrategy = \"canary\"\ncanary = { stages = 5 }", "deployment.canary.stages"),
        new Case("[deployment]\nstrategy = \"canary\"\ncanary = 5", "deployment.canary"),
        new Case("[[deployment.canary.stages]]\ntraffic_percent = \"10\"", "deployment.canary.stages[0].traffic_percent"),
        new Case("[[deployment.canary.stages]]\nobservation_minutes = 1.5", "deployment.canary.stages[0].observation_minutes"),
        new Case("[[deployment.canary.stages]]\ntraffic_percent = 4294967306", "deployment.canary.stages[0].traffic_percent"),
        new Case("[deployment]\nstrategy = \"rolling\"\nmax_error_rate = \"low\"", "deployment.max_error_rate"),
        new Case("[deployment]\nstrategy = \"rolling\"\nmax_latency_ms = \"slow\"", "deployment.max_latency_ms"),
        new Case("[deployment]\nstrategy = \"rolling\"\ndrain_timeout_ms = \"soon\"", "deployment.drain_timeout_ms"),
        new Case("[[deployment]]\nschema_required = false", "[[deployment]]"),
        new Case("[[security]]\noverride_policy = \"full\"", "[[security]]"),
        new Case("[[security.overrides]]\n\"GET /a\" = \"role:admin\"", "[[security.overrides]]"),
        new Case("[[deployment.canary]]\nstages = 1", "[[deployment.canary]]"),
        new Case("\"security.overrides\" = { \"GET /x\" = \"role:admin\" }\n", "", "\"security.overrides\""),
        new Case("'deployment.canary' = { stages = 1 }\n", "", "\"deployment.canary\""));

    @Test
    void bodyPublish_andValidate_refuseNamingTheKey() {
        var softly = new SoftAssertions();

        for (var refused : CASES) {
            var service = service(refused.dsl());

            softly.assertThat(failureOf(service.publish(refused.dsl())))
                  .as("publish %s", refused.dsl())
                  .contains(refused.key());
            softly.assertThat(service.validate(refused.dsl()).fold(Cause::message, _ -> "accepted"))
                  .as("validate %s", refused.dsl())
                  .contains(refused.key());
        }

        softly.assertAll();
    }

    @Test
    void artifactPublish_refusesNamingTheKey() {
        var softly = new SoftAssertions();

        for (var refused : CASES) {
            softly.assertThat(failureOf(service(refused.dsl()).publishFromArtifact(COORDS + ":blueprint")))
                  .as("publishFromArtifact %s", refused.dsl())
                  .contains(refused.key());
        }

        softly.assertAll();
    }

    /// A blueprint holding a name nothing reads, and what the refusal has to say about it.
    private record Unread(String sections, String name, String nearest) {
        String dsl() {
            return HEADER + sections;
        }
    }

    private static final List<Unread> UNREAD = List.of(
        new Unread("[deployment]\nschema_requird = true", "[deployment] schema_requird", "[deployment] schema_required"),
        new Unread("[security.overrides.extra]\n\"GET /x\" = \"public\"", "[security.overrides.extra]", ""),
        new Unread("[security]\n\"GET /x\" = \"authenticated\"", "[security] \"GET /x\"", ""),
        new Unread("[resources]\ncpu = \"2\"", "[resources]", ""),
        new Unread("[config]", "[config]", ""),
        new Unread("[securty]\noverride_policy = \"full\"", "[securty]", "[security]"));

    @Test
    void everyRoute_refusesAnUnreadName() {
        var softly = new SoftAssertions();

        for (var refused : UNREAD) {
            var service = service(refused.dsl());
            var answers = List.of(failureOf(service.publish(refused.dsl())),
                                  service.validate(refused.dsl()).fold(Cause::message, _ -> "accepted"),
                                  failureOf(service.publishFromArtifact(COORDS + ":blueprint")));

            for (var answer : answers) {
                softly.assertThat(answer)
                      .as(refused.dsl())
                      .contains(refused.name())
                      .contains(refused.nearest());
            }
        }

        softly.assertAll();
    }

    @Test
    void stageListOfNonTables_underAStrategy_isATypedRefusalOnBothRoutes() {
        var dsl = HEADER + "[deployment]\nstrategy = \"canary\"\n\n[deployment.canary]\nstages = [1]";

        assertThat(failureOf(service(dsl).publish(dsl))).contains("deployment.canary.stages");
        assertThat(failureOf(service(dsl).publishFromArtifact(COORDS + ":blueprint"))).contains("deployment.canary.stages");
    }

    private static String failureOf(Promise<?> publish) {
        return publish.await(TimeSpan.timeSpan(10).seconds())
                      .fold(Cause::message, _ -> "published");
    }

    private static BlueprintService service(String blueprintToml) {
        var store = new TestKVStore();
        store.commitLeader();

        return BlueprintService.blueprintService(new TestClusterNode(store),
                                                 store,
                                                 _ -> NOT_IN_REPOSITORY.promise(),
                                                 artifactStore(blueprintJar(blueprintToml)));
    }

    private static byte[] blueprintJar(String blueprintToml) {
        var bytes = new ByteArrayOutputStream();

        try (var zip = new ZipOutputStream(bytes)) {
            zip.putNextEntry(new ZipEntry("META-INF/blueprint.toml"));
            zip.write(blueprintToml.getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }

        return bytes.toByteArray();
    }

    private static ArtifactStore artifactStore(byte[] blueprintJar) {
        return new ArtifactStore() {
            @Override public Promise<DeployResult> deploy(ArtifactFile file, byte[] content) {
                return NOT_IN_STORE.promise();
            }

            @Override public Promise<byte[]> resolve(ArtifactFile file) {
                return Promise.success(blueprintJar);
            }

            @Override public Promise<ResolvedArtifact> resolveWithMetadata(ArtifactFile file) {
                return NOT_IN_STORE.promise();
            }

            @Override public Promise<Boolean> exists(ArtifactFile file) {
                return Promise.success(false);
            }

            @Override public Promise<Option<ArtifactMetadata>> metadata(ArtifactFile file) {
                return Promise.success(Option.none());
            }

            @Override public Promise<List<Version>> versions(GroupId groupId, ArtifactId artifactId) {
                return Promise.success(List.of());
            }

            @Override public Promise<Unit> archive(Artifact artifact) {
                return Promise.unitPromise();
            }

            @Override public Metrics metrics() {
                return new Metrics(0, 0, 0L);
            }
        };
    }
}
