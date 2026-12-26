// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.cli;

import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse.BodyHandler;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.pragmatica.http.HttpClientError;
import org.pragmatica.http.HttpOperations;
import org.pragmatica.http.HttpResult;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.portbind.HeldPort;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeFalse;


/// #4734 — a server that cannot be reached, a file that cannot be read and a refusal of the server each keep a message
/// that names the host, the file or the reason, and repeats no secret.
@Isolated
@Timeout(value = 120, unit = TimeUnit.SECONDS)
class EverydayFailureTest {
    private static final String MARK = "qzmark";
    private static final String KEY = "k" + MARK;

    private static final String USER_INFO = "operator:" + MARK + "@";

    private static final String LEFT_OUT = "The error message is left out";
    private static final String UNNAMED = "the configured server";

    @TempDir
    private Path home;

    private DeadEndpoint dead;
    private HttpServer server;
    private int refusal;
    private final SoftAssertions softly = new SoftAssertions();

    @BeforeEach
    void listen() throws IOException {
        dead = DeadEndpoint.start();
        server = HeldPort.httpServer();
        server.createContext("/", this::refuse);
        server.start();
    }

    /// Answers with the refusal under test, and repeats the key it was sent, as a gateway or a debugging proxy can.
    private void refuse(HttpExchange exchange) throws IOException {
        var sent = exchange.getRequestHeaders().getFirst("X-API-Key");
        var body = ("refused for key " + sent).getBytes(StandardCharsets.UTF_8);

        exchange.sendResponseHeaders(refusal, body.length);
        exchange.getResponseBody().write(body);
        exchange.close();
    }

    @AfterEach
    void report() {
        softly.assertAll();
    }

    @AfterEach
    void stop() throws IOException {
        server.stop(0);
        dead.close();
    }

    private InProcessCli.Outcome run(String lines, String... args) throws IOException {
        return run(Option.none(), lines, args);
    }

    private InProcessCli.Outcome run(Option<String> endpoint, String lines, String... args) throws IOException {
        var variables = new HashMap<>(System.getenv());

        variables.remove("AETHER_API_KEY");
        variables.remove("AETHER_ENDPOINT");
        endpoint.onPresent(address -> variables.put("AETHER_ENDPOINT", address));

        return InProcessCli.run(home,
                                variables,
                                Option.some(Files.writeString(home.resolve("repl-input"), lines)),
                                args);
    }

    /// Softly, so one run reports every command of a case.
    private void assertNamed(InProcessCli.Outcome outcome, String... named) {
        softly.assertThat(outcome.exit()).as(outcome.output()).isNotZero();
        softly.assertThat(outcome.output()).contains(named).doesNotContain(MARK).doesNotContain(LEFT_OUT);
    }

    private String deadAddress() {
        return "127.0.0.1:" + dead.port();
    }

    private String deadWithUserInfo() {
        return "http://" + USER_INFO + deadAddress();
    }

    private String jar() throws IOException {
        return Files.writeString(home.resolve("slice.jar"),
                                 "jar")
                    .toString();
    }

    private InProcessCli.Outcome deploy(String connect, String file) throws IOException {
        return run("", "--connect", connect, "artifacts", "deploy", file, "-g", "g", "-a", "a", "-v", "1.0.0");
    }

    @Test
    void unreachableServer_nodeCommand_namesNoServerForUserPart() throws IOException {
        assertNamed(run("", "--connect", deadWithUserInfo(), "status"), "Connection failed: " + UNNAMED);
    }

    @Test
    void unreachableServer_clusterCommand_namesNoServerForUserPart() throws IOException {
        assertNamed(run("", "--connect", deadWithUserInfo(), "cluster", "list-keys"), "Connection failed: " + UNNAMED);
    }

    @Test
    void unreachableServer_commandThatAnnouncesItsEndpoint_namesNoServerForUserPart() throws IOException {
        assertNamed(deploy(deadWithUserInfo(), jar()), "Endpoint: " + UNNAMED, "Connection failed: " + UNNAMED);
    }

    @Test
    void unreachableServer_sessionBanner_namesNoServerForUserPart() throws IOException {
        var outcome = run("exit\n", "--connect", deadWithUserInfo());

        assertThat(outcome.output()).contains("Connected to " + UNNAMED).doesNotContain(MARK, deadAddress());
    }

