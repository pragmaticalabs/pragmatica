// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.config.cluster;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.pragmatica.config.toml.TomlDocument;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import static org.pragmatica.aether.environment.ClusterName.clusterName;
import static org.assertj.core.api.Assertions.assertThat;


/// #4344 — no release JAR is installed unless `SHA256SUMS` of the same release has a line for it and the hash matches.
///
/// The two places that do this in shell, the rendered JVM cloud-init and the cloud-init `build-aether-vm-snapshot.sh`
/// generates, are RUN here against a stub `curl`, so a test sees what the node would be left with.
class ReleaseJarChecksumTest {
    private static final String SNAPSHOT_SCRIPT = "tools/build-aether-vm-snapshot.sh";
    private static final String VERSION = "1.0.0";

    private static final String RELEASE_URL = "https://github.com/pragmaticalabs/pragmatica/releases/download/v1.0.0/aether-node.jar";

    private static final String MIRROR_URL = "https://mirror.example/builds/aether-node.jar";
    private static final String JAR = "release jar bytes";

    private static final String STUB_CURL = """
            #!/bin/sh
            out=
            url=
            while [ $# -gt 0 ]; do
                case "$1" in
                    -o) out=$2; shift 2 ;;
                    -*) shift ;;
                    *) url=$1; shift ;;
                esac
            done
            echo "$url" >> "$STUB_LOG"
            source="$STUB_SERVE/${url##*/}"
            [ -f "$source" ] || { echo "curl: (22) The requested URL returned error: 404 $url" >&2; exit 22; }
            cp "$source" "$out"
            """;

    private static final String JVM_CONFIG = """
            config_version = "1.0.0"

            [cluster]
            name = "prod-cluster"
            version = "1.0.0"

            [operations.ports]
            cluster = 6000
            management = 5160
            app_http = 8070

            [runtime.bare-metal]
            type = "jvm"
            %s

            [source.eu-1]
            type = "cloud"
            provider = "hetzner"
            region = "eu-central"

            [source.eu-1.core]
            count = 3
            runtime = "bare-metal"
            """;

    /// Runs `cmd_build` with the cloud and ssh calls stubbed; the wait for cloud-init fails.
    private static final String BUILD_HARNESS = """
        set -euo pipefail
        eval "$(sed -n '/^cmd_build()/,/^}/p' "$1")"
        DELETED="$2"
        AETHER_SSH_KEY=/dev/null RUNTIME=jvm AETHER_VERSION_RESOLVED=1.0.0
        VM_NAME_PREFIX=snapshot VM_TYPE=type VM_LOCATION=location VM_IMAGE=image
        log_info() { :; }; log_warn() { :; }; log_err() { :; }; log_step() { :; }; log_ok() { :; }
        resolve_ssh_pubkey() { echo key; }
        ensure_ssh_key_uploaded() { echo 1; }
        resolve_jar_url() { echo url; }
        build_cloud_init_jvm() { echo cloud-config; }
        openssl() { echo abc; }
        jq() { case "$1" in -r) cat >/dev/null ;; esac; echo 42; }
        hcloud_post_json() { echo '{}'; }
        hcloud_delete() { printf '%s\\n' "$1" >> "$DELETED"; }
        wait_server_running() { return 0; }
        wait_cloud_init_done() { return 2; }
        cmd_build
        """;

    @TempDir
    Path workDir;

    private Path serve;
    private Path installDir;
    private Path stubBin;

    enum Place {
        CLOUD_INIT,
        SNAPSHOT
    }

    record Run(int exitCode, String output) {}

    @BeforeEach
    void layOutStubs() throws IOException {
        serve = Files.createDirectories(workDir.resolve("serve"));
        installDir = workDir.resolve("opt-aether");
        stubBin = Files.createDirectories(workDir.resolve("bin"));
        var curl = stubBin.resolve("curl");

        Files.writeString(curl, STUB_CURL);
        assertThat(curl.toFile().setExecutable(true)).isTrue();
        Files.writeString(serve.resolve("aether-node.jar"), JAR);
    }

    @ParameterizedTest
    @EnumSource(Place.class)
    void releaseJar_matchingSums_isInstalled(Place place) {
        serveSums(sha256(JAR) + "  aether-node.jar\n");
        var run = install(place, RELEASE_URL, "");

        assertThat(run.exitCode()).as(run.output()).isZero();
        assertThat(installDir.resolve("aether-node.jar")).hasContent(JAR);
    }

