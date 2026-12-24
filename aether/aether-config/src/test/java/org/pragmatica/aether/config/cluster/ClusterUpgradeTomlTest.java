// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.config.cluster;

import java.util.List;

import org.pragmatica.config.toml.TomlDocument;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.environment.ClusterName.clusterName;


/// #1543 part C: the committed TOML's `[cluster] version` is what replacements render. These pin the rewrite
/// (only that line, read back through the real parser, rendered into the replacement's image tag / jar URL) and the
/// detection of pins that would make the rewrite a no-op.
class ClusterUpgradeTomlTest {
    private static final String BASE = """
            config_version = "1.0.0"

            [cluster]
            name = "prod-cluster"
            version = "1.0.0" # operator note

            [operations.ports]
            cluster = 6000
            management = 5160
            app_http = 8070

            %s

            [source.eu-1]
            type = "cloud"
            provider = "hetzner"
            region = "eu-central"

            [source.eu-1.core]
            count = 3
            %s
            """;

    private static String toml(String runtimeTable, String coreRuntimeRef) {
        return BASE.formatted(runtimeTable, coreRuntimeRef);
    }

    @Test
    void withVersion_rewritesOnlyTheClusterVersionLine_keepingTheComment() {
        var original = toml("", "");
        var rewritten = ClusterUpgradeToml.withVersion(original, "1.1.0").unwrap();

        assertThat(rewritten).isEqualTo(original.replace("version = \"1.0.0\" # operator note",
                                                         "version = \"1.1.0\" # operator note"));
    }

    @Test
    void withVersion_leavesAVersionKeyInAnotherSectionAlone() {
        var original = toml("[runtime.node]\ntype = \"container\"\nversion = \"keep-me\"", "runtime = \"node\"");
        var rewritten = ClusterUpgradeToml.withVersion(original, "1.1.0").unwrap();

        assertThat(rewritten).contains("version = \"keep-me\"").contains("version = \"1.1.0\" # operator note");
        assertThat(ClusterBootstrapConfigParser.parse(rewritten).unwrap().cluster().version()).isEqualTo("1.1.0");
    }

    @Test
    void withVersion_refusesAConfigWithNoVersionLineUnderCluster() {
        var noVersion = toml("", "").replace("version = \"1.0.0\" # operator note\n", "");

        assertThat(ClusterUpgradeToml.withVersion(noVersion, "1.1.0").isFailure()).isTrue();
    }

    @Test
    void withVersion_refusesAVersionThatCouldBreakOutOfTheTomlString() {
        assertThat(ClusterUpgradeToml.withVersion(toml("", ""), "1.1.0\"\nname = \"x").isFailure()).isTrue();
    }

    /// The consequence the whole change exists for: a replacement rendered from the rewritten TOML boots the target.
    @Test
    void renderedReplacement_afterRewrite_carriesTheTargetImageTag() {
        var rewritten = ClusterUpgradeToml.withVersion(toml("", ""), "1.1.0").unwrap();

        assertThat(render(rewritten)).contains("aether-node:1.1.0").doesNotContain("aether-node:1.0.0");
    }

    @Test
    void renderedReplacement_afterRewrite_carriesTheTargetJarUrl() {
        var jvm = toml("[runtime.bare-metal]\ntype = \"jvm\"", "runtime = \"bare-metal\"");
        var rewritten = ClusterUpgradeToml.withVersion(jvm, "1.1.0").unwrap();

        assertThat(render(rewritten)).contains("/releases/download/v1.1.0/aether-node.jar");
    }

    @Test
    void pinnedRuntimeProfiles_namesAContainerProfileThatPinsAnImage() {
        assertThat(pinned(toml("[runtime.node]\ntype = \"container\"\nimage = \"registry/x:1.0.0\"",
                               "runtime = \"node\""))).containsExactly("node");
    }

    @Test
    void pinnedRuntimeProfiles_namesAJvmProfileThatPinsAJarUrl() {
        assertThat(pinned(toml("[runtime.bare-metal]\ntype = \"jvm\"\njar_url = \"https://h/x.jar\"",
                               "runtime = \"bare-metal\""))).containsExactly("bare-metal");
    }

    /// A hash names one build, so after a version change the node would refuse the JAR the URL then serves.
    @Test
    void pinnedRuntimeProfiles_namesAJvmProfileWhoseJarHashIsFixed() {
        assertThat(pinned(toml("[runtime.bare-metal]\ntype = \"jvm\"\njar_url = \"https://h/v{version}/x.jar\"\njar_sha256 = \"ab\"",
                               "runtime = \"bare-metal\""))).containsExactly("bare-metal");
    }

