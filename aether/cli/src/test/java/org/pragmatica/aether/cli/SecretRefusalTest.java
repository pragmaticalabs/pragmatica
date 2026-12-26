// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.cli;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import org.pragmatica.lang.Option;
import org.pragmatica.portbind.HeldPort;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;

import picocli.CommandLine;

import static org.assertj.core.api.Assertions.assertThat;


/// #4734 — a refused command line or key does not repeat a secret value: the refusal names where the value came from.
@Isolated
@Timeout(value = 120, unit = TimeUnit.SECONDS)
class SecretRefusalTest {
    private static final String MARK = "qzmark";
    private static final String LEFT_OUT = "The error message is left out because it can contain input.";
    private static final String INNER_NEWLINE = MARK + "\n" + MARK;
    private static final String ABOVE_LATIN_1 = MARK + "\u2019" + MARK;
    private static final String CONTROL = MARK + "\u0001" + MARK;
    private static final String LINES = "status\ncluster list-keys\nexit\n";
    private static final String CONTEXT_VARIABLE = "FRESH_CLUSTER_KEY";

    @TempDir
    private Path home;

    private final List<String> requests = new CopyOnWriteArrayList<>();
    private HttpServer server;

    @BeforeEach
    void listen() throws IOException {
        server = HeldPort.httpServer();
        server.createContext("/", this::record);
        server.start();
    }