    @Test
    void unknownHost_namesHostAndSaysItCannotBeResolved() throws IOException {
        var reason = "the host name cannot be resolved";
        var userPart = run("", "--connect", "http://" + USER_INFO + "no-such-host.invalid:1", "status");

        assertNamed(userPart, UNNAMED, reason);
        softly.assertThat(userPart.output()).doesNotContain("no-such-host", "operator");
        assertNamed(run("", "--connect", "no-such-host.invalid:1", "cluster", "list-keys"),
                    "http://no-such-host.invalid:1",
                    reason);
    }

    private List<String[]> fileCommands(String file) {
        return List.of(new String[]{"artifacts", "deploy", file, "-g", "g", "-a", "a", "-v", "1.0.0"},
                       new String[]{"blueprints", "apply", file},
                       new String[]{"blueprints", "validate", file},
                       new String[]{"blueprints", "upload", file, "-g", "g", "-a", "a", "-v", "1.0.0"},
                       new String[]{"cluster", "apply", file},
                       new String[]{"cluster", "bootstrap", file, "--yes"});
    }

    private void assertFileNamed(String file, String reason) throws IOException {
        for (var command : fileCommands(file)) {
            var line = new ArrayList<>(List.of("--connect", deadAddress()));

            line.addAll(List.of(command));
            var outcome = run("", line.toArray(String[]::new));

            assertNamed(outcome, file, reason);
            softly.assertThat(outcome.output()).as(String.join(" ", command)).doesNotContain("\tat ");
        }
    }

    @Test
    void missingFileArgument_namesTheFile() throws IOException {
        assertFileNamed(home.resolve("absent").toString(),
                        "not");
    }

    @Test
    void directoryAsFileArgument_namesTheFileAndSaysWhy() throws IOException {
        var directory = Files.createDirectory(home.resolve("a-directory")).toString();

        assertFileNamed(directory, "it is a directory");
    }

