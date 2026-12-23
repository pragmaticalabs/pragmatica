// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.cli;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import org.pragmatica.portbind.HeldPort;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.fail;


/// #2133 — the state a successful `aether cluster bootstrap` leaves behind, driven through the real
/// entrypoint with the operator's NEXT shell: the bootstrapped cluster is the active context
/// (`BootstrapPhasePost.registerAndActivate`, pinned by `BootstrapPhasePostContextTest`), its key is in
/// `~/.aether/clusters/<name>/api-key` (`BootstrapPhaseFormation.persistApiKeyFile`), and the registry
/// entry names the env var `AETHER_<NAME>_API_KEY` — which a new shell does NOT have set. A plain
/// `aether status` / `aether cluster topology` must still carry the cluster's key; what is asserted is the
/// `X-API-Key` header the listener received, not a log line.
///
/// `AetherCliEndpointPrecedenceTest` cannot see this: it exports the context's env var into the child,
/// which a fresh shell after bootstrap never has.
class AetherCliPostBootstrapKeyTest {
    private static final String BOOTSTRAP_KEY = "bootstrap-generated-key-2133";
    private static final String OTHER_KEY = "key-of-the-other-cluster";

    @TempDir
    Path home;

    private HttpServer cluster;
    private final List<String> requests = new CopyOnWriteArrayList<>();
    private HttpServer otherCluster;
    private final List<String> otherRequests = new CopyOnWriteArrayList<>();

    private static HttpServer recordingServer(List<String> received) throws IOException {
        var server = HeldPort.httpServer();

        server.createContext("/",
                             exchange -> {
                                 received.add(exchange.getRequestMethod()
                                             + " " + exchange.getRequestURI()
                                                             .getPath()
                                             + " key=" + exchange.getRequestHeaders()
                                                                 .getFirst("X-API-Key"));
                                 var body = "{}".getBytes(StandardCharsets.UTF_8);

                                 exchange.sendResponseHeaders(200, body.length);
                                 exchange.getResponseBody()
                                         .write(body);
                                 exchange.close();
                             });
        server.start();

        return server;
    }

    @BeforeEach
    void postBootstrapState() throws IOException {
        cluster = recordingServer(requests);
        var dir = home.resolve(".aether");

        Files.createDirectories(dir.resolve("clusters").resolve("fresh"));
        Files.writeString(dir.resolve("clusters").resolve("fresh").resolve("api-key"),
                          BOOTSTRAP_KEY);
        // `AETHER_FRESH_API_KEY` is what ClusterBootstrapOrchestrator.deriveApiKeyEnvName derives for "fresh".
        Files.writeString(dir.resolve("clusters.toml"),
                          "[current]\ncontext = \"fresh\"\n\n[clusters.fresh]\nendpoint = \"http://127.0.0.1:" + cluster.getAddress()
                                                                                                                        .getPort()
                         + "\"\napi_key_env = \"AETHER_FRESH_API_KEY\"\n");
    }

    @AfterEach
    void stop() {
        cluster.stop(0);
        if (otherCluster != null) {
            otherCluster.stop(0);
        }
    }

    private record CliRun(int exit, String output) {}

    private CliRun runCli(String... args) throws IOException, InterruptedException {
        return runCliWithContextEnv(null, args);
    }

    /// `contextEnvKey` non-null exports `AETHER_FRESH_API_KEY` into the child (an operator who set it by hand).
    private CliRun runCliWithContextEnv(String contextEnvKey, String... args) throws IOException, InterruptedException {
        return runCliWithInput(new java.io.File("/dev/null"), contextEnvKey, args);
    }