    @Test
    void upgradeRefusal_namesTheJarHashAsAPin() {
        var refusal = new ClusterConfigError.UpgradeVersionPinned("1.1.0", List.of("bare-metal"));

        assertThat(refusal.message()).contains("set jar_sha256").contains("leave jar_sha256 unset");
    }

    /// An image on a JVM profile (or a jar_url on a container profile) is never what the renderer launches, so it
    /// does not make the version ineffective.
    @Test
    void pinnedRuntimeProfiles_ignoresAFieldTheRuntimeTypeNeverLaunches() {
        assertThat(pinned(toml("[runtime.bare-metal]\ntype = \"jvm\"\nimage = \"registry/x:1.0.0\"",
                               "runtime = \"bare-metal\""))).isEmpty();
        assertThat(pinned(toml("[runtime.node]\ntype = \"container\"\njar_url = \"https://h/x.jar\"",
                               "runtime = \"node\""))).isEmpty();
    }

    @Test
    void pinnedRuntimeProfiles_ignoresAPinnedProfileNoRoleReferences() {
        assertThat(pinned(toml("[runtime.node]\ntype = \"container\"\nimage = \"registry/x:1.0.0\"", ""))).isEmpty();
    }

    @Test
    void pinnedRuntimeProfiles_aPinCarryingThePlaceholderFollowsTheVersion_isNotPinned() {
        assertThat(pinned(toml("[runtime.node]\ntype = \"container\"\nimage = \"registry/x:{version}\"", "runtime = \"node\""))).isEmpty();
        assertThat(pinned(toml("[runtime.bare-metal]\ntype = \"jvm\"\njar_url = \"https://h/v{version}/x.jar\"",
                               "runtime = \"bare-metal\""))).isEmpty();
    }

    @Test
    void render_placeholderInImage_isSubstitutedFromClusterVersion() {
        var tomlText = toml("[runtime.node]\ntype = \"container\"\nimage = \"registry/x:{version}\"", "runtime = \"node\"");
        var upgraded = ClusterUpgradeToml.withVersion(tomlText, "1.1.0").unwrap();

        assertThat(render(tomlText)).contains("registry/x:1.0.0");
        assertThat(render(upgraded)).contains("registry/x:1.1.0").doesNotContain("{version}");
    }

    @Test
    void render_placeholderInJarUrl_isSubstitutedFromClusterVersion() {
        var tomlText = toml("[runtime.bare-metal]\ntype = \"jvm\"\njar_url = \"https://h/v{version}/x.jar\"", "runtime = \"bare-metal\"");
        var upgraded = ClusterUpgradeToml.withVersion(tomlText, "1.1.0").unwrap();

        assertThat(render(upgraded)).contains("https://h/v1.1.0/x.jar").doesNotContain("{version}");
    }

    @Test
    void withVersion_crlfConfig_isRefusedWithAMessageNamingCrlf() {
        var result = ClusterUpgradeToml.withVersion(toml("", "").replace("\n", "\r\n"), "1.1.0");

        assertThat(result.isFailure()).isTrue();
        result.onFailure(cause -> assertThat(cause.message()).contains("CRLF"));
    }

    private static final String DOCKER_BASE = """
            config_version = "1.0.0"

            [cluster]
            name = "prod-cluster"
            version = "1.0.0"

            %s

            [source.dock]
            type = "docker"

            [source.dock.core]
            count = 3
            %s
            """;

    private static String dockerToml(String runtimeTable, String coreRuntimeRef) {
        return DOCKER_BASE.formatted(runtimeTable, coreRuntimeRef);
    }

    @Test
    void dockerSourcesWithoutVersionedImage_namesTheDockerSourceWhoseProfileDeclaresNoRuntime() {
        assertThat(unversionedDocker(dockerToml("", ""))).containsExactly("dock");
    }

    @Test
    void dockerSourcesWithoutVersionedImage_namesTheDockerSourceWhoseProfilePinsNoImage() {
        assertThat(unversionedDocker(dockerToml("[runtime.app]\ntype = \"docker\"", "runtime = \"app\""))).containsExactly("dock");
    }