    @Test
    void unreadableFileArgument_namesTheFileAndSaysWhy() throws IOException {
        var file = Files.writeString(home.resolve("locked"), "x");

        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("---------"));
        assumeFalse(Files.isReadable(file), "the user running the test reads any file");
        assertFileNamed(file.toString(), "permission denied");
    }

    @Test
    void unreadableConfigFile_namesTheFileAndSaysWhy() throws IOException {
        var directory = Files.createDirectory(home.resolve("aether.toml")).toString();
        var outcome = run("", "--config", directory, "status");

        assertThat(outcome.output()).contains(directory, "it is a directory").doesNotContain("\tat ");
    }

    @Test
    void unreadableArgumentFile_saysWhichArgument() throws IOException {
        var directory = Files.createDirectory(home.resolve("arguments"));

        assertNamed(run("", "status", "@" + directory), "The argument file could not be read (argument 2).");
    }

    private InProcessCli.Outcome refused(int status, String... command) throws IOException {
        refusal = status;
        var line = new ArrayList<>(List.of("--connect",
                                           "http://" + USER_INFO + "127.0.0.1:" + server.getAddress().getPort(),
                                           "--api-key",
                                           KEY));

        line.addAll(List.of(command));

        return run("", line.toArray(String[]::new));
    }

    @Test
    void refusalOfTheServer_nodeCommand_namesTheReason() throws IOException {
        assertNamed(refused(401, "status"), "Authentication required");
        assertNamed(refused(403, "status"), "Access denied");
        assertNamed(refused(409, "status"), "HTTP 409: refused for key");
        assertNamed(refused(500, "status"), "HTTP 500: refused for key");
    }

    @Test
    void refusalOfTheServer_clusterCommand_namesTheReason() throws IOException {
        assertNamed(refused(403, "cluster", "list-keys"), "403");
        assertNamed(refused(500, "cluster", "list-keys"), "500", "refused for key");
    }

    /// Addresses holding an `@`, each placing it somewhere else.
    private static final List<String> REACHING_THE_TRANSPORT = List.of("http://" + MARK + "/x@127.0.0.1:1",
                                                                       "http://op:4711/x@127.0.0.1:1",
                                                                       "http://op:4711#x@127.0.0.1:1");

    private static final List<String> REFUSED_AS_ADDRESSES = List.of("http://op:" + MARK + "/x@127.0.0.1:1",
                                                                     "http://op:qz mark@127.0.0.1:1");

    private void assertRefused(InProcessCli.Outcome outcome) {
        softly.assertThat(outcome.exit()).as(outcome.output()).isNotZero();
        assertNoPiece(outcome);
    }

    private void assertUnnamed(InProcessCli.Outcome outcome, String named) {
        assertRefused(outcome);
        softly.assertThat(outcome.output()).contains(named);
    }

    private void assertNoPiece(InProcessCli.Outcome outcome) {
        softly.assertThat(outcome.output()).doesNotContain(MARK, "qz mark", "op:4711", "//op", "127.0.0.1");
    }

    @Test
    void addressHoldingAtSign_isNotNamedInConnectionErrors() throws IOException {
        for (var address : REACHING_THE_TRANSPORT) {
            assertUnnamed(run("", "--connect", address, "status"), "Connection failed: " + UNNAMED);
            assertUnnamed(run("", "--connect", address, "cluster", "list-keys"), "Connection failed: " + UNNAMED);
            assertUnnamed(run("", "-vvv", "--connect", address, "status"), UNNAMED);
        }
    }

    @Test
    void addressHoldingAtSign_refusedAsAnAddress_isNotShown() throws IOException {
        for (var address : REFUSED_AS_ADDRESSES) {
            assertRefused(run("", "--connect", address, "status"));
            assertRefused(run("", "--connect", address, "cluster", "list-keys"));
            assertRefused(run("", "-vvv", "--connect", address, "status"));
        }
    }

    @Test
    void addressHoldingAtSign_isNotNamedByEndpointLineOrBanner() throws IOException {
        var address = REACHING_THE_TRANSPORT.get(1);
        var banner = run("exit\n", "--connect", address);

        assertUnnamed(deploy(address, jar()), "Endpoint: " + UNNAMED);
        assertNoPiece(banner);
        softly.assertThat(banner.output()).contains("Connected to " + UNNAMED);
        assertNoPiece(run("status\ncluster list-keys\nexit\n", "--connect", address));
    }

    @Test
    void addressHoldingAtSign_isNotNamedByTargetRefusals() throws IOException {
        var address = "http://op:" + MARK + "@127.0.0.1:1";

        assertUnnamed(run("", "--connect", address, "cluster", "rotate-key"), "-c/--connect " + UNNAMED);
        assertUnnamed(run("", "--connect", address, "cluster", "rotate-key", "--cluster", "prod"),
                      "-c/--connect " + UNNAMED);
        assertUnnamed(run("", "--connect", address, "cluster", "status", "--cluster", "prod"), "-c/--connect " + UNNAMED);
        assertUnnamed(run(Option.some(address), "", "cluster", "rotate-key"), "AETHER_ENDPOINT=" + UNNAMED);
    }

    /// A transport can put the host it was dialing into its own text, as a certificate mismatch does.
    @Test
    void addressHoldingAtSign_transportTextIsLeftOut() {
        var repeating = DeferredHttpOperations.deferredHttpOperations(() -> failingWith("No name matching " + MARK));

        softly.assertThat(failureOf(repeating, "http://op@127.0.0.1:1/"))
              .contains(UNNAMED, "IOException")
              .doesNotContain(MARK, "127.0.0.1");
        softly.assertThat(failureOf(repeating, "http://127.0.0.1:1/"))
              .contains("http://127.0.0.1:1", "No name matching " + MARK);
    }

    private static String failureOf(HttpOperations operations, String address) {
        return operations.sendString(HttpRequest.newBuilder().uri(URI.create(address)).build())
                         .await()
                         .fold(Cause::message, HttpResult::toString);
    }

    private static HttpOperations failingWith(String text) {
        return new HttpOperations() {
            @Override
            public <T> Promise<HttpResult<T>> send(HttpRequest request, BodyHandler<T> handler) {
                return HttpClientError.ConnectionFailed.connectionFailed(text, new IOException(text)).promise();
            }
        };
    }

    @Test
    void addressHoldingAtSign_silentServer_isNotNamed() throws IOException {
        try (var silent = HeldPort.tcp(50, InetAddress.getLoopbackAddress())) {
            var listening = "127.0.0.1:" + silent.getLocalPort();

            for (var address : List.of("http://op:" + MARK + "@" + listening, "http://" + listening + "/" + MARK + "@x")) {
                assertUnnamed(run("", "--connect", address, "--request-timeout", "1", "status"),
                              "no answer from " + UNNAMED);
                assertUnnamed(run("", "--connect", address, "--request-timeout", "1", "cluster", "list-keys"),
                              "no answer from " + UNNAMED);
            }
        }
    }
}