    private CliRun runCliWithInput(java.io.File input, String contextEnvKey, String... args) throws IOException, InterruptedException {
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
        builder.environment().remove("AETHER_FRESH_API_KEY");
        if (contextEnvKey != null) {
            builder.environment().put("AETHER_FRESH_API_KEY", contextEnvKey);
        }

        var process = builder.redirectInput(ProcessBuilder.Redirect.from(input)).start();

        if (!process.waitFor(60, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            fail("CLI did not exit within 60 s; output so far:\n" + Files.readString(output));
        }

        return new CliRun(process.exitValue(), Files.readString(output));
    }

    private Path savedKeyFile() {
        return home.resolve(".aether")
                   .resolve("clusters")
                   .resolve("fresh")
                   .resolve("api-key");
    }

    /// #2745 — the file is what overrides a stale exported key, so a broken one must stop the command.
    private void assertStoppedBeforeAnyRequest(CliRun run) {
        assertThat(requests).as("no request leaves with a key other than the saved one; output:\n%s",
                                run.output())
                  .isEmpty();
        assertThat(run.output()).as("the error names the file and the reason")
                  .contains(savedKeyFile().toString())
                  .contains("is empty")
                  .doesNotContain("stale-exported-key");
        assertThat(run.exit()).as("output:\n%s", run.output()).isNotZero();
    }

    private CliRun runWithEmptyKeyFile(String... args) throws IOException, InterruptedException {
        Files.writeString(savedKeyFile(), "");

        return runCliWithContextEnv("stale-exported-key", args);
    }

    @Test
    void status_emptyKeyFile_stopsBeforeAnyRequest() throws Exception {
        assertStoppedBeforeAnyRequest(runWithEmptyKeyFile("status"));
    }

    @Test
    void clusterStatus_emptyKeyFileOfTheActiveContext_stopsBeforeAnyRequest() throws Exception {
        assertStoppedBeforeAnyRequest(runWithEmptyKeyFile("cluster", "status"));
    }

    @Test
    void clusterStatus_emptyKeyFileOfTheNamedCluster_stopsBeforeAnyRequest() throws Exception {
        assertStoppedBeforeAnyRequest(runWithEmptyKeyFile("cluster", "status", "--cluster", "fresh"));
    }

    @Test
    void clusterDestroy_emptyKeyFile_stopsBeforeAnyRequest() throws Exception {
        assertStoppedBeforeAnyRequest(runWithEmptyKeyFile("cluster",
                                                          "destroy",
                                                          "--cluster",
                                                          "fresh",
                                                          "--yes",
                                                          "--keep-resources"));
    }

    @Test
    void clusterDestroy_emptyKeyFileForceUndrained_stopsBeforeAnyRequest() throws Exception {
        assertStoppedBeforeAnyRequest(runWithEmptyKeyFile("cluster",
                                                          "destroy",
                                                          "--cluster",
                                                          "fresh",
                                                          "--yes",
                                                          "--keep-resources",
                                                          "--force-undrained"));
    }

    /// A key file holding two lines is readable, and the JDK's header check quotes the whole rejected value.
    @Test
    void status_multiLineKeyFile_stopsWithoutPrintingItsContent() throws Exception {
        Files.writeString(savedKeyFile(), "first-secret-2745\nsecond-secret-2745\n");
        var run = runCli("status");

        assertThat(requests).isEmpty();
        assertThat(run.output()).contains(savedKeyFile().toString()).doesNotContain("secret-2745");
    }

    @Test
    void namedClusterStatus_explicitKeyAndEmptyKeyFile_theExplicitKeyTravels() throws Exception {
        runWithEmptyKeyFile("--api-key", "explicit-key", "cluster", "status", "--cluster", "fresh");
        assertThat(requests).as("an explicit --api-key still works beside a broken file").isNotEmpty();
        assertThat(requests.getFirst()).endsWith("key=explicit-key");
    }

    @Test
    void clusterDestroy_explicitKeyAndEmptyKeyFile_theExplicitKeyTravels() throws Exception {
        runWithEmptyKeyFile("--api-key",
                            "explicit-key",
                            "cluster",
                            "destroy",
                            "--cluster",
                            "fresh",
                            "--yes",
                            "--keep-resources");
        assertThat(requests).isNotEmpty();
        assertThat(requests.getFirst()).endsWith("key=explicit-key");
    }

    @Test
    void status_explicitKeyAndEmptyKeyFile_theExplicitKeyTravels() throws Exception {
        runWithEmptyKeyFile("--api-key", "explicit-key", "status");
        assertThat(requests).isNotEmpty();
        assertThat(requests.getFirst()).endsWith("key=explicit-key");
    }

    private CliRun runRepl(String... lines) throws IOException, InterruptedException {
        var input = Files.write(home.resolve("repl.in"), List.of(lines));

        return runCliWithInput(input.toFile(), "stale-exported-key");
    }

    @Test
    void replLineApiKey_emptyKeyFile_travelsForThatLineAndNoOther() throws Exception {
        Files.writeString(savedKeyFile(), "");
        var run = runRepl("--api-key explicit-key cluster status", "cluster status", "exit");

        assertThat(requests).as("only the line that carries a key asks anything; output:\n%s",
                                run.output())
                  .isNotEmpty()
                  .allSatisfy(request -> assertThat(request).endsWith("key=explicit-key"));
        assertThat(run.output()).as("the next line is refused for the file")
                  .contains(savedKeyFile().toString())
                  .contains("is empty");
    }

    @Test
    void replLineApiKey_savedKeyFile_theLineKeyTravels() throws Exception {
        var run = runRepl("--api-key explicit-key cluster status", "exit");

        assertThat(requests).as("output:\n%s",
                                run.output())
                  .isNotEmpty()
                  .allSatisfy(request -> assertThat(request).endsWith("key=explicit-key"));
    }

    @Test
    void replLineApiKey_isNotCarriedToTheNextLine() throws Exception {
        var run = runRepl("--api-key explicit-key status", "status", "cluster status", "exit");

        assertThat(requests).as("output:\n%s",
                                run.output())
                  .filteredOn(request -> request.endsWith("key=explicit-key"))
                  .hasSize(1);
        assertThat(requests).as("output:\n%s", run.output()).first().asString().endsWith("key=explicit-key");
        assertThat(requests).as("output:\n%s",
                                run.output())
                  .hasSizeGreaterThan(1)
                  .filteredOn(request -> !request.endsWith("key=explicit-key"))
                  .allSatisfy(request -> assertThat(request).endsWith("key=" + BOOTSTRAP_KEY));
    }

    /// A second registered cluster, `other`, with its own listener and saved key file: with one cluster nothing can tell
    /// which cluster a request reached.
    private void registerOtherCluster(String savedKey) throws IOException {
        otherCluster = recordingServer(otherRequests);
        var dir = home.resolve(".aether");

        Files.createDirectories(dir.resolve("clusters").resolve("other"));
        Files.writeString(dir.resolve("clusters").resolve("other").resolve("api-key"),
                          savedKey);
        Files.writeString(dir.resolve("clusters.toml"),
                          "\n[clusters.other]\nendpoint = \"http://127.0.0.1:" + otherCluster.getAddress().getPort()
                         + "\"\n",
                          StandardOpenOption.APPEND);
    }

    private static List<String> keysOf(List<String> received) {
        return received.stream()
                       .map(request -> request.substring(request.indexOf("key=") + "key=".length()))
                       .toList();
    }

    private void assertKeysReceived(CliRun run, List<String> byContext, List<String> byOther) {
        assertThat(keysOf(requests)).as("keys the context's cluster received; output:\n%s",
                                        run.output())
                  .containsExactlyElementsOf(byContext);
        assertThat(keysOf(otherRequests)).as("keys the other cluster received; output:\n%s",
                                             run.output())
                  .containsExactlyElementsOf(byOther);
    }

    @Test
    void replLineApiKey_namingAnotherCluster_theNextLineStillAsksTheFirstWithItsKey() throws Exception {
        registerOtherCluster(OTHER_KEY);
        var run = runRepl("cluster status --cluster fresh",
                          "--api-key explicit-key cluster status --cluster other",
                          "cluster status",
                          "exit");

        assertKeysReceived(run, List.of(BOOTSTRAP_KEY, BOOTSTRAP_KEY), List.of(OTHER_KEY));
    }

    @Test
    void replLineApiKey_processKey_neverReachesTheClusterOfAnEarlierOwnKeyLine() throws Exception {
        registerOtherCluster(OTHER_KEY);
        var input = Files.write(home.resolve("repl.in"),
                                List.of("--api-key explicit-key cluster status --cluster other",
                                        "cluster status",
                                        "exit"));
        var run = runCliWithInput(input.toFile(), "stale-exported-key", "--api-key", "process-key");

        assertKeysReceived(run, List.of("process-key"), List.of(OTHER_KEY));
    }

    @Test
    void replLineApiKey_otherClustersKeyFileEmpty_theNextLineStillAsksTheFirstWithItsKey() throws Exception {
        registerOtherCluster("");
        var run = runRepl("--api-key explicit-key cluster status --cluster other", "cluster status", "exit");

        assertKeysReceived(run, List.of(BOOTSTRAP_KEY), List.of("explicit-key"));
    }

    /// #2745 — `--cluster` names the target of its own line only: the next line is back on the session's cluster.
    @Test
    void replLine_namingAnotherCluster_theNextLineIsBackOnTheSessionCluster() throws Exception {
        registerOtherCluster(OTHER_KEY);
        var run = runRepl("cluster status --cluster fresh", "cluster status --cluster other", "cluster status", "exit");

        assertKeysReceived(run, List.of(BOOTSTRAP_KEY, BOOTSTRAP_KEY), List.of(OTHER_KEY));
    }

    /// A second registered cluster with no saved key file and no `api_key_env`.
    private void registerKeylessCluster() throws IOException {
        registerOtherCluster(OTHER_KEY);
        Files.delete(home.resolve(".aether").resolve("clusters").resolve("other").resolve("api-key"));
    }

    /// #2745 — the key an earlier line set up for one cluster never reaches a cluster that has none.
    @Test
    void replLine_keylessClusterAfterAKeyedOne_receivesNoKey() throws Exception {
        registerKeylessCluster();
        var run = runRepl("cluster status --cluster fresh", "cluster status --cluster other", "exit");

        assertKeysReceived(run, List.of(BOOTSTRAP_KEY), List.of("null"));
    }

    @Test
    void clusterFlag_keylessClusterWithAKeyedContext_receivesNoKey() throws Exception {
        registerKeylessCluster();
        var run = runCli("cluster", "status", "--cluster", "other");

        assertKeysReceived(run, List.of(), List.of("null"));
    }

    /// `cluster use` switches the session: the lines after it ask the new context, with that context's key only.
    @Test
    void replLine_clusterUse_theLinesAfterItAskTheNewContextWithItsKey() throws Exception {
        registerOtherCluster(OTHER_KEY);
        var run = runRepl("status", "cluster use other", "cluster status", "status", "exit");

        assertThat(keysOf(requests)).as("keys the first context received; output:\n%s",
                                        run.output())
                  .isNotEmpty()
                  .containsOnly(BOOTSTRAP_KEY);
        assertThat(keysOf(otherRequests)).as("keys the new context received; output:\n%s",
                                             run.output())
                  .hasSizeGreaterThan(1)
                  .containsOnly(OTHER_KEY);
    }

    /// The process-level `--connect` and `--api-key` are the session's: no line moves it off them.
    @Test
    void replLine_clusterUseInASessionPinnedByConnect_theSessionStaysWhereItWasPinned() throws Exception {
        registerOtherCluster(OTHER_KEY);
        var input = Files.write(home.resolve("repl.in"),
                                List.of("cluster status", "cluster use other", "cluster status", "exit"));
        var run = runCliWithInput(input.toFile(),
                                  null,
                                  "--connect",
                                  "127.0.0.1:" + cluster.getAddress().getPort(),
                                  "--api-key",
                                  "process-key");

        assertKeysReceived(run, List.of("process-key", "process-key"), List.of());
    }

    @Test
    void connectElsewhere_emptyKeyFileOfTheContext_isNotReadAndDoesNotFail() throws Exception {
        var run = runWithEmptyKeyFile("--connect",
                                      "127.0.0.1:" + cluster.getAddress().getPort(),
                                      "cluster",
                                      "status");

        assertThat(requests).isNotEmpty();
        assertThat(requests.getFirst()).endsWith("key=null");
        assertThat(run.output()).doesNotContain("API key file");
    }

    @Test
    void status_afterBootstrap_freshShell_dialsTheActiveClusterWithItsSavedKey() throws Exception {
        runCli("status");
        assertThat(requests).as("the active context is dialled").isNotEmpty();
        assertThat(requests.getFirst()).as("the saved key travels, or the operator gets a bare 401 (#2133)")
                  .endsWith("key=" + BOOTSTRAP_KEY);
    }

    @Test
    void clusterTopology_afterBootstrap_freshShell_dialsTheActiveClusterWithItsSavedKey() throws Exception {
        runCli("cluster", "topology");
        assertThat(requests).as("the active context is dialled").isNotEmpty();
        assertThat(requests.getFirst()).as("the saved key travels, or the operator gets a bare 401 (#2133)")
                  .endsWith("key=" + BOOTSTRAP_KEY);
    }

    /// The saved file outranks an exported `api_key_env`: `cluster rotate-key` rewrites the file, so after a
    /// rotation an env var exported earlier holds the revoked key (`ClusterTargetMixin.apiKeyOf`).
    @Test
    void status_savedKeyAndExportedEnvVarDisagree_theSavedKeyTravels() throws Exception {
        runCliWithContextEnv("stale-exported-key", "status");
        assertThat(requests).as("the active context is dialled").isNotEmpty();
        assertThat(requests.getFirst()).endsWith("key=" + BOOTSTRAP_KEY);
    }

    /// Every spelling picocli accepts for the endpoint option; `%s` is the address. `-kc%s` is the clustered form.
    /// `-kc` is not here: `-k` asks for https, which these plaintext servers cannot answer; the TLS test below runs it.
    private static final String CONNECT_SPELLINGS = "-c %s|-c=%s|-c%s|--connect %s|--connect=%s|--endpoint %s|--endpoint=%s";

    /// A listener no context names: what an endpoint typed on the command line points at.
    private String startUnregisteredCluster() throws IOException {
        otherCluster = recordingServer(otherRequests);

        return "127.0.0.1:" + otherCluster.getAddress()
                                          .getPort();
    }

    private static String[] spelled(String spelling, String address, String... command) {
        var args = new ArrayList<>(List.of(spelling.formatted(address).split(" ")));

        args.addAll(List.of(command));

        return args.toArray(String[]::new);
    }

    private void assertOnlyTheNamedAddressWasAsked(CliRun run, String spelling, String key) {
        assertThat(keysOf(requests)).as("keys the context's cluster received for %s; output:\n%s",
                                        spelling,
                                        run.output())
                  .isEmpty();
        assertThat(keysOf(otherRequests)).as("keys the named address received for %s; output:\n%s",
                                             spelling,
                                             run.output())
                  .isNotEmpty()
                  .containsOnly(key);
    }

    private interface SpellingCheck {
        void verify(String spelling) throws Exception;
    }

    /// Every spelling is run, and every one that fails is reported.
    private void everyConnectSpelling(SpellingCheck check) {
        assertAll(Stream.of(CONNECT_SPELLINGS.split("\\|")).map(spelling -> spellingCheck(spelling, check)));
    }

    private Executable spellingCheck(String spelling, SpellingCheck check) {
        return () -> {
            requests.clear();
            otherRequests.clear();
            check.verify(spelling);
        };
    }

    /// #2745 — a named address is explicit however it is spelled: the context's cluster is not asked, and its key stays.
    @Test
    void clusterCommand_anySpellingOfTheEndpoint_asksThatAddressWithNoContextKey() throws Exception {
        var address = startUnregisteredCluster();

        everyConnectSpelling(spelling -> assertOnlyTheNamedAddressWasAsked(runCli(spelled(spelling,
                                                                                          address,
                                                                                          "cluster",
                                                                                          "status")),
                                                                           spelling,
                                                                           "null"));
    }

    @Test
    void topLevelCommand_anySpellingOfTheEndpoint_asksThatAddressWithNoContextKey() throws Exception {
        var address = startUnregisteredCluster();

        everyConnectSpelling(spelling -> assertOnlyTheNamedAddressWasAsked(runCli(spelled(spelling, address, "status")),
                                                                           spelling,
                                                                           "null"));
    }

    @Test
    void replSession_anySpellingOfTheEndpoint_staysOnThatAddressWithNoContextKey() throws Exception {
        var address = startUnregisteredCluster();
        var input = Files.write(home.resolve("repl.in"), List.of("status", "cluster status", "exit"));

        everyConnectSpelling(spelling -> assertOnlyTheNamedAddressWasAsked(runCliWithInput(input.toFile(),
                                                                                           "stale-exported-key",
                                                                                           spelled(spelling, address)),
                                                                           spelling,
                                                                           "null"));
    }

    /// #2745 — the key option in both its spellings, on top-level and `cluster` lines, before and after `cluster use`.
    @Test
    void replSession_processApiKey_travelsOnEveryLineAndFollowsClusterUse() throws Exception {
        registerOtherCluster(OTHER_KEY);
        var input = Files.write(home.resolve("repl.in"),
                                List.of("status",
                                        "cluster status",
                                        "cluster use other",
                                        "status",
                                        "cluster status",
                                        "exit"));
        var run = runCliWithInput(input.toFile(), "stale-exported-key", "--api-key=process-key");

        assertThat(keysOf(requests)).as("keys the first context received; output:\n%s",
                                        run.output())
                  .hasSizeGreaterThan(1)
                  .containsOnly("process-key");
        assertThat(keysOf(otherRequests)).as("keys the new context received; output:\n%s",
                                             run.output())
                  .hasSizeGreaterThan(1)
                  .containsOnly("process-key");
    }

    @Test
    void replTopLevelLine_processApiKeyAndEmptyKeyFile_theProcessKeyTravels() throws Exception {
        Files.writeString(savedKeyFile(), "");
        var input = Files.write(home.resolve("repl.in"), List.of("status", "exit"));
        var run = runCliWithInput(input.toFile(), null, "--api-key", "process-key");

        assertThat(keysOf(requests)).as("output:\n%s", run.output()).isNotEmpty().containsOnly("process-key");
    }

    private static final int TLS_HANDSHAKE_RECORD = 22;

    /// The first byte of each connection tells TLS (a handshake record) from a plaintext request (its verb).
    private static void recordFirstBytes(ServerSocket listener, List<Integer> received) {
        while (!listener.isClosed()) {
            try (var connection = listener.accept()) {
                received.add(connection.getInputStream().read());
            } catch (IOException _) {
            // closing the listener ends the loop
            }
        }
    }

    private static List<Integer> takeAll(List<Integer> received) {
        var taken = List.copyOf(received);

        received.clear();

        return taken;
    }

    /// `-k` asks for TLS without certificate verification. Plain http instead would carry the key in the clear.
    @Test
    void tlsSkipVerify_commandsAndReplLines_openOnlyTlsToTheNamedAddress() throws Exception {
        var received = new CopyOnWriteArrayList<Integer>();
        var input = Files.write(home.resolve("repl.in"), List.of("status", "cluster status", "exit"));

        try (var listener = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            Thread.ofVirtual().start(() -> recordFirstBytes(listener, received));
            var address = "127.0.0.1:" + listener.getLocalPort();

            runCli("-k", "--connect", address, "--api-key", "typed-key", "status");
            var command = takeAll(received);

            runCli("-kc", address, "--api-key", "typed-key", "cluster", "status");
            var clusterCommand = takeAll(received);

            runCliWithInput(input.toFile(), null, "-k", "--connect", address, "--api-key", "typed-key");
            var replLines = takeAll(received);

            assertAll(() -> assertThat(command).as("top-level command")
                                      .containsOnly(TLS_HANDSHAKE_RECORD),
                      () -> assertThat(clusterCommand).as("cluster command")
                                      .containsOnly(TLS_HANDSHAKE_RECORD),
                      () -> assertThat(replLines).as("REPL lines")
                                      .containsOnly(TLS_HANDSHAKE_RECORD));
        }
    }

    @Test
    void replTopLevelLine_processApiKeyWithConnect_theProcessKeyTravels() throws Exception {
        var address = startUnregisteredCluster();
        var input = Files.write(home.resolve("repl.in"), List.of("status", "exit"));
        var run = runCliWithInput(input.toFile(), null, "--connect", address, "--api-key", "process-key");

        assertOnlyTheNamedAddressWasAsked(run, "--connect", "process-key");
    }

    @Test
    void replTopLevelLine_ownApiKey_outranksTheProcessKeyForThatLineOnly() throws Exception {
        var input = Files.write(home.resolve("repl.in"), List.of("--api-key=line-key status", "status", "exit"));
        var run = runCliWithInput(input.toFile(), null, "--api-key", "process-key");

        assertThat(keysOf(requests)).as("output:\n%s", run.output()).containsExactly("line-key", "process-key");
    }
}