    @Test
    void dockerSourcesWithoutVersionedImage_namesTheDockerSourceWhoseImageIsALiteral() {
        var runtime = "[runtime.app]\ntype = \"docker\"\nimage = \"registry/aether-node:1.0.0\"";

        assertThat(unversionedDocker(dockerToml(runtime, "runtime = \"app\""))).containsExactly("dock");
    }

    @Test
    void dockerSourcesWithoutVersionedImage_acceptsAnImageCarryingThePlaceholder() {
        var runtime = "[runtime.app]\ntype = \"docker\"\nimage = \"registry/aether-node:{version}\"";

        assertThat(unversionedDocker(dockerToml(runtime, "runtime = \"app\""))).isEmpty();
    }

    @Test
    void dockerSourcesWithoutVersionedImage_ignoresACloudSourceWithNoPin() {
        assertThat(unversionedDocker(toml("", ""))).isEmpty();
    }

    @Test
    void pinnedImageFor_resolvesThePlaceholderAtTheClusterVersion() {
        var runtime = "[runtime.app]\ntype = \"docker\"\nimage = \"registry/aether-node:{version}\"";
        var config = ClusterBootstrapConfigParser.parse(dockerToml(runtime, "runtime = \"app\"")).unwrap();

        assertThat(NodeUserDataRenderer.pinnedImageFor(config, config.sources().get("dock"), NodeRole.CORE).or("<none>"))
                .isEqualTo("registry/aether-node:1.0.0");
    }

    @Test
    void pinnedImageFor_isEmptyWhenTheRoleNamesNoProfile() {
        var config = ClusterBootstrapConfigParser.parse(dockerToml("", "")).unwrap();

        assertThat(NodeUserDataRenderer.pinnedImageFor(config, config.sources().get("dock"), NodeRole.CORE).isEmpty()).isTrue();
    }

    @Test
    void isUpgradeVersion_acceptsSemVerWithAnOptionalPreRelease_asOurOwnReleasesAre() {
        for (var version : List.of("1.0.0", "1.0.0-rc4", "1.0.0-rc5", "10.20.30", "1.2.3-alpha.1", "1.0.0-0", "1.0.0-x-y.7")) {
            assertThat(ClusterUpgradeToml.isUpgradeVersion(version)).as(version).isTrue();
        }
    }

    @Test
    void isUpgradeVersion_refusesAnythingElse() {
        for (var version : List.of("", " 1.0.0", "1.0", "v1.0.0", "1.0.0-", "1.0.0-01", "01.0.0", "1.0.0+build", "1.0.0-rc5+b", "abc", "1.0.0.0", "1.0.0-rc..5", "../1.0.0", "1.0.0 ")) {
            assertThat(ClusterUpgradeToml.isUpgradeVersion(version)).as("'" + version + "'").isFalse();
        }

        assertThat(ClusterUpgradeToml.isUpgradeVersion(null)).isFalse();
    }

    @Test
    void withVersion_rc4ToRc5_rewritesTheClusterVersion_andRendersTheRc5Tag() {
        var original = toml("[runtime.node]\ntype = \"container\"\nimage = \"registry/x:{version}\"", "runtime = \"node\"").replace("version = \"1.0.0\" # operator note", "version = \"1.0.0-rc4\"");
        var rewritten = ClusterUpgradeToml.withVersion(original, "1.0.0-rc5").unwrap();

        assertThat(ClusterBootstrapConfigParser.parse(rewritten).unwrap().cluster().version()).isEqualTo("1.0.0-rc5");
        assertThat(render(rewritten)).contains("registry/x:1.0.0-rc5").doesNotContain("1.0.0-rc4");
    }

    private static List<String> unversionedDocker(String toml) {
        return ClusterUpgradeToml.dockerSourcesWithoutVersionedImage(ClusterBootstrapConfigParser.parse(toml).unwrap());
    }

    private static List<String> pinned(String toml) {
        return ClusterUpgradeToml.pinnedRuntimeProfiles(ClusterBootstrapConfigParser.parse(toml).unwrap());
    }

    private static String render(String toml) {
        var config = ClusterBootstrapConfigParser.parse(toml).unwrap();

        return NodeUserDataRenderer.render(config,
                                           config.sources().get("eu-1"),
                                           NodeRole.CORE,
                                           "eu-1-core-0",
                                           0,
                                           "test-secret",
                                           clusterName("prod-cluster").unwrap(),
                                           TomlDocument.EMPTY,
                                           List.of(),
                                           List.of());
    }
}