    private void record(HttpExchange exchange) throws IOException {
        requests.add(exchange.getRequestURI().getPath());
        var body = "{}".getBytes(StandardCharsets.UTF_8);

        exchange.sendResponseHeaders(200, body.length);
        exchange.getResponseBody().write(body);
        exchange.close();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private String endpoint() {
        return "http://127.0.0.1:" + server.getAddress()
                                           .getPort();
    }

    private InProcessCli.Outcome run(Map<String, String> given, String lines, String... args) throws IOException {
        var variables = new HashMap<>(System.getenv());

        variables.remove("AETHER_API_KEY");
        variables.remove("AETHER_ENDPOINT");
        variables.putAll(given);

        return InProcessCli.run(home,
                                variables,
                                Option.some(Files.writeString(home.resolve("repl-input"), lines)),
                                args);
    }

    private void assertRefused(InProcessCli.Outcome outcome, String source) {
        assertThat(outcome.output()).contains(source).doesNotContain(MARK);
        assertThat(requests).isEmpty();
    }

    private void assertCommandRefused(InProcessCli.Outcome outcome, String source) {
        assertThat(outcome.exit()).as(outcome.output()).isNotZero();
        assertRefused(outcome, source);
    }

    private void assertOptionKeyRefused(String key) throws IOException {
        assertCommandRefused(run(Map.of(), "", "--connect", endpoint(), "--api-key", key, "status"), "--api-key");
        assertCommandRefused(run(Map.of(), "", "--connect", endpoint(), "--api-key", key, "cluster", "list-keys"),
                             "--api-key");
    }

    @Test
    void keyFromOption_innerNewline_isRefusedBySource() throws IOException {
        assertOptionKeyRefused(INNER_NEWLINE);
    }

    @Test
    void keyFromOption_characterAboveLatin1_isRefusedBySource() throws IOException {
        assertOptionKeyRefused(ABOVE_LATIN_1);
    }

    private void assertVariableKeyRefused(String key) throws IOException {
        var variables = Map.of("AETHER_API_KEY", key);

        assertCommandRefused(run(variables, "", "--connect", endpoint(), "status"), "AETHER_API_KEY");
        assertCommandRefused(run(variables, "", "--connect", endpoint(), "cluster", "list-keys"), "AETHER_API_KEY");
    }

    @Test
    void keyFromVariable_innerNewline_isRefusedBySource() throws IOException {
        assertVariableKeyRefused(INNER_NEWLINE);
    }

    @Test
    void keyFromVariable_characterAboveLatin1_isRefusedBySource() throws IOException {
        assertVariableKeyRefused(ABOVE_LATIN_1);
    }

    private void assertContextKeyRefused(String key) throws IOException {
        var variables = Map.of(CONTEXT_VARIABLE, key);

        Files.createDirectories(home.resolve(".aether"));
        Files.writeString(home.resolve(".aether").resolve("clusters.toml"),
                          "[current]\ncontext = \"fresh\"\n\n[clusters.fresh]\nendpoint = \"" + endpoint()
                         + "\"\napi_key_env = \"" + CONTEXT_VARIABLE
                         + "\"\n");
        assertCommandRefused(run(variables, "", "status"), CONTEXT_VARIABLE);
        assertCommandRefused(run(variables, "", "cluster", "list-keys"), CONTEXT_VARIABLE);
        assertCommandRefused(run(variables, "", "cluster", "list-keys", "--cluster", "fresh"), CONTEXT_VARIABLE);
    }

    @Test
    void keyFromContextVariable_innerNewline_isRefusedBySource() throws IOException {
        assertContextKeyRefused(INNER_NEWLINE);
    }

    @Test
    void keyFromContextVariable_characterAboveLatin1_isRefusedBySource() throws IOException {
        assertContextKeyRefused(ABOVE_LATIN_1);
    }

    private void assertSessionKeyRefused(String key) throws IOException {
        assertRefused(run(Map.of(), LINES, "--connect", endpoint(), "--api-key", key), "session");
    }

    @Test
    void keyOfTheSession_innerNewline_isRefusedBySource() throws IOException {
        assertSessionKeyRefused(INNER_NEWLINE);
    }

    @Test
    void keyOfTheSession_characterAboveLatin1_isRefusedBySource() throws IOException {
        assertSessionKeyRefused(ABOVE_LATIN_1);
    }

    /// A line is cut at white space, so its key cannot hold a newline: another control character stands in. The
    /// session's own usable key is not sent in place of the refused one.
    @Test
    void keyOfASessionLine_isRefusedBySource() throws IOException {
        for (var key : List.of(CONTROL, ABOVE_LATIN_1)) {
            var lines = "--api-key " + key + " status\n--api-key " + key + " cluster list-keys\nexit\n";

            assertRefused(run(Map.of(), lines, "--connect", endpoint(), "--api-key", "usable"), "--api-key");
        }
    }

    /// The key is looked at when a request needs it.
    @Test
    void unusableKey_commandThatSendsNothing_runs() throws IOException {
        var outcome = run(Map.of("AETHER_API_KEY", INNER_NEWLINE), "", "cluster", "list");

        assertThat(outcome.exit()).as(outcome.output()).isZero();
    }

    private void assertInitRefused(String provider, String expected, String... extra) throws IOException {
        var output = home.resolve("cluster-config.toml");
        var line = new ArrayList<>(List.of("cluster",
                                           "init",
                                           "--non-interactive",
                                           "--target",
                                           "cloud",
                                           "--provider",
                                           provider,
                                           "--region",
                                           "hel1",
                                           "--instance-type",
                                           "cpx32",
                                           "--ssh-public-key",
                                           "id.pub",
                                           "--admin-cidr",
                                           "203.0.113.0/24",
                                           "--core-nodes",
                                           "5",
                                           "--name",
                                           "prod-eu",
                                           "--output",
                                           output.toString()));

        line.addAll(List.of(extra));
        assertCommandRefused(run(Map.of(), "", line.toArray(String[]::new)),
                             expected);
        assertThat(output).doesNotExist();
    }

    private void assertHetznerInitRefused(String option, String... extra) throws IOException {
        var line = new ArrayList<>(List.of("--credential-env", "HCLOUD_TOKEN"));

        line.addAll(List.of(extra));
        assertInitRefused("hetzner", option, line.toArray(String[]::new));
    }

    @Test
    void credentialVariableName_isRefusedByOption() throws IOException {
        assertInitRefused("hetzner", "--credential-env", "--credential-env", MARK);
    }

    @Test
    void credentialEntry_isRefusedByOptionAndKnownKey() throws IOException {
        assertInitRefused("aws", "--credential-env", "--credential-env", MARK);
        assertInitRefused("aws", "--credential-env", "--credential-env", MARK + "=" + MARK);
        assertInitRefused("aws", "--credential-env secret_access_key", "--credential-env", "secret_access_key=" + MARK);
    }

    @Test
    void databaseHost_refused_isReportedByKind() throws IOException {
        assertHetznerInitRefused("Invalid host: expected hostname or IPv4 address",
                                 "--db-host",
                                 "app:" + MARK + "@db.example.com",
                                 "--db-name",
                                 "orders",
                                 "--db-user",
                                 "orders",
                                 "--db-password-env",
                                 "DB_PASSWORD");
    }

    @Test
    void hostList_refused_isReportedByKind() throws IOException {
        var output = home.resolve("cluster-config.toml");
        var outcome = run(Map.of(),
                          "",
                          "cluster",
                          "init",
                          "--non-interactive",
                          "--target",
                          "ssh",
                          "--hosts",
                          "op:" + MARK + "@h1.example.com,h2,h3,h4,h5",
                          "--ssh-user",
                          "op",
                          "--ssh-key",
                          "id",
                          "--core-nodes",
                          "5",
                          "--name",
                          "prod-eu",
                          "--output",
                          output.toString());

        assertCommandRefused(outcome, "Invalid host: expected hostname or IPv4 address");
        assertThat(output).doesNotExist();
    }

    @Test
    void databaseHost_plainTypo_isNamed() throws IOException {
        assertHetznerInitRefused("Invalid host 'db_example': expected hostname or IPv4 address",
                                 "--db-host",
                                 "db_example",
                                 "--db-name",
                                 "orders",
                                 "--db-user",
                                 "orders",
                                 "--db-password-env",
                                 "DB_PASSWORD");
    }

    @Test
    void databasePasswordVariableName_isRefusedByOption() throws IOException {
        assertHetznerInitRefused("--db-password-env",
                                 "--db-host",
                                 "db.example.com",
                                 "--db-name",
                                 "orders",
                                 "--db-user",
                                 "orders",
                                 "--db-password-env",
                                 MARK);
    }

    @Test
    void tlsVariableNames_areRefusedByOption() throws IOException {
        assertHetznerInitRefused("--tls-key-env", "--tls", "env", "--tls-cert-env", "TLS_CERT", "--tls-key-env", MARK);
        assertHetznerInitRefused("--tls-cert-env", "--tls", "env", "--tls-cert-env", MARK, "--tls-key-env", "TLS_KEY");
    }

    @Test
    void clusterSecretVariableName_isRefusedByOption() throws IOException {
        assertHetznerInitRefused("--secret-env", "--secret", "env", "--secret-env", MARK);
    }

    @Test
    void clusterSecretMode_isRefusedByOption() throws IOException {
        assertHetznerInitRefused("--secret", "--secret", MARK);
    }

    @Test
    void commandThatThrows_isReportedByClassAndFrameOnly() throws IOException {
        for (var line : List.of(List.of("status"), List.of("cluster", "list-keys"))) {
            var args = new ArrayList<>(List.of("--connect", "http://admin:" + MARK + "@no such host"));

            args.addAll(line);
            var outcome = run(Map.of(), "", args.toArray(String[]::new));

            assertThat(outcome.exit()).as(outcome.output()).isEqualTo(CommandLine.ExitCode.SOFTWARE);
            assertThat(outcome.output()).contains("aether " + String.join(" ", line),
                                                  LEFT_OUT,
                                                  IllegalArgumentException.class.getName(),
                                                  "at java.base/java.net.URI.create")
                      .doesNotContain(MARK);
        }
    }

    @CommandLine.Command(name = "throwing")
    private static final class Throwing implements Callable<Integer> {
        @Override
        public Integer call() {
            var error = new IllegalStateException(MARK, new IOException(MARK, new ArithmeticException(MARK)));

            error.addSuppressed(new UnsupportedOperationException(MARK));

            throw error;
        }
    }

    @Test
    void commandThatThrows_causesAreReportedByClassOnly() {
        var output = new StringWriter();
        var command = new CommandLine(new Throwing()).setErr(new PrintWriter(output, true));

        assertThat(UsageErrors.execute(command, new String[0], new String[0])).isEqualTo(CommandLine.ExitCode.SOFTWARE);
        assertThat(output.toString()).contains("throwing",
                                               LEFT_OUT,
                                               IllegalStateException.class.getName(),
                                               IOException.class.getName(),
                                               ArithmeticException.class.getName(),
                                               Throwing.class.getName() + ".call")
                  .doesNotContain(MARK);
    }
}