    /// Releases published before #2235 list build paths: only the last path segment of the listed name counts.
    @ParameterizedTest
    @EnumSource(Place.class)
    void releaseJar_sumsListingBuildPath_isInstalled(Place place) {
        serveSums(sha256(JAR) + " *aether/node/target/aether-node.jar\n");
        var run = install(place, RELEASE_URL, "");

        assertThat(run.exitCode()).as(run.output()).isZero();
        assertThat(installDir.resolve("aether-node.jar")).hasContent(JAR);
    }

    @ParameterizedTest
    @EnumSource(Place.class)
    void releaseJar_missingSumsFile_isRefused(Place place) {
        var run = install(place, RELEASE_URL, "");

        assertRefused(run, "could not download SHA256SUMS");
    }

    @ParameterizedTest
    @EnumSource(Place.class)
    void releaseJar_noLineForTheJar_isRefused(Place place) {
        serveSums(sha256(JAR) + "  old-aether-node.jar\n" + sha256(JAR) + "  aether-node.jar.asc\n");
        var run = install(place, RELEASE_URL, "");

        assertRefused(run, "SHA256SUMS has no entry for aether-node.jar");
    }

    @ParameterizedTest
    @EnumSource(Place.class)
    void releaseJar_wrongHash_isRefused(Place place) {
        serveSums(sha256("another build") + "  aether-node.jar\n");
        var run = install(place, RELEASE_URL, "");

        assertRefused(run, "checksum mismatch for aether-node.jar");
    }

    /// A configured URL that points into our releases is a release JAR like the derived one.
    @ParameterizedTest
    @EnumSource(Place.class)
    void configuredReleaseUrl_wrongHash_isRefused(Place place) {
        serveSums(sha256("another build") + "  aether-node.jar\n");
        var run = install(place,
                          "https://github.com/PragmaticaLabs/pragmatica/releases/latest/download/aether-node.jar",
                          "");

        assertRefused(run, "checksum mismatch for aether-node.jar");
    }

    /// The two checks are independent: passing one does not excuse the other.
    @ParameterizedTest
    @EnumSource(Place.class)
    void releaseJar_matchingGivenHashWrongSums_isRefused(Place place) {
        serveSums(sha256("another build") + "  aether-node.jar\n");
        var run = install(place, RELEASE_URL, sha256(JAR));

        assertRefused(run, "checksum mismatch for aether-node.jar");
    }

    @ParameterizedTest
    @EnumSource(Place.class)
    void releaseJar_matchingSumsWrongGivenHash_isRefused(Place place) {
        serveSums(sha256(JAR) + "  aether-node.jar\n");
        var run = install(place, RELEASE_URL, sha256("another build"));

        assertRefused(run, "checksum mismatch for aether-node.jar (");
    }

    @ParameterizedTest
    @EnumSource(Place.class)
    void otherUrl_withoutHash_isInstalledAndReportedUnverified(Place place) {
        var run = install(place, MIRROR_URL, "");

        assertThat(run.exitCode()).as(run.output()).isZero();
        assertThat(run.output()).contains("aether-node.jar was NOT verified");
        assertThat(installDir.resolve("aether-node.jar")).hasContent(JAR);
    }

    @ParameterizedTest
    @EnumSource(Place.class)
    void otherUrl_matchingGivenHash_isInstalled(Place place) {
        var run = install(place, MIRROR_URL, sha256(JAR).toUpperCase(java.util.Locale.ROOT));

        assertThat(run.exitCode()).as(run.output()).isZero();
        assertThat(run.output()).doesNotContain("NOT verified");
        assertThat(installDir.resolve("aether-node.jar")).hasContent(JAR);
    }

    @ParameterizedTest
    @EnumSource(Place.class)
    void otherUrl_wrongGivenHash_isRefused(Place place) {
        var run = install(place, MIRROR_URL, sha256("another build"));

        assertRefused(run, "checksum mismatch for aether-node.jar");
    }

    /// A refused JAR ends the snapshot build through `exit`, which must not leave the paid build VM running.
    @Test
    void snapshotBuild_cloudInitFails_deletesTheBuildVm() {
        var harness = workDir.resolve("build.sh");
        var deleted = workDir.resolve("deleted");

        write(harness, BUILD_HARNESS);
        var run = exec(List.of("bash",
                               harness.toString(),
                               RepoPaths.repoFile(SNAPSHOT_SCRIPT).toString(),
                               deleted.toString()));

        assertThat(run.exitCode()).as(run.output()).isEqualTo(2);
        assertThat(deleted).as(run.output()).hasContent("/servers/42");
    }

