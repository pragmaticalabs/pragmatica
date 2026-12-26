// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.cli;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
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

import static org.assertj.core.api.Assertions.assertThat;


/// #4734 — a key that looks like an option (`-k...`) reaches the node from every source that does not put it on the
/// command line, and a refused command line does not repeat it.
@Isolated
@Timeout(value = 120, unit = TimeUnit.SECONDS)
class AetherCliDashKeyTest {
    private static final String DASH_KEY = "-kfixed-dash-key";
    private static final String LINES = "status\ncluster list-keys\nexit\n";

    @TempDir
    private Path home;

    private final List<String> sentKeys = new CopyOnWriteArrayList<>();
    private HttpServer server;

    @BeforeEach
    void listen() throws IOException {
        server = HeldPort.httpServer();
        server.createContext("/", this::recordKey);
        server.start();
    }

    private void recordKey(HttpExchange exchange) throws IOException {
        sentKeys.add(String.valueOf(exchange.getRequestHeaders().getFirst("X-API-Key")));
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

    private InProcessCli.Outcome run(Option<String> keyVariable, String lines, String... args) throws IOException {
        var variables = new HashMap<>(System.getenv());

        variables.remove("AETHER_API_KEY");
        variables.remove("AETHER_ENDPOINT");
        keyVariable.onPresent(key -> variables.put("AETHER_API_KEY", key));

        return InProcessCli.run(home,
                                variables,
                                Option.some(Files.writeString(home.resolve("repl-input"), lines)),
                                args);
    }

    private void assertEveryRequestCarries(String key, InProcessCli.Outcome outcome) {
        assertThat(sentKeys).as(outcome.output()).hasSizeGreaterThanOrEqualTo(2).containsOnly(key);
    }

    @Test
    void repl_keyFromVariable_beginningWithDash_reachesEveryLine() throws IOException {
        var outcome = run(Option.some(DASH_KEY), LINES, "--connect", endpoint());

        assertEveryRequestCarries(DASH_KEY, outcome);
    }

    @Test
    void repl_savedContextKey_beginningWithDash_reachesEveryLine() throws IOException {
        var directory = Files.createDirectories(home.resolve(".aether").resolve("clusters").resolve("fresh"));

        Files.writeString(directory.resolve("api-key"), DASH_KEY);
        Files.writeString(home.resolve(".aether").resolve("clusters.toml"),
                          "[current]\ncontext = \"fresh\"\n\n[clusters.fresh]\nendpoint = \"" + endpoint() + "\"\n");
        var outcome = run(Option.empty(), LINES);

        assertEveryRequestCarries(DASH_KEY, outcome);
    }

    /// The session's own `--api-key` is handed to the lines too. This value is one picocli accepts as typed.
    @Test
    void repl_keyFromSessionOption_reachesEveryLine() throws IOException {
        var outcome = run(Option.empty(), LINES, "--connect", endpoint(), "--api-key", "-zfixed-dash-key");

        assertEveryRequestCarries("-zfixed-dash-key", outcome);
    }

    @Test
    void keyRefusedAsOption_messageNamesTheOption_notTheValue() throws IOException {
        for (var args : List.of(List.of("--api-key", DASH_KEY, "status"),
                                List.of("--api-key=" + DASH_KEY, "status"),
                                List.of("status", "--api-key", DASH_KEY),
                                List.of("status", "--api-key=" + DASH_KEY))) {
            var outcome = run(Option.empty(), "", args.toArray(String[]::new));

            assertThat(outcome.exit()).as(outcome.output()).isEqualTo(2);
            assertThat(outcome.output()).contains("'--api-key'", "AETHER_API_KEY").doesNotContain("kfixed");
        }

        assertThat(sentKeys).isEmpty();
    }

    @Test
    void replLine_keyRefusedAsOption_messageDoesNotRepeatTheValue() throws IOException {
        var outcome = run(Option.empty(), "--api-key " + DASH_KEY + " status\nexit\n", "--connect", endpoint());

        assertThat(outcome.output()).contains("'--api-key'").doesNotContain("kfixed");
    }

    @Test
    void conversionError_withKeyOnLine_namesOptionAndExpectation_notTheValue() throws IOException {
        var outcome = run(Option.empty(), "", "--api-key", "plain-key", "--request-timeout", "soon", "status");

        assertThat(outcome.exit()).as(outcome.output()).isEqualTo(2);
        assertThat(outcome.output()).contains("'--request-timeout'", "(int)").doesNotContain("soon", "plain-key");
    }

    @Test
    void conversionError_withMisspelledOptionOnLine_doesNotRepeatTheValue() throws IOException {
        var outcome = run(Option.empty(), "", "--api-ky", "word", "--request-timeout", "soon", "status");

        assertThat(outcome.output()).contains("'--request-timeout'").doesNotContain("soon");
    }

    @Test
    void conversionError_withoutKeyOnLine_keepsItsOwnMessage() throws IOException {
        var outcome = run(Option.empty(), "", "--request-timeout", "soon", "status");

        assertThat(outcome.output()).contains("--request-timeout", "soon");
    }

    @Test
    void misspelledOption_messageNamesTheOption_notTheValue() throws IOException {
        for (var value : List.of(DASH_KEY, "kfixed-plain-key")) {
            for (var args : List.of(List.of("--api-ky", value, "status"),
                                    List.of("--api-ky=" + value, "status"),
                                    List.of("status", "--api-ky", value),
                                    List.of("status", "--api-ky=" + value))) {
                var outcome = run(Option.empty(), "", args.toArray(String[]::new));

                assertThat(outcome.exit()).as(outcome.output()).isEqualTo(2);
                assertThat(outcome.output()).contains("'--api-ky'").doesNotContain("kfixed");
            }
        }

        assertThat(sentKeys).isEmpty();
    }

    @Test
    void unmatchedWordWithoutOption_keepsItsOwnMessage() throws IOException {
        var outcome = run(Option.empty(), "", "status", "node-a", "surplus-word");

        assertThat(outcome.exit()).as(outcome.output()).isEqualTo(2);
        assertThat(outcome.output()).contains("surplus-word");
    }

    private void assertRefusedWithoutValue(String lines, String... args) throws IOException {
        var outcome = run(Option.empty(), lines, args);

        assertThat(outcome.output()).contains("not repeated").doesNotContain("kfixed");
        assertThat(sentKeys).isEmpty();
    }

    private void assertNamedWithoutValue(String name, String... args) throws IOException {
        var outcome = run(Option.empty(), "", args);

        assertThat(outcome.exit()).as(outcome.output()).isEqualTo(2);
        assertThat(outcome.output()).contains("'" + name + "'").doesNotContain("kfixed");
        assertThat(sentKeys).isEmpty();
    }

    @Test
    void misspelledAssignment_doesNotRepeatTheValue() throws IOException {
        assertNamedWithoutValue("--api-kye", "--api-kye=kfixed-plain-key", "status");
    }

    @Test
    void misspelledSeparate_doesNotRepeatTheValue() throws IOException {
        assertNamedWithoutValue("--api-kye", "--api-kye", "kfixed-plain-key", "status");
    }

    @Test
    void singleDashAssignment_doesNotRepeatTheValue() throws IOException {
        assertNamedWithoutValue("-api-key", "-api-key=kfixed-plain-key", "status");
    }

    @Test
    void blankAssignment_doesNotRepeatTheFollowingValue() throws IOException {
        assertNamedWithoutValue("--api-key", "--api-key=", "kfixed-plain-key", "status");
    }

    @Test
    void nameRunningOn_isReportedAsTheKeyOption() throws IOException {
        assertNamedWithoutValue("--api-key", "--api-keykfixed-plain-key", "status");
    }

    @Test
    void replLine_misspelledAssignment_doesNotRepeatTheValue() throws IOException {
        var outcome = run(Option.empty(), "--api-kye=kfixed-plain-key status\nexit\n", "--connect", endpoint());

        assertThat(outcome.output()).contains("'--api-kye'").doesNotContain("kfixed");
    }

    @Test
    void shortNumberOption_afterSubcommand_doesNotRepeatTheValue() throws IOException {
        assertRefusedWithoutValue("", "scale", "g:a:1.0.0", "--api-key", "-nkfixed-dash-key");
    }

    @Test
    void mistypedCommand_keepsItsOwnMessage() throws IOException {
        var outcome = run(Option.empty(), "", "staus");

        assertThat(outcome.exit()).as(outcome.output()).isEqualTo(2);
        assertThat(outcome.output()).contains("'staus'", "status");
    }

    @Test
    void keyFromOptionAssignment_beginningWithDash_isSent() throws IOException {
        var outcome = run(Option.empty(), "", "--connect", endpoint(), "--api-key=-zfixed-dash-key", "status");

        assertThat(sentKeys).as(outcome.output()).isNotEmpty().containsOnly("-zfixed-dash-key");
    }

    @Test
    void help_namesTheFormThatTakesAnyKey() throws IOException {
        var outcome = run(Option.empty(), "", "--help");

        assertThat(outcome.output().replaceAll("\\s+", " ")).contains("AETHER_API_KEY takes any key");
    }
}
