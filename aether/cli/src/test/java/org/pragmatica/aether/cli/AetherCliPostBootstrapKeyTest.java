// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.cli;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.lang.reflect.Field;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;

import org.pragmatica.aether.cli.cluster.ClusterHttpClient;
import org.pragmatica.lang.Option;
import org.pragmatica.portbind.HeldPort;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;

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
///
/// Most runs are in-process ([InProcessCli]). Real processes: `status_emptyKeyFile_stopsBeforeAnyRequest` (error exit
/// code), `status_afterBootstrap_...` (success exit code, `user.home`), `replLineApiKey_isNotCarriedToTheNextLine`
/// (redirected stdin) and `replSession_endOfInput_...` (end of input).
@Isolated("swaps System.in, System.out and System.err")
@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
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

    private static final List<String> CLEARED_VARIABLES = List.of("AETHER_API_KEY",
                                                                  "AETHER_ENDPOINT",
                                                                  "HCLOUD_TOKEN",
                                                                  "AETHER_FRESH_API_KEY");

    private CliRun runCli(String... args) throws IOException, InterruptedException {
        return runCliWithContextEnv(null, args);
    }

    /// `contextEnvKey` non-null exports `AETHER_FRESH_API_KEY` into the child (an operator who set it by hand).
    private CliRun runCliWithContextEnv(String contextEnvKey, String... args) throws IOException, InterruptedException {
        return runCliWithInput(new java.io.File("/dev/null"), contextEnvKey, args);
    }

    private CliRun runCliWithInput(java.io.File input, String contextEnvKey, String... args) throws IOException, InterruptedException {
        var variables = new HashMap<>(System.getenv());

        CLEARED_VARIABLES.forEach(variables::remove);
        if (contextEnvKey != null) {
            variables.put("AETHER_FRESH_API_KEY", contextEnvKey);
        }

        var outcome = InProcessCli.run(home,
                                       variables,
                                       Option.some(input.toPath()),
                                       args);

        return new CliRun(outcome.exit(), outcome.output());
    }

    /// The same run in a child JVM.
    private CliRun startCli(java.io.File input, String contextEnvKey, String... args) throws IOException, InterruptedException {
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

        CLEARED_VARIABLES.forEach(builder.environment()::remove);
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
        Files.writeString(savedKeyFile(), "");
        assertStoppedBeforeAnyRequest(startCli(new java.io.File("/dev/null"), "stale-exported-key", "status"));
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
        return runRepl(List.of(), lines);
    }

    private CliRun runRepl(List<String> processArgs, String... lines) throws IOException, InterruptedException {
        var input = Files.write(home.resolve("repl.in"), List.of(lines));

        return runCliWithInput(input.toFile(), "stale-exported-key", processArgs.toArray(String[]::new));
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
        var input = Files.write(home.resolve("repl.in"),
                                List.of("--api-key explicit-key status", "status", "cluster status", "exit"));
        var run = startCli(input.toFile(), "stale-exported-key");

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
        var run = startCli(new java.io.File("/dev/null"), null, "status");

        assertThat(run.exit()).as("output:\n%s", run.output()).isZero();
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

        try (var listener = HeldPort.tcp(50, InetAddress.getLoopbackAddress())) {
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

    /// An https cluster whose certificate is signed by nobody the JDK trusts and names another host, so both halves of
    /// verification have something to refuse. `keys` holds the `X-API-Key` of every request that got through TLS.
    private record SelfSignedCluster(ServerSocket listener, List<String> connections, List<String> keys) implements AutoCloseable {
        private String address() {
            return "127.0.0.1:" + listener.getLocalPort();
        }

        private String url() {
            return "https://" + address();
        }

        @Override
        public void close() throws IOException {
            listener.close();
        }
    }

    private static SSLContext serverContext;

    /// One key pair for the class: `keytool` is a process of its own.
    @BeforeAll
    static void createServerContext(@TempDir Path keys) throws IOException, InterruptedException, GeneralSecurityException {
        serverContext = selfSignedServerContext(keys);
    }

    private static SSLContext selfSignedServerContext(Path directory) throws IOException, InterruptedException, GeneralSecurityException {
        var store = directory.resolve("server.p12");
        var keytool = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
                                         "-genkeypair",
                                         "-keyalg",
                                         "EC",
                                         "-alias",
                                         "server",
                                         "-dname",
                                         "CN=cluster.invalid",
                                         "-ext",
                                         "SAN=dns:cluster.invalid",
                                         "-storetype",
                                         "PKCS12",
                                         "-keystore",
                                         store.toString(),
                                         "-storepass",
                                         "changeit").inheritIO()
                                                    .start();

        assertThat(keytool.waitFor(60, TimeUnit.SECONDS)).isTrue();
        assertThat(keytool.exitValue()).isZero();
        var keys = KeyStore.getInstance(store.toFile(), "changeit".toCharArray());
        var managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());

        managers.init(keys, "changeit".toCharArray());
        var context = SSLContext.getInstance("TLS");

        context.init(managers.getKeyManagers(), null, null);

        return context;
    }

    private SelfSignedCluster selfSignedCluster() throws Exception {
        var context = serverContext;
        var cluster = new SelfSignedCluster(HeldPort.tcp(50, InetAddress.getLoopbackAddress()),
                                            new CopyOnWriteArrayList<>(),
                                            new CopyOnWriteArrayList<>());

        Thread.ofVirtual().start(() -> serveTls(context, cluster));

        return cluster;
    }

    private static void serveTls(SSLContext context, SelfSignedCluster cluster) {
        while (!cluster.listener().isClosed()) {
            try {
                var connection = cluster.listener().accept();

                cluster.connections().add("opened");
                Thread.ofVirtual().start(() -> answerTls(context, connection, cluster.keys()));
            } catch (IOException _) {
            // closing the listener ends the loop
            }
        }
    }

    private static void answerTls(SSLContext context, Socket connection, List<String> keys) {
        try (var tls = context.getSocketFactory().createSocket(connection, null, true)) {
            var reader = new BufferedReader(new InputStreamReader(tls.getInputStream(), StandardCharsets.US_ASCII));

            for (var line = reader.readLine(); line != null; line = reader.readLine()) {
                if (line.regionMatches(true, 0, "X-API-Key:", 0, 10)) {
                    keys.add(line.substring(10).trim());
                }

                if (line.isEmpty()) {
                    tls.getOutputStream()
                       .write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\n{}".getBytes(StandardCharsets.US_ASCII));
                    break;
                }
            }
        } catch (IOException _) {
        // a client that refuses the certificate ends the handshake here
        }
    }

    @Test
    void tlsSkipVerify_selfSignedCluster_clusterAndTopLevelCommandsAreAnswered() throws Exception {
        try (var secured = selfSignedCluster()) {
            var clusterCommand = runCli("-k",
                                        "--connect",
                                        secured.address(),
                                        "--api-key",
                                        "cluster-key",
                                        "cluster",
                                        "status");
            var command = runCli("-k", "--connect", secured.address(), "--api-key", "status-key", "status");

            assertThat(secured.keys()).as("cluster:\n%s\nstatus:\n%s",
                                          clusterCommand.output(),
                                          command.output())
                      .contains("cluster-key", "status-key");
        }
    }

    @Test
    void noTlsSkipVerify_selfSignedCluster_commandsRefuseIt() throws Exception {
        try (var secured = selfSignedCluster()) {
            var clusterCommand = runCli("--connect", secured.url(), "--api-key", "cluster-key", "cluster", "status");
            var command = runCli("--connect", secured.url(), "--api-key", "status-key", "status");

            assertAll(() -> assertThat(secured.connections()).isNotEmpty(),
                      () -> assertThat(secured.keys()).as("cluster:\n%s\nstatus:\n%s",
                                                          clusterCommand.output(),
                                                          command.output())
                                      .isEmpty());
        }
    }

    @Test
    void replLineTlsSkipVerify_appliesToThatLineAndNoOther() throws Exception {
        try (var secured = selfSignedCluster()) {
            var input = Files.write(home.resolve("repl.in"),
                                    List.of("-k --api-key=first cluster status",
                                            "--api-key=second cluster status",
                                            "-k --api-key=third status",
                                            "--api-key=fourth status",
                                            "exit"));
            var run = runCliWithInput(input.toFile(), null, "--connect", secured.url());

            assertThat(secured.keys()).as("output:\n%s", run.output()).containsOnly("first", "third");
        }
    }

    @Test
    void replLineTlsSkipVerify_bareSessionAddress_theLineAsksOverTls() throws Exception {
        try (var secured = selfSignedCluster()) {
            var input = Files.write(home.resolve("repl.in"), List.of("-k --api-key=line-key cluster status", "exit"));
            var run = runCliWithInput(input.toFile(), null, "--connect", secured.address());

            assertThat(secured.keys()).as("output:\n%s", run.output()).containsOnly("line-key");
        }
    }

    @Test
    void replSessionTlsSkipVerify_holdsForEveryLine() throws Exception {
        try (var secured = selfSignedCluster()) {
            var input = Files.write(home.resolve("repl.in"),
                                    List.of("--api-key=first cluster status",
                                            "-k --api-key=second cluster status",
                                            "--api-key=third status",
                                            "exit"));
            var run = runCliWithInput(input.toFile(), null, "-k", "--connect", secured.address());

            assertThat(secured.keys()).as("output:\n%s", run.output()).containsOnly("first", "second", "third");
        }
    }

    private static final String BLANK_REFUSAL = "a blank value names no cluster";

    private void assertRefusedBeforeAnyRequest(CliRun run, String what) {
        assertThat(requests).as("requests the active cluster received for %s; output:\n%s",
                                what,
                                run.output())
                  .isEmpty();
        assertThat(run.output()).as("the refusal for %s", what).contains(BLANK_REFUSAL);
    }

    private Executable refusedRun(String... args) {
        return () -> {
            requests.clear();
            var run = runCli(args);

            assertRefusedBeforeAnyRequest(run, String.join("|", args));
            assertThat(run.exit()).as("output:\n%s",
                                      run.output())
                      .isNotZero();
        };
    }

    /// #2745 — `-c "$NODE"` with `NODE` empty names no cluster. It must not mean the active one, with its saved key.
    @Test
    void blankEndpoint_anySpelling_isRefusedBeforeAnyRequest() {
        assertAll(refusedRun("-c", "", "status"),
                  refusedRun("-c=", "status"),
                  refusedRun("--connect", "", "status"),
                  refusedRun("--connect=", "status"),
                  refusedRun("--endpoint", "", "status"),
                  refusedRun("--endpoint=", "status"),
                  refusedRun("-c", "  ", "status"),
                  refusedRun("-c", "", "cluster", "status"),
                  refusedRun("--connect=", "cluster", "status"));
    }

    @Test
    void blankClusterName_isRefusedBeforeAnyRequest() {
        assertAll(refusedRun("cluster", "status", "--cluster", ""),
                  refusedRun("cluster", "status", "--cluster="),
                  refusedRun("cluster", "destroy", "--cluster", "", "--yes", "--keep-resources"),
                  refusedRun("cluster", "destroy", "--cluster=", "--yes", "--keep-resources"));
    }

    @Test
    void blankEndpoint_startingASession_opensNoneAndSendsNothing() throws Exception {
        for (var option : List.of("-c=", "--connect=")) {
            requests.clear();
            var run = runRepl(List.of(option), "status", "cluster status", "exit");

            assertRefusedBeforeAnyRequest(run, option);
            assertThat(run.exit()).as("output:\n%s", run.output()).isNotZero();
        }
    }

    @Test
    void blankEndpointOrClusterName_onAReplLine_isRefusedAndSendsNothing() throws Exception {
        for (var line : List.of("-c= status",
                                "--connect= cluster status",
                                "cluster status --cluster=",
                                "cluster destroy --cluster= --yes --keep-resources")) {
            requests.clear();
            assertRefusedBeforeAnyRequest(runRepl(line, "exit"), line);
        }
    }

    @Test
    void replSession_endOfInput_endsTheSessionWithExitZero() throws Exception {
        var input = Files.writeString(home.resolve("repl.in"), "status");
        var run = startCli(input.toFile(), null);

        assertThat(keysOf(requests)).as("output:\n%s", run.output()).containsExactly(BOOTSTRAP_KEY);
        assertThat(run.exit()).as("output:\n%s", run.output()).isZero();
    }

    /// Nothing of one in-process run reaches the next: not its environment, its home directory or its connection.
    @Test
    void twoRunsInOneJvm_theSecondSeesNothingOfTheFirst(@TempDir Path secondHome) throws Exception {
        otherCluster = recordingServer(otherRequests);
        var dir = Files.createDirectories(secondHome.resolve(".aether"));

        Files.writeString(dir.resolve("clusters.toml"),
                          "[current]\ncontext = \"second\"\n\n[clusters.second]\nendpoint = \"http://127.0.0.1:" + otherCluster.getAddress()
                                                                                                                               .getPort()
                         + "\"\n");
        InProcessCli.run(home,
                         Map.of("AETHER_API_KEY", "first-env-key"),
                         Option.none(),
                         "--request-timeout",
                         "7",
                         "status");
        InProcessCli.run(secondHome, Map.of(), Option.none(), "status");
        assertThat(keysOf(requests)).containsExactly("first-env-key");
        assertThat(keysOf(otherRequests)).containsExactly("null");
        requests.clear();
        otherRequests.clear();
        // `cluster` commands keep their target and key in statics of ClusterHttpClient, `status` does not.
        InProcessCli.run(home, Map.of(), Option.none(), "cluster", "status");
        InProcessCli.run(secondHome, Map.of(), Option.none(), "cluster", "status");
        assertThat(keysOf(requests)).isNotEmpty().containsOnly(BOOTSTRAP_KEY);
        assertThat(keysOf(otherRequests)).isNotEmpty().containsOnly("null");
    }

    /// A connection static added beside these is not reset between two runs unless it joins `ConnectionState`.
    @Test
    void connectionStatics_areTheOnesARunResets() {
        assertThat(Arrays.stream(ClusterHttpClient.class.getDeclaredFields())
                         .filter(field -> field.getType() == AtomicReference.class)
                         .map(Field::getName)).containsExactlyInAnyOrder("HTTP_OPS_REF",
                                                                         "TLS_SKIP_VERIFY",
                                                                         "ENDPOINT_OVERRIDE",
                                                                         "ENDPOINT_FROM_CONTEXT",
                                                                         "API_KEY_OVERRIDE",
                                                                         "EXPLICIT_API_KEY",
                                                                         "REQUEST_TIMEOUT");
    }
}