    private void assertRefused(Run run, String reason) {
        assertThat(run.exitCode()).as(run.output()).isNotZero();
        assertThat(run.output()).contains("aether-node.jar refused").contains(reason);
        assertThat(installDir.resolve("aether-node.jar")).doesNotExist();
        assertThat(installDir.resolve("aether-node.jar.unverified")).doesNotExist();
        assertThat(installDir.resolve(".snapshot-prepared")).doesNotExist();
    }

    private void serveSums(String content) {
        write(serve.resolve("SHA256SUMS"), content);
    }

    private Run install(Place place, String jarUrl, String givenSha256) {
        return switch (place) {
            case CLOUD_INIT -> runCloudInit(jarUrl, givenSha256);
            case SNAPSHOT -> runSnapshot(jarUrl, givenSha256);
        };
    }

    private Run runCloudInit(String jarUrl, String givenSha256) {
        var pins = new ArrayList<String>();

        if (!jarUrl.equals(RELEASE_URL)) {
            pins.add("jar_url = \"" + jarUrl + "\"");
        }

        if (!givenSha256.isEmpty()) {
            pins.add("jar_sha256 = \"" + givenSha256 + "\"");
        }

        var rendered = renderJvm(String.join("\n", pins));
        var start = rendered.indexOf("mkdir -p /opt/aether\n");
        var end = rendered.indexOf("\nfi\n", start);

        assertThat(start).as("JVM install block").isNotNegative();
        assertThat(end).as("end of JVM install block").isGreaterThan(start);

        return run("bash", "set -euo pipefail\n" + rendered.substring(start, end + 4));
    }

    /// cloud-init joins the `runcmd` entries into one `sh` script without `set -e`; the entries from the install
    /// directory on are joined the same way, so a refusal must stop the script before the marker is written.
    private Run runSnapshot(String jarUrl, String givenSha256) {
        var command = "eval \"$(sed -n '/^jar_install_fragment()/,/^}/p;/^build_cloud_init_jvm()/,/^}/p' \"$1\")\"; "
                    + "AETHER_VERSION_RESOLVED=\"$2\"; JAR_SHA256_OVERRIDE=\"$4\"; build_cloud_init_jvm \"$3\"";
        var generated = exec(List.of("bash",
                                     "-c",
                                     command,
                                     "bash",
                                     RepoPaths.repoFile(SNAPSHOT_SCRIPT).toString(),
                                     VERSION,
                                     jarUrl,
                                     givenSha256));

        assertThat(generated.exitCode()).as(generated.output()).isZero();

        return run("sh", runcmdFromInstallDir(generated.output()));
    }

    private static String runcmdFromInstallDir(String cloudConfig) {
        var lines = cloudConfig.lines().toList();
        var script = new StringBuilder();
        var from = lines.indexOf("  - mkdir -p /opt/aether");

        assertThat(from).as("runcmd creates the install directory:\n%s", cloudConfig).isNotNegative();
        for (var line : lines.subList(from, lines.size())) {
            script.append(runcmdLine(line)).append('\n');
        }

        return script.toString();
    }

    private static String runcmdLine(String line) {
        if (line.equals("  - |")) {
            return "";
        }

        if (line.startsWith("  - '")) {
            return line.substring(5,
                                  line.length() - 1)
                       .replace("''", "'");
        }

        return line.startsWith("  - ")
               ? line.substring(4)
               : line.replaceFirst("^ {4}", "");
    }

    private Run run(String shell, String script) {
        var file = workDir.resolve("fragment.sh");

        write(file,
              script.replace("/opt/aether", installDir.toString()));

        return exec(List.of(shell, file.toString()));
    }

    private Run exec(List<String> command) {
        var builder = new ProcessBuilder(command).redirectErrorStream(true);

        builder.environment()
               .putAll(Map.of("PATH",
                              stubBin + ":" + System.getenv("PATH"),
                              "STUB_SERVE",
                              serve.toString(),
                              "STUB_LOG",
                              workDir.resolve("curl.log").toString()));
        try {
            var process = builder.start();
            var output = new String(process.getInputStream().readAllBytes(),
                                    StandardCharsets.UTF_8);

            assertThat(process.waitFor(30, TimeUnit.SECONDS)).as("shell finished").isTrue();

            return new Run(process.exitValue(), output);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();

            throw new IllegalStateException("interrupted running " + command, e);
        }
    }

    private static String renderJvm(String runtimeExtra) {
        var config = ClusterBootstrapConfigParser.parse(JVM_CONFIG.formatted(runtimeExtra)).unwrap();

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

    private static void write(Path file, String content) {
        try {
            Files.writeString(file, content);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static String sha256(String content) {
        try {
            var digest = MessageDigest.getInstance("SHA-256").digest(content.getBytes(StandardCharsets.UTF_8));

            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
