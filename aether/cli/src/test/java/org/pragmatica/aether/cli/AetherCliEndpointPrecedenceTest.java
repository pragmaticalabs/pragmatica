// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.cli;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import org.pragmatica.lang.Option;
import org.pragmatica.portbind.HeldPort;
import org.pragmatica.testlogging.SourceWalk;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;


/// #584 (2), the half a registry-level test could not see: `AetherCli.main` installed `localhost:8080`
/// as the endpoint override UNCONDITIONALLY when no `--connect`/`--config` was given, so
/// `ClusterHttpClient.resolveEndpoint` never fell through to `registry.current()` and the active
/// context steered nothing but `destroy`/`rotate-key` (which install their own override). A fresh
/// bootstrap could activate its context all it liked — `aether cluster scale` still dialled
/// `127.0.0.1:8080`, which with nothing listening is exactly the ticket's bare `ConnectException`.
///
/// Precedence pinned here, through the CLI's entry ([AetherCli#run], see [InProcessCli]) under a scratch home:
/// explicit `--connect`/`--endpoint` (and `--config`) > `AETHER_ENDPOINT` (#3936) > active cluster
/// context > built-in localhost default. What is asserted is which listener received the request — the dialled host, not a log line.
///
/// Real processes: `rotateKey_connectOption_isRefusedBeforeAnythingIsSent` (error exit code),
/// `environmentEndpoint_winsOverTheActiveContext` (success exit code, a real environment variable and `user.home`),
/// `repl_clusterFlag_reachesTheNamedCluster` (redirected stdin) and `repl_endOfInput_...` (end of input).
@Isolated("swaps System.in, System.out and System.err")
@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class AetherCliEndpointPrecedenceTest {
    private static final String ONE_ACTIVE_KEY = "[{\"keyId\":\"ak_old\",\"status\":\"ACTIVE\",\"source\":\"cluster\"}]";
    private static final String COORDINATES = "org.example:app:1.0.0";
    private static final String CONTEXT_KEY = "fresh-secret-123";
    private static final String SAVED_FRESH_KEY = "saved-fresh-key-456";
    private static final String SAVED_OTHER_KEY = "saved-other-key-789";
    private static final String GIVEN_KEY = "given-key-321";
    private static final String SLOW_ANSWER = "answered-after-the-limit";

    @TempDir
    Path home;

    private HttpServer context;
    private HttpServer explicit;
    private HttpServer variable;
    private final List<String> contextRequests = new CopyOnWriteArrayList<>();
    private final List<String> explicitRequests = new CopyOnWriteArrayList<>();
    private final List<String> variableRequests = new CopyOnWriteArrayList<>();

    @BeforeEach
    void listeners() throws IOException {
        context = listener(contextRequests, "fresh");
        explicit = listener(explicitRequests, "other");
        variable = listener(variableRequests, "fresh");
    }

    @AfterEach
    void stopListeners() {
        context.stop(0);
        explicit.stop(0);
        variable.stop(0);
    }

    private static HttpServer listener(List<String> requests, String clusterName) throws IOException {
        var server = HeldPort.httpServer();

        server.createContext("/",
                             exchange -> {
                                 requests.add(exchange.getRequestMethod()
                                             + " " + exchange.getRequestURI()
                                                             .getPath()
                                             + " key=" + exchange.getRequestHeaders()
                                                                 .getFirst("X-API-Key"));
                                 var body = responseFor(exchange.getRequestMethod(),
                                                        exchange.getRequestURI().getPath(),
                                                        clusterName).getBytes(StandardCharsets.UTF_8);

                                 exchange.sendResponseHeaders(200, body.length);
                                 exchange.getResponseBody()
                                         .write(body);
                                 exchange.close();
                             });
        server.start();

        return server;
    }

    /// `cluster destroy` acts only on a node whose status names the cluster it was asked to destroy (#1032).
    private static String responseFor(String method, String path, String clusterName) {
        if (method.equals("GET") && path.endsWith("/cluster/status")) {
            return "{\"clusterName\":\"" + clusterName + "\"}";
        }

        return method.equals("GET") && path.endsWith("/cluster/keys")
               ? ONE_ACTIVE_KEY
               : "{}";
    }

    private String endpointOf(HttpServer server) {
        return "http://127.0.0.1:" + portOf(server);
    }

    /// The post-bootstrap registry exactly as `BootstrapPhasePost.registerAndActivate` writes it: the
    /// bootstrapped cluster is the current context; a stale entry sits beside it.
    private void writeRegistry(String current) throws IOException {
        var dir = home.resolve(".aether");

        Files.createDirectories(dir);
        Files.writeString(dir.resolve("clusters.toml"),
                          "[current]\ncontext = \"" + current
                         + "\"\n\n"
                         + "[clusters.old-dead]\nendpoint = \"http://127.0.0.1:1\"\n\n"
                         + "[clusters.fresh]\nendpoint = \"" + endpointOf(context)
                         + "\"\napi_key_env = \"PROBE_FRESH_KEY\"\n");
    }

    private String runCli(String... args) throws IOException, InterruptedException {
        return runCliWithVariable(Option.empty(), args);
    }

    private String runCliWithVariable(String endpointVariable, String... args) throws IOException, InterruptedException {
        return runCliWithVariable(Option.some(endpointVariable), args);
    }

    private String runCliWithVariable(Option<String> endpointVariable, String... args) throws IOException, InterruptedException {
        return runCliReading(Path.of("/dev/null"), endpointVariable, args);
    }

    /// A REPL session: started without a subcommand, reading `lines` from stdin.
    private String runRepl(String lines, String... args) throws IOException, InterruptedException {
        return runCliReading(Files.writeString(home.resolve("repl-input"), lines),
                             Option.empty(),
                             args);
    }

    private String runCliReading(Path input, Option<String> endpointVariable, String... args) throws IOException, InterruptedException {
        var variables = new HashMap<>(System.getenv());

        variables.put("PROBE_FRESH_KEY", CONTEXT_KEY);
        variables.remove("AETHER_API_KEY");
        variables.remove("AETHER_ENDPOINT");
        endpointVariable.onPresent(value -> variables.put("AETHER_ENDPOINT", value));

        return InProcessCli.run(home,
                                variables,
                                Option.some(input),
                                args)
                           .output();
    }

    private record ProcessRun(int exit, String output) {}

    /// The same run in a child JVM.
    private ProcessRun startCli(Path input, Option<String> endpointVariable, String... args) throws IOException, InterruptedException {
        var command = new ArrayList<String>();

        command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        command.add("-XX:+UseCompactObjectHeaders");
        command.add("-Duser.home=" + home);
        command.add("-cp");
        command.add(System.getProperty("java.class.path"));
        command.add(AetherCli.class.getName());
        command.addAll(List.of(args));
        // Output goes to a file and stdin comes from a file so `waitFor` is the FIRST blocking call:
        // reading the pipe before waiting made the 60 s guard unreachable (a child hung on the network
        // or on stdin hung the whole surefire fork — review of #1079, SF-4).
        var output = Files.createTempFile(home, "cli-", ".out");
        var builder = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(output.toFile());

        builder.environment().put("PROBE_FRESH_KEY", CONTEXT_KEY);
        builder.environment().remove("AETHER_API_KEY");
        builder.environment().remove("AETHER_ENDPOINT");
        endpointVariable.onPresent(value -> builder.environment()
                                                   .put("AETHER_ENDPOINT", value));
        var process = builder.redirectInput(input.toFile()).start();

        if (!process.waitFor(60, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            fail("CLI did not exit within 60 s; output so far:\n" + Files.readString(output));
        }

        return new ProcessRun(process.exitValue(), Files.readString(output));
    }

    @Test
    void clusterScale_noFlags_dialsTheActiveContext_notLocalhost() throws Exception {
        writeRegistry("fresh");
        runCli("cluster", "scale", "--count", "3", "--yes");
        assertThat(contextRequests).as("the active context is what routes a context-routed command — the "
                                      + "ticket's `cluster scale` after bootstrap")
                  .isNotEmpty();
        assertThat(contextRequests.getFirst()).startsWith("GET /api/v1/cluster/config");
        assertThat(contextRequests.getFirst()).as("the context supplied the endpoint, so the context's credential travels with it")
                  .endsWith("key=fresh-secret-123");
        assertThat(explicitRequests).isEmpty();
    }

    @Test
    void topLevelCommand_noFlags_dialsTheActiveContext_too() throws Exception {
        writeRegistry("fresh");
        runCli("status");
        assertThat(contextRequests).as("the legacy top-level commands resolve through the same precedence, "
                                      + "not a private localhost default")
                  .isNotEmpty();
        assertThat(contextRequests.getFirst()).endsWith("key=fresh-secret-123");
    }

    @Test
    void explicitConnect_winsOverTheActiveContext() throws Exception {
        writeRegistry("fresh");
        runCli("--connect", endpointOf(explicit), "cluster", "scale", "--count", "3", "--yes");
        assertThat(explicitRequests).isNotEmpty();
        assertThat(explicitRequests.getFirst()).as("an explicit endpoint gets NO credential from the context — a typo'd "
                                                  + "or hostile --connect must not receive the active cluster's key")
                  .endsWith("key=null");
        assertThat(contextRequests).as("an explicit endpoint is the operator's word; the context must not be consulted")
                  .isEmpty();
    }

    @Test
    void explicitConnect_withExplicitKey_sendsThatKey() throws Exception {
        writeRegistry("fresh");
        runCli("--connect", endpointOf(explicit), "--api-key", "explicit-key", "status");
        assertThat(explicitRequests.getFirst()).endsWith("key=explicit-key");
    }

    @Test
    void topLevelCommand_explicitConnect_sendsNoContextKey() throws Exception {
        writeRegistry("fresh");
        runCli("--connect", endpointOf(explicit), "status");
        assertThat(explicitRequests).isNotEmpty();
        assertThat(explicitRequests.getFirst()).as("the top-level family follows the same rule as the cluster family")
                  .endsWith("key=null");
    }

    /// SF-3: a `--config` path that does not exist used to fall through to the context, so an operator
    /// who mistyped a LOCAL config file ran the command against the cloud. It now warns and takes the
    /// config-failure path (the localhost default), never the context.
    @Test
    void missingConfigPath_warnsAndNeverRoutesToTheContext() throws Exception {
        writeRegistry("fresh");
        var output = runCli("--config",
                            home.resolve("does-not-exist.toml").toString(),
                            "status");

        assertThat(contextRequests).as("a mistyped local config must not become a cloud request").isEmpty();
        assertThat(output).contains("does-not-exist.toml");
    }

    @Test
    void clusterFlag_winsOverTheActiveContext() throws Exception {
        writeRegistry("fresh");
        Files.writeString(home.resolve(".aether").resolve("clusters.toml"),
                          Files.readString(home.resolve(".aether").resolve("clusters.toml"))
                         + "\n[clusters.other]\nendpoint = \"" + endpointOf(explicit)
                         + "\"\n");
        runCli("cluster", "scale", "--cluster", "other", "--count", "3", "--yes");
        assertThat(explicitRequests).isNotEmpty();
        assertThat(explicitRequests.getFirst()).as("--cluster X carries X's key or nothing — never the context's")
                  .endsWith("key=null");
        assertThat(contextRequests).isEmpty();
    }

    @Test
    void environmentEndpoint_winsOverTheActiveContext() throws Exception {
        writeRegistry("fresh");
        var run = startCli(Path.of("/dev/null"),
                           Option.some(endpointOf(variable)),
                           "cluster",
                           "scale",
                           "--count",
                           "3",
                           "--yes");

        assertThat(run.exit()).as("output:\n%s", run.output()).isZero();
        assertThat(variableRequests).isNotEmpty();
        assertThat(variableRequests.getFirst()).as("the variable is not the context's endpoint, so no context credential")
                  .endsWith("key=null");
        assertThat(contextRequests).isEmpty();
    }

    @Test
    void explicitConnect_winsOverTheEnvironmentEndpoint() throws Exception {
        writeRegistry("fresh");
        runCliWithVariable(endpointOf(variable), "--connect", endpointOf(explicit), "status");
        assertThat(explicitRequests).isNotEmpty();
        assertThat(variableRequests).isEmpty();
        assertThat(contextRequests).isEmpty();
    }

    @Test
    void missingConfigPath_neverRoutesToTheEnvironmentEndpoint() throws Exception {
        writeRegistry("fresh");
        runCliWithVariable(endpointOf(variable),
                           "--config",
                           home.resolve("does-not-exist.toml").toString(),
                           "status");
        assertThat(variableRequests).as("--config is above the variable, also when its file is missing").isEmpty();
        assertThat(contextRequests).isEmpty();
    }

    @Test
    void blankEnvironmentEndpoint_countsAsUnset() throws Exception {
        writeRegistry("fresh");
        runCliWithVariable("   ", "status");
        assertThat(contextRequests).isNotEmpty();
        assertThat(contextRequests.getFirst()).endsWith("key=fresh-secret-123");
    }

    @Test
    void clusterFlag_winsOverTheEnvironmentEndpoint() throws Exception {
        writeRegistry("fresh");
        addCluster("other", explicit);
        runCliWithVariable(endpointOf(variable), "cluster", "scale", "--cluster", "other", "--count", "3", "--yes");
        assertThat(explicitRequests).isNotEmpty();
        assertThat(variableRequests).isEmpty();
    }

    @Test
    void deploy_environmentEndpoint_printsEndpointAndSource() throws Exception {
        writeRegistry("fresh");
        var output = runCliWithVariable(endpointOf(variable), "deploy", COORDINATES);

        assertThat(output).contains("Endpoint: " + endpointOf(variable) + " (from AETHER_ENDPOINT)");
        assertThat(variableRequests).isNotEmpty();
    }

    @Test
    void blueprintsDeploy_noFlags_printsEndpointAndContextSource() throws Exception {
        writeRegistry("fresh");
        var output = runCli("blueprints", "deploy", COORDINATES);

        assertThat(output).contains("Endpoint: " + endpointOf(context) + " (from active cluster context)");
    }

    @Test
    void artifactsDeploy_explicitConnect_printsEndpointAndFlagSource() throws Exception {
        writeRegistry("fresh");
        var jar = Files.writeString(home.resolve("app.jar"), "not really a jar");
        var output = runCli("--connect",
                            endpointOf(explicit),
                            "artifacts",
                            "deploy",
                            jar.toString(),
                            "-g",
                            "org.example",
                            "-a",
                            "app",
                            "-v",
                            "1.0.0");

        assertThat(output).contains("Endpoint: " + endpointOf(explicit) + " (from -c/--connect)");
    }

    @Test
    void rotateKey_endpointFromTheVariable_isRefusedBeforeAnythingIsSent() throws Exception {
        writeRegistry("fresh");
        addCluster("other", explicit);
        var state = stateWithSavedKeys();
        var output = runCliWithVariable(endpointOf(variable), "cluster", "rotate-key");

        assertRefused(output, state, "AETHER_ENDPOINT", "active context 'fresh'", "--cluster <name>");
    }

    @Test
    void rotateKey_connectOption_isRefusedBeforeAnythingIsSent() throws Exception {
        writeRegistry("fresh");
        addCluster("other", explicit);
        var state = stateWithSavedKeys();
        var run = startCli(Path.of("/dev/null"),
                           Option.empty(),
                           "--connect",
                           endpointOf(explicit),
                           "cluster",
                           "rotate-key");
        var output = run.output();

        assertThat(run.exit()).as("output:\n%s", output).isNotZero();
        assertRefused(output, state, "--connect", "active context 'fresh'", "--cluster <name>");
    }

    @Test
    void rotateKey_clusterFlagWithConnect_isRefusedAsTwoTargets() throws Exception {
        writeRegistry("fresh");
        addCluster("other", explicit);
        var state = stateWithSavedKeys();
        var output = runCli("--connect", endpointOf(variable), "cluster", "rotate-key", "--cluster", "other");

        assertRefused(output, state, "--connect", "--cluster other", "two targets");
    }

    @Test
    void destroy_endpointFromTheVariable_isRefusedBeforeAnythingIsSent() throws Exception {
        writeRegistry("fresh");
        addCluster("other", explicit);
        var state = stateWithSavedKeys();
        var output = runCliWithVariable(endpointOf(variable), "cluster", "destroy", "--yes", "--keep-resources");

        assertRefused(output, state, "AETHER_ENDPOINT", "active context 'fresh'", "--cluster <name>");
    }

    @Test
    void destroy_connectOption_isRefusedBeforeAnythingIsSent() throws Exception {
        writeRegistry("fresh");
        addCluster("other", explicit);
        var state = stateWithSavedKeys();
        var output = runCli("--connect", endpointOf(explicit), "cluster", "destroy", "--yes", "--keep-resources");

        assertRefused(output, state, "--connect", "active context 'fresh'", "--cluster <name>");
    }

    @Test
    void destroy_clusterFlagWithConnect_isRefusedAsTwoTargets() throws Exception {
        writeRegistry("fresh");
        addCluster("other", explicit);
        var state = stateWithSavedKeys();
        var output = runCli("--connect",
                            endpointOf(variable),
                            "cluster",
                            "destroy",
                            "--yes",
                            "--keep-resources",
                            "--cluster",
                            "other");

        assertRefused(output, state, "--connect", "--cluster other", "two targets");
    }

    @Test
    void destroy_configFileBesideTheVariable_isStillRefused() throws Exception {
        writeRegistry("fresh");
        addCluster("other", explicit);
        var state = stateWithSavedKeys();
        var output = runCliWithVariable(endpointOf(variable),
                                        "--config",
                                        home.resolve("absent.toml").toString(),
                                        "cluster",
                                        "destroy",
                                        "--yes",
                                        "--keep-resources");

        assertRefused(output, state, "AETHER_ENDPOINT", "active context 'fresh'", "--cluster <name>");
    }

    @Test
    void rotateKey_clusterFlagWithTheVariable_rotatesTheNamedCluster() throws Exception {
        writeRegistry("fresh");
        addCluster("other", explicit);
        runCliWithVariable(endpointOf(variable), "cluster", "rotate-key", "--cluster", "other");
        assertThat(explicitRequests).isNotEmpty();
        assertThat(variableRequests).isEmpty();
        assertThat(contextRequests).isEmpty();
        assertThat(keyFile("other")).exists();
    }

    @Test
    void destroy_clusterFlagWithTheVariable_destroysTheNamedCluster() throws Exception {
        writeRegistry("fresh");
        addCluster("other", explicit);
        runCliWithVariable(endpointOf(variable), "cluster", "destroy", "--yes", "--keep-resources", "--cluster", "other");
        assertThat(explicitRequests).isNotEmpty();
        assertThat(variableRequests).isEmpty();
        assertThat(contextRequests).isEmpty();
    }

    @Test
    void rotateKey_blankEnvironmentVariable_rotatesTheActiveContext() throws Exception {
        writeRegistry("fresh");
        runCliWithVariable("", "cluster", "rotate-key");
        assertThat(contextRequests).isNotEmpty();
        assertThat(keyFile("fresh")).exists();
    }

    @Test
    void destroy_blankEnvironmentVariable_destroysTheActiveContext() throws Exception {
        writeRegistry("fresh");
        runCliWithVariable("", "cluster", "destroy", "--yes", "--keep-resources");
        assertThat(contextRequests).isNotEmpty();
    }

    @Test
    void rotateKey_configFile_isRefusedBeforeAnythingIsSent() throws Exception {
        writeRegistry("fresh");
        addCluster("other", explicit);
        var config = writeConfig(explicit);
        var state = stateWithSavedKeys();
        var output = runCli("--config", config.toString(), "cluster", "rotate-key");

        assertRefused(output,
                      state,
                      "--config (localhost:" + portOf(explicit) + ")",
                      "active context 'fresh'",
                      "--cluster <name>");
    }

    @Test
    void rotateKey_clusterFlagWithAConfigForAnotherCluster_isRefusedAsTwoTargets() throws Exception {
        writeRegistry("fresh");
        addCluster("other", explicit);
        var config = writeConfig(variable);
        var state = stateWithSavedKeys();
        var output = runCli("--config", config.toString(), "cluster", "rotate-key", "--cluster", "other");

        assertRefused(output, state, "--config localhost:" + portOf(variable), "--cluster other", "two targets");
    }

    @Test
    void rotateKey_clusterFlagWithAConfigForTheSameCluster_rotatesIt() throws Exception {
        writeRegistry("fresh");
        addCluster("other", explicit);
        var output = runCli("--config", writeConfig(explicit).toString(), "cluster", "rotate-key", "--cluster", "other");

        assertThat(output).doesNotContain("two targets", "Failed to load");
        assertThat(explicitRequests).isNotEmpty();
        assertThat(contextRequests).isEmpty();
        assertThat(keyFile("other")).exists();
    }

    @Test
    void destroy_configFile_isRefusedBeforeAnythingIsSent() throws Exception {
        writeRegistry("fresh");
        addCluster("other", explicit);
        var config = writeConfig(explicit);
        var state = stateWithSavedKeys();
        var output = runCli("--config", config.toString(), "cluster", "destroy", "--yes", "--keep-resources");

        assertRefused(output,
                      state,
                      "--config (localhost:" + portOf(explicit) + ")",
                      "active context 'fresh'",
                      "--cluster <name>");
    }

    @Test
    void destroy_clusterFlagWithAConfigForAnotherCluster_isRefusedAsTwoTargets() throws Exception {
        writeRegistry("fresh");
        addCluster("other", explicit);
        var config = writeConfig(variable);
        var state = stateWithSavedKeys();
        var output = runCli("--config",
                            config.toString(),
                            "cluster",
                            "destroy",
                            "--yes",
                            "--keep-resources",
                            "--cluster",
                            "other");

        assertRefused(output, state, "--config localhost:" + portOf(variable), "--cluster other", "two targets");
    }

    /// Destroy makes up an entry for a name the registry does not hold, so no later step would report it.
    @Test
    void destroy_clusterFlagWithAConfigForAnUnregisteredName_isRefusedAsTwoTargets() throws Exception {
        writeRegistry("fresh");
        var config = writeConfig(explicit);
        var state = stateWithSavedKeys();
        var output = runCli("--config",
                            config.toString(),
                            "cluster",
                            "destroy",
                            "--yes",
                            "--keep-resources",
                            "--cluster",
                            "ghost");

        assertRefused(output, state, "--config localhost:" + portOf(explicit), "--cluster ghost", "two targets");
    }

    @Test
    void destroy_clusterFlagWithAConfigForTheSameCluster_destroysIt() throws Exception {
        writeRegistry("fresh");
        addCluster("other", explicit);
        var output = runCli("--config",
                            writeConfig(explicit).toString(),
                            "cluster",
                            "destroy",
                            "--yes",
                            "--keep-resources",
                            "--cluster",
                            "other");

        assertThat(output).doesNotContain("two targets", "Failed to load");
        assertThat(explicitRequests).isNotEmpty();
        assertThat(contextRequests).isEmpty();
        assertThat(aetherState().get("clusters.toml")).doesNotContain("[clusters.other]");
    }

    @Test
    void scale_clusterFlagWithConnect_isRefusedAsTwoTargets() throws Exception {
        writeRegistry("fresh");
        addCluster("other", explicit);
        var state = stateWithSavedKeys();
        var output = runCli("--connect",
                            endpointOf(variable),
                            "--api-key",
                            GIVEN_KEY,
                            "cluster",
                            "scale",
                            "--cluster",
                            "other",
                            "--count",
                            "3",
                            "--yes");

        assertRefused(output, state, "--connect", "--cluster other", "two targets");
        assertThat(output).doesNotContain(GIVEN_KEY);
    }

    /// The REPL puts its own `--connect` in front of every line; that one is not a target the operator gave.
    @Test
    void repl_endOfInput_endsTheSessionWithExitZero() throws Exception {
        writeRegistry("fresh");
        var run = startCli(Files.writeString(home.resolve("repl-input"), "status"),
                           Option.empty());

        assertThat(contextRequests).as("output:\n%s", run.output()).isNotEmpty();
        assertThat(run.exit()).as("output:\n%s", run.output()).isZero();
    }

    @Test
    void repl_clusterFlag_reachesTheNamedCluster() throws Exception {
        writeRegistry("fresh");
        addCluster("other", explicit);
        var input = Files.writeString(home.resolve("repl-input"),
                                      "cluster scale --cluster other --count 3 --yes\ncluster rotate-key --cluster other\nexit\n");
        var output = startCli(input, Option.empty()).output();

        assertThat(output).doesNotContain("two targets");
        assertThat(explicitRequests).anyMatch(request -> request.startsWith("GET /api/v1/cluster/config"))
                  .anyMatch(request -> request.contains("/cluster/keys"))
                  .allMatch(request -> request.endsWith("key=null"));
        assertThat(contextRequests).isEmpty();
        assertThat(keyFile("other")).exists();
    }

    /// As outside a session: a line that names a cluster carries that cluster's key or nothing (#4734).
    @Test
    void repl_clusterFlag_doesNotCarryTheContextKey() throws Exception {
        writeRegistry("fresh");
        saveKey("fresh", "fresh-key");
        addCluster("other", explicit);

        runRepl("cluster list-keys --cluster other\nexit\n");

        assertThat(explicitRequests).isNotEmpty()
                  .allMatch(request -> request.endsWith("key=null"));
        assertThat(contextRequests).isEmpty();
    }

    @Test
    void repl_sessionStartedWithConnect_refusesAClusterFlagLine() throws Exception {
        writeRegistry("fresh");
        addCluster("other", explicit);
        var state = stateWithSavedKeys();
        var output = runRepl("cluster scale --cluster other --count 3 --yes\nexit\n", "--connect", endpointOf(variable));

        assertRefused(output, state, "--connect", "--cluster other", "two targets");
    }

    /// `--config` is read when a session is started and never again: a line that carries one would act on the session's
    /// cluster with the file ignored.
    @Test
    void repl_destroyLineWithConfig_isRefusedBeforeAnythingIsSent() throws Exception {
        assertLineConfigRefused("--config %s cluster destroy --yes --keep-resources");
    }

    @Test
    void repl_rotateKeyLineWithConfig_isRefusedBeforeAnythingIsSent() throws Exception {
        assertLineConfigRefused("--config %s cluster rotate-key");
    }

    /// No command reads a line's `--config`, the read-only ones included, in either spelling.
    @Test
    void repl_readLineWithConfig_isRefusedBeforeAnythingIsSent() throws Exception {
        assertLineConfigRefused("--config=%s status");
    }

    @Test
    void repl_sessionStartedWithConfig_refusesALineConfigToo() throws Exception {
        writeRegistry("fresh");
        addCluster("other", explicit);
        var lineConfig = Files.move(writeConfig(variable), home.resolve("line.toml"));
        var sessionConfig = writeConfig(explicit);
        var state = stateWithSavedKeys();
        var output = runRepl("--config " + lineConfig
                            + " cluster destroy --yes --keep-resources --cluster other\nexit\n",
                             "--config",
                             sessionConfig.toString());

        assertRefused(output, state, "--config " + lineConfig, "Nothing was changed and nothing was sent");
    }

    /// The positive control of the refusals above: the same lines without `--config` reach their commands.
    @Test
    void repl_linesWithoutConfig_reachTheCommand() throws Exception {
        writeRegistry("fresh");
        var output = runRepl("cluster rotate-key\ncluster destroy --yes --keep-resources\nexit\n");

        assertThat(output).doesNotContain("--config");
        assertThat(contextRequests).anyMatch(request -> request.contains("/cluster/keys"));
        assertThat(keyFile("fresh")).exists();
        assertThat(aetherState().get("clusters.toml")).doesNotContain("[clusters.fresh]");
    }

    /// #4404 — a blank `--config`, typically an empty shell variable, is not "no option given": read as one it dialled
    /// the built-in default and sent the given key there.
    @Test
    void blankConfigPath_isRefusedByName_beforeAnythingIsSent() throws Exception {
        writeRegistry("fresh");
        var output = runCli("--config", "", "--api-key", GIVEN_KEY, "status");

        assertThat(output).contains("'--config'", "a blank value").doesNotContain("localhost:8080", GIVEN_KEY);
        assertThat(contextRequests).isEmpty();
    }

    /// #4404 — a session is started with `--request-timeout` too, and every line typed in it runs under that limit.
    @Test
    void repl_sessionRequestTimeout_staysInForceForTheLines() throws Exception {
        var requests = new CopyOnWriteArrayList<String>();
        var clientGaveUp = new CountDownLatch(1);
        var slow = slowListener(requests, clientGaveUp);

        try {
            var limited = runRepl("status --format json\nexit\n",
                                  "--connect",
                                  endpointOf(slow),
                                  "--request-timeout",
                                  "1");

            assertThat(limited).contains("aether>").doesNotContain(SLOW_ANSWER);
            assertThat(requests).isNotEmpty();
            // From here the listener answers at once: the control that its answer does reach the output.
            clientGaveUp.countDown();
            var patient = runRepl("status --format json\nexit\n",
                                  "--connect",
                                  endpointOf(slow),
                                  "--request-timeout",
                                  "30");

            assertThat(patient).contains(SLOW_ANSWER);
        } finally {
            clientGaveUp.countDown();
            slow.stop(0);
        }
    }

    /// #4404 — a line's own `--request-timeout` beats the session's, for the commands of both request paths, and the
    /// next line is back under the session's.
    @Test
    void repl_lineRequestTimeout_beatsTheSessions_forThatLineOnly() throws Exception {
        for (var command : List.of("status", "cluster status")) {
            var longer = sessionThenPlainLine(command, "1", "30");

            assertThat(longer[1]).as("%s: the line's longer limit", command).contains(SLOW_ANSWER);
            assertThat(longer[2]).as("%s: the next line, back under 1 s", command).doesNotContain(SLOW_ANSWER);
            var shorter = sessionThenPlainLine(command, "30", "1");

            assertThat(shorter[1]).as("%s: the line's shorter limit", command).doesNotContain(SLOW_ANSWER);
            assertThat(shorter[2]).as("%s: the next line, back under 30 s", command).contains(SLOW_ANSWER);
        }
    }

    /// The output of a session limited to `sessionSeconds` against a node that answers after three, split at each
    /// prompt: a line that names `lineSeconds`, then the same line without it.
    private String[] sessionThenPlainLine(String command, String sessionSeconds, String lineSeconds) throws Exception {
        var server = delayedListener();

        try {
            var line = command + " --format json\n";
            var output = runRepl("--request-timeout " + lineSeconds + " " + line + line + "exit\n",
                                 "--connect",
                                 endpointOf(server),
                                 "--request-timeout",
                                 sessionSeconds);
            var segments = output.split("aether> ", -1);

            assertThat(segments).as(output).hasSize(4);

            return segments;
        } finally {
            server.stop(0);
        }
    }

    private static HttpServer delayedListener() throws IOException {
        var server = HeldPort.httpServer();

        server.setExecutor(Executors.newCachedThreadPool());
        server.createContext("/",
                             exchange -> {
                                 holdUntil(new CountDownLatch(1), 3);
                                 var body = ("{\"clusterName\":\"" + SLOW_ANSWER + "\"}").getBytes(StandardCharsets.UTF_8);

                                 exchange.sendResponseHeaders(200, body.length);
                                 exchange.getResponseBody()
                                         .write(body);
                                 exchange.close();
                             });
        server.start();

        return server;
    }

    /// A node that holds its answer until `released`, or for ten seconds if the client is still waiting by then.
    private static HttpServer slowListener(List<String> requests, CountDownLatch released) throws IOException {
        var server = HeldPort.httpServer();

        server.createContext("/",
                             exchange -> {
                                 requests.add(exchange.getRequestURI().getPath());
                                 holdUntil(released, 10);
                                 var body = ("{\"clusterName\":\"" + SLOW_ANSWER + "\"}").getBytes(StandardCharsets.UTF_8);

                                 exchange.sendResponseHeaders(200, body.length);
                                 exchange.getResponseBody()
                                         .write(body);
                                 exchange.close();
                             });
        server.start();

        return server;
    }

    private static void holdUntil(CountDownLatch released, int seconds) {
        try {
            released.await(seconds, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void assertLineConfigRefused(String line) throws Exception {
        writeRegistry("fresh");
        var config = writeConfig(explicit);
        var state = stateWithSavedKeys();
        var output = runRepl(line.formatted(config) + "\nexit\n");

        assertRefused(output, state, "--config " + config, "Nothing was changed and nothing was sent");
    }

    /// Refused means refused: no listener heard anything, the registry and the saved keys are as they were and no key
    /// was printed.
    private void assertRefused(String output, Map<String, String> state, String... named) throws IOException {
        assertThat(output).contains(named).doesNotContain(CONTEXT_KEY, SAVED_FRESH_KEY, SAVED_OTHER_KEY);
        assertThat(contextRequests).isEmpty();
        assertThat(explicitRequests).isEmpty();
        assertThat(variableRequests).isEmpty();
        assertThat(aetherState()).isEqualTo(state);
    }

    private Map<String, String> stateWithSavedKeys() throws IOException {
        saveKey("fresh", SAVED_FRESH_KEY);
        saveKey("other", SAVED_OTHER_KEY);

        return aetherState();
    }

    private void saveKey(String cluster, String key) throws IOException {
        Files.createDirectories(keyFile(cluster).getParent());
        Files.writeString(keyFile(cluster), key);
    }

    /// Every file the CLI keeps: the registry and the saved keys.
    private Map<String, String> aetherState() throws IOException {
        var root = home.resolve(".aether");
        var state = new TreeMap<String, String>();

        for (var path : SourceWalk.files(root)) {
            state.put(root.relativize(path).toString(),
                      Files.readString(path));
        }

        return state;
    }

    /// A node configuration as `--config` reads it: the CLI takes `localhost:<management port>` from it.
    private Path writeConfig(HttpServer server) throws IOException {
        return Files.writeString(home.resolve("local.toml"),
                                 "[cluster]\nenvironment = \"local\"\n\n[cluster.ports]\nmanagement = " + portOf(server)
                                + "\n");
    }

    private static int portOf(HttpServer server) {
        return server.getAddress()
                     .getPort();
    }

    @Test
    void rotateKey_clusterFlag_savesTheNewKeyUnderThatCluster() throws Exception {
        writeRegistry("fresh");
        addCluster("other", explicit);
        runCli("cluster", "rotate-key", "--cluster", "other");
        assertThat(explicitRequests).isNotEmpty();
        assertThat(keyFile("other")).exists();
        assertThat(keyFile("fresh")).as("the context's key file belongs to another cluster").doesNotExist();
    }

    private void addCluster(String name, HttpServer server) throws IOException {
        var registry = home.resolve(".aether").resolve("clusters.toml");

        Files.writeString(registry,
                          Files.readString(registry)
                         + "\n[clusters." + name
                         + "]\nendpoint = \"" + endpointOf(server)
                         + "\"\n");
    }

    private Path keyFile(String cluster) {
        return home.resolve(".aether")
                   .resolve("clusters")
                   .resolve(cluster)
                   .resolve("api-key");
    }
}
