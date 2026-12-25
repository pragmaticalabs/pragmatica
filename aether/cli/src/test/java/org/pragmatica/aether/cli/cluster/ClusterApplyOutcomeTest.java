// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.cli.cluster;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import org.pragmatica.aether.cli.AetherCli;
import org.pragmatica.aether.cli.ExitCode;
import org.pragmatica.portbind.HeldPort;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;


/// #4480: `cluster apply` prints what the server says it did, and never claims an apply that did not happen.
@Timeout(value = 30, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class ClusterApplyOutcomeTest {
    private static final String CONFIG = "{\"version\":\"1.0.0\",\"configVersion\":7}";

    /// What the server sends; `ClusterConfigRoutesApplyTest` pins the outcome on its side.
    private static final String WOULD_STORE = "{\"clusterName\":\"prod\",\"fromVersion\":7,\"toVersion\":8,"
                                            + "\"plannedChanges\":[\"+ two more workers\"],\"changeCount\":1,\"rejectedCount\":0,\"outcome\":\"WOULD_STORE\"}";

    private static final String UNCHANGED = "{\"clusterName\":\"prod\",\"fromVersion\":7,\"toVersion\":7,"
                                          + "\"plannedChanges\":[],\"changeCount\":0,\"rejectedCount\":0,\"outcome\":\"UNCHANGED\"}";

    private static final String STORED = "{\"configVersion\":8,\"clusterName\":\"prod\",\"coreCount\":3,\"updatedAt\":1,\"outcome\":\"STORED\"}";

    /// A node that predates the outcome.
    private static final String NO_OUTCOME = "{\"configVersion\":8,\"clusterName\":\"prod\",\"coreCount\":3,\"updatedAt\":1}";

    @TempDir
    private Path directory;

    private HttpServer server;
    private final ByteArrayOutputStream stdout = new ByteArrayOutputStream();
    private final ByteArrayOutputStream stderr = new ByteArrayOutputStream();
    private volatile String applyResponse = STORED;
    private volatile String applyRequest = "";
    private volatile String postedTo = "";
    private final List<String> posts = new CopyOnWriteArrayList<>();
    private volatile int configStatus = 200;
    private volatile int postStatus = 200;

    @BeforeEach
    void start() throws Exception {
        server = HeldPort.httpServer();
        server.createContext("/api/v1/cluster/config", this::answer);
        server.start();
        ClusterHttpClient.setEndpointOverride("http://127.0.0.1:" + server.getAddress().getPort());
    }

    @AfterEach
    void stop() {
        server.stop(0);
        ClusterHttpClient.setEndpointOverride("");
    }

    private void answer(HttpExchange exchange) throws IOException {
        var posted = exchange.getRequestMethod().equals("POST");

        if (posted) {
            postedTo = exchange.getRequestURI().getPath();
            posts.add(postedTo);
            applyRequest = new String(exchange.getRequestBody().readAllBytes(),
                                      StandardCharsets.UTF_8);
        }

        var bytes = (posted
                     ? applyResponse
                     : CONFIG).getBytes(StandardCharsets.UTF_8);

        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(posted
                                     ? postStatus
                                     : configStatus,
                                     bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    /// Runs the command as an operator does.
    private int apply(String... options) throws IOException {
        var file = Files.writeString(directory.resolve("cluster.toml"), "config_version = \"1.0.0\"\n");
        var line = new String[options.length + 3];

        line[0] = "cluster";
        line[1] = "apply";
        line[2] = file.toString();
        System.arraycopy(options, 0, line, 3, options.length);
        var out = System.out;
        var err = System.err;

        System.setOut(new PrintStream(stdout, true, StandardCharsets.UTF_8));
        System.setErr(new PrintStream(stderr, true, StandardCharsets.UTF_8));
        try {
            return new picocli.CommandLine(new AetherCli()).execute(line);
        } finally {
            System.setOut(out);
            System.setErr(err);
        }
    }

    @Test
    void dryRun_sendsThePreviewRequest_andPrintsThePlan() throws IOException {
        applyResponse = WOULD_STORE;
        assertThat(apply("--dry-run")).isEqualTo(ExitCode.SUCCESS);
        assertThat(postedTo).isEqualTo("/api/v1/cluster/config-preview");
        assertThat(applyRequest).contains("\"expectedVersion\":7");
        assertThat(stdout.toString()).contains("Dry run: nothing was stored", "version 8", "+ two more workers")
                  .doesNotContain("Applied successfully");
    }

    /// A client that sends the plain apply keeps its request: same path, same two fields.
    @Test
    void apply_sendsTheApplyRequest_andSaysWhichVersionWasStored() throws IOException {
        assertThat(apply()).isEqualTo(ExitCode.SUCCESS);
        assertThat(postedTo).isEqualTo("/api/v1/cluster/config");
        assertThat(applyRequest).contains("\"expectedVersion\":7", "\"tomlContent\":").doesNotContain("dryRun");
        assertThat(stdout.toString()).contains("Configuration stored as version 8");
    }

    @Test
    void apply_withoutChanges_doesNotClaimToHaveApplied() throws IOException {
        applyResponse = UNCHANGED;
        assertThat(apply()).isEqualTo(ExitCode.SUCCESS);
        assertThat(stdout.toString()).contains("Nothing to change").doesNotContain("Applied", "Configuration stored as");
    }

    @Test
    void answerWithoutAnOutcome_fails_andClaimsNothing() throws IOException {
        applyResponse = NO_OUTCOME;
        assertThat(apply()).isEqualTo(ExitCode.ERROR);
        assertThat(stdout.toString()).doesNotContain("Applied", "Configuration stored as");
        assertThat(stderr.toString()).contains("did not report what it did");
    }

    /// A node without the preview route answers not-found. The dry run fails there, and nothing is sent to the apply path.
    @Test
    void dryRun_previewRouteMissing_fails_andSendsNoApply() throws IOException {
        postStatus = 404;
        assertThat(apply("--dry-run")).isEqualTo(ExitCode.ERROR);
        assertThat(posts).containsExactly("/api/v1/cluster/config-preview");
        assertThat(stdout.toString()).doesNotContain("Dry run", "Applied", "Configuration stored as");
    }

    /// Nothing stored yet: the read answers not-found, and the request goes out as version 0.
    @Test
    void dryRun_nothingStored_sendsThePreviewAsVersionZero() throws IOException {
        configStatus = 404;
        applyResponse = WOULD_STORE;
        assertThat(apply("--dry-run")).isEqualTo(ExitCode.SUCCESS);
        assertThat(posts).containsExactly("/api/v1/cluster/config-preview");
        assertThat(applyRequest).contains("\"expectedVersion\":0");
    }

    @Test
    void apply_nothingStored_sendsTheApplyAsVersionZero() throws IOException {
        configStatus = 404;
        assertThat(apply()).isEqualTo(ExitCode.SUCCESS);
        assertThat(posts).containsExactly("/api/v1/cluster/config");
        assertThat(applyRequest).contains("\"expectedVersion\":0");
    }

    /// Only not-found means nothing is stored. Any other failed read ends the command.
    @Test
    void apply_versionReadFails_sendsNothing() throws IOException {
        configStatus = 500;
        assertThat(apply()).isEqualTo(ExitCode.ERROR);
        assertThat(apply("--dry-run")).isEqualTo(ExitCode.ERROR);
        assertThat(posts).isEmpty();
    }
}
