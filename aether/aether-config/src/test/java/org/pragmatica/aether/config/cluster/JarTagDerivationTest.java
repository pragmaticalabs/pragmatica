// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.config.cluster;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// #2093 — the tag `deriveJarTag` produces for a version equals the tag the release workflow publishes for that version.
///
/// The convention: every release (an rc included) publishes under `v<version>`; a candidate under `v<version>-candidate`
/// (its version string already ends in `-candidate`, so the derivation never appends a second suffix). Two derivers exist
/// — [NodeUserDataRenderer#deriveJarTag] and `derive_jar_tag` in `tools/build-aether-vm-snapshot.sh` — and both are run
/// here over one fixture list, so a change to either that the other does not follow fails this test.
class JarTagDerivationTest {
    private static final String SNAPSHOT_SCRIPT = "tools/build-aether-vm-snapshot.sh";
    private static final String RELEASE_WORKFLOW = ".github/workflows/release.yml";

    /// version -> the tag the release workflow publishes for it.
    private static final Map<String, String> FIXTURES = fixtures();

    private static Map<String, String> fixtures() {
        var fixtures = new LinkedHashMap<String, String>();

        fixtures.put("1.2.3", "v1.2.3");
        fixtures.put("1.0.0-rc5", "v1.0.0-rc5");
        fixtures.put("1.0.0-alpha.4", "v1.0.0-alpha.4");
        fixtures.put("1.0.0-rc5-candidate", "v1.0.0-rc5-candidate");
        fixtures.put("1.0.0-candidate", "v1.0.0-candidate");
        fixtures.put("1.0.0-SNAPSHOT", "v1.0.0-SNAPSHOT");
        fixtures.put("1.0.0-rc5-jdk25", "v1.0.0-rc5-jdk25");
        fixtures.put("1.0.0+build.7", "v1.0.0+build.7");
        fixtures.put("", "vunknown");
        return fixtures;
    }

    @Test
    void deriveJarTag_releasedRc_isThePlainVersionTag() {
        assertThat(NodeUserDataRenderer.deriveJarTag("1.0.0-rc5"))
            .as("a released rc is published under v<version>, not v<version>-candidate")
            .isEqualTo("v1.0.0-rc5");
    }

    @Test
    void deriveJarTag_pinsReleaseRcAndCandidateCases() {
        FIXTURES.forEach((version, tag) -> assertThat(NodeUserDataRenderer.deriveJarTag(version)).as("version %s", version)
                                                                                                  .isEqualTo(tag));
    }

    @Test
    void deriveJarTag_blankVersion_isTheUnknownTag() {
        assertThat(NodeUserDataRenderer.deriveJarTag("   ")).as("whitespace-only version").isEqualTo("vunknown");
    }

    @Test
    void shellTwin_agreesWithJavaOnTheSharedFixtures() {
        FIXTURES.forEach((version, tag) -> assertThat(shellDerivedTag(version)).as("shell derive_jar_tag(%s)", version)
                                                                               .isEqualTo(NodeUserDataRenderer.deriveJarTag(version))
                                                                               .isEqualTo(tag));
    }

    @Test
    void releaseWorkflow_publishesUnderTheTagThatWasPushed() {
        var workflow = RepoPaths.read(RELEASE_WORKFLOW);

        assertThat(workflow).as("release.yml triggers on a pushed v* tag").contains("'v*'");
        assertThat(workflow).as("release.yml derives VERSION from the pushed tag, with no suffix rewriting")
                            .contains("VERSION=\"${GITHUB_REF#refs/tags/v}\"");
    }

    private static String shellDerivedTag(String version) {
        var script = RepoPaths.repoFile(SNAPSHOT_SCRIPT).toString();
        var command = "eval \"$(sed -n '/^derive_jar_tag()/,/^}/p' \"$1\")\"; derive_jar_tag \"$2\"";

        try {
            var process = new ProcessBuilder("bash", "-c", command, "bash", script, version).redirectErrorStream(true)
                                                                                                .start();
            var output = new String(process.getInputStream().readAllBytes()).strip();

            assertThat(process.waitFor(30, TimeUnit.SECONDS)).as("bash finished").isTrue();
            return output;
        } catch (IOException e) {
            throw new IllegalStateException("cannot run bash for " + script, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted running bash for " + script, e);
        }
    }
}
