// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.cli.cluster;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import org.pragmatica.aether.cli.AetherCli;
import org.pragmatica.portbind.HeldPort;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;


/// #2745 — `cluster apply` and `destroy` behind a broken saved API-key file, through the real entrypoint on the active
/// context. Requests are what the listener received; compute actions are what a stand-in `docker` executable on the
/// child's `PATH` was asked to do. `apply_savedKey_theRequestCarriesIt` is the control for the request recorder: it shows
/// that an apply reaches the listener, so its silence in the refusals means something.
class ClusterApplyBrokenKeyCliTest {
    private static final String SAVED_KEY = "saved-key-2745";

    @TempDir
    Path home;

    private HttpServer cluster;
    private final List<String> requests = new CopyOnWriteArrayList<>();

    @BeforeEach
    void registeredCluster() throws IOException {
        cluster = HeldPort.httpServer();
        cluster.createContext("/", this::recordAndRefuse);
        cluster.start();
        Files.createDirectories(savedKeyFile().getParent());
        Files.writeString(savedKeyFile(), SAVED_KEY);
        Files.writeString(home.resolve(".aether").resolve("clusters.toml"),
                          "[current]\ncontext = \"fresh\"\n\n[clusters.fresh]\nendpoint = \"http://127.0.0.1:" + cluster.getAddress()
                                                                                                                        .getPort()
                         + "\"\napi_key_env = \"AETHER_FRESH_API_KEY\"\n");
        writeStandInDocker();
    }

    private void recordAndRefuse(HttpExchange exchange) throws IOException {
        requests.add(exchange.getRequestMethod()
                    + " " + exchange.getRequestURI().getPath()
                    + " key=" + exchange.getRequestHeaders().getFirst("X-API-Key"));
        var body = "{}".getBytes(StandardCharsets.UTF_8);

        exchange.sendResponseHeaders(500, body.length);
        exchange.getResponseBody().write(body);
        exchange.close();
    }

    @AfterEach
    void stop() {
        cluster.stop(0);
    }

    private void writeStandInDocker() throws IOException {
        var script = Files.createDirectories(home.resolve("bin")).resolve("docker");

        Files.writeString(script,
                          """
                #!/bin/sh
                echo "$*" >> "%s"
                case "$1" in
                    ps) printf 'srv-1\\tn-1\\trunning\\tfresh\\tcore\\tn-1\\n' ;;
                    inspect) echo fresh ;;
                esac
                """.formatted(dockerLog()));
        assertThat(script.toFile().setExecutable(true)).isTrue();
    }

    private Path dockerLog() {
        return home.resolve("docker-calls.log");
    }

    private Path savedKeyFile() {
        return home.resolve(".aether")
                   .resolve("clusters")
                   .resolve("fresh")
                   .resolve("api-key");
    }

    private Path config() throws IOException {
        return Files.writeString(home.resolve("aether-cluster.toml"),
                                 """
                config_version = "1.0.0"
                [cluster]
                name = "fresh"
                version = "1.0.0"
                [source.local]
                type = "docker"
                [source.local.core]
                count = 1
                """);
    }

    private record CliRun(int exit, String output) {}

    private CliRun runCli(String... args) throws IOException, InterruptedException {
        var command = new ArrayList<String>();

        command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        command.add("-XX:+UseCompactObjectHeaders");
        command.add("-Duser.home=" + home);
        command.add("-cp");
        command.add(System.getProperty("java.class.path"));
        command.add(AetherCli.class.getName());
        command.addAll(List.of(args));
        var output = Files.createTempFile(home, "cli-", ".out");
        var builder = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(output.toFile());

        builder.environment().remove("AETHER_API_KEY");
        builder.environment().remove("HCLOUD_TOKEN");
        builder.environment().put("AETHER_FRESH_API_KEY", "stale-exported-key");
        builder.environment().put("PATH",
                                  home.resolve("bin") + ":" + System.getenv("PATH"));
        var process = builder.redirectInput(ProcessBuilder.Redirect.from(new File("/dev/null"))).start();

        if (!process.waitFor(60, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            fail("CLI did not exit within 60 s; output so far:\n" + Files.readString(output));
        }

        return new CliRun(process.exitValue(), Files.readString(output));
    }

    private void assertRefusedBeforeAnyRequestOrComputeCall(String... args) throws Exception {
        Files.writeString(savedKeyFile(), "");
        var run = runCli(args);

        assertThat(requests).as("no request leaves; output:\n%s", run.output()).isEmpty();
        assertThat(dockerLog()).as("nothing is asked of the compute provider; output:\n%s", run.output()).doesNotExist();
        assertThat(run.output()).as("the error names the file and the reason")
                  .contains(savedKeyFile().toString())
                  .contains("is empty")
                  .doesNotContain("stale-exported-key");
        assertThat(run.exit()).as("output:\n%s", run.output()).isNotZero();
    }

    private void assertAskedWithKey(CliRun run, String key) {
        assertThat(requests).as("output:\n%s", run.output()).containsExactly("GET /api/v1/cluster/config key=" + key);
    }

    @Test
    void apply_savedKey_theRequestCarriesIt() throws Exception {
        assertAskedWithKey(runCli("cluster", "apply", config().toString()), SAVED_KEY);
    }

    @Test
    void apply_explicitKeyAndEmptyKeyFile_theExplicitKeyTravels() throws Exception {
        Files.writeString(savedKeyFile(), "");
        assertAskedWithKey(runCli("--api-key", "explicit-key", "cluster", "apply", config().toString()),
                           "explicit-key");
    }

    @Test
    void apply_absentKeyFile_theRecordedEnvKeyTravels() throws Exception {
        Files.delete(savedKeyFile());
        assertAskedWithKey(runCli("cluster", "apply", config().toString()), "stale-exported-key");
    }

    @Test
    void apply_emptyKeyFile_nothingIsRequested() throws Exception {
        assertRefusedBeforeAnyRequestOrComputeCall("cluster", "apply", config().toString());
    }

    @Test
    void dryRun_emptyKeyFile_nothingIsRequested() throws Exception {
        assertRefusedBeforeAnyRequestOrComputeCall("cluster", "apply", "--dry-run", config().toString());
    }

    @Test
    void destroyWithReaping_emptyKeyFile_nothingIsRequestedAndNothingReaped() throws Exception {
        assertRefusedBeforeAnyRequestOrComputeCall("cluster", "destroy", "--cluster", "fresh", "--yes");
    }
}
