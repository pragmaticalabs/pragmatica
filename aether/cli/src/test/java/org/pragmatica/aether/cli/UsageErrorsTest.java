// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.cli;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.pragmatica.lang.Option;

import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;

import static org.assertj.core.api.Assertions.assertThat;


/// #4734 — a refused command line is reported by the position of the refused argument or the name of the option, never
/// by what was typed. The same holds for a line of a session and for an argument file.
@Isolated
@Timeout(value = 300, unit = TimeUnit.SECONDS)
class UsageErrorsTest {
    private static final String TYPED = "qzword";
    private static final String KEY = "'--api-key'";
    private static final String PART = "(part of an argument)";

    @TempDir
    private Path home;

    private record Refused(String expected, List<String> args) {}

    private static Refused refused(String expected, String... args) {
        return new Refused(expected, List.of(args));
    }

    private static String at(int position) {
        return "(argument " + position + ")";
    }

    private static final List<Refused> LINES =
        List.of(refused(at(1), "--api-kye=" + TYPED, "status"),
                refused(at(1), "--api-kye", TYPED, "status"),
                refused(at(2), "status", "--api-kye", TYPED),
                refused(at(2), "status", "--api-kye=" + TYPED),
                refused(at(1), "-api-key=" + TYPED, "status"),
                refused(at(2), "--api-key=", TYPED, "status"),
                refused(at(1), "--api-key" + TYPED, "status"),
                refused(at(1), "--api", TYPED, "status"),
                refused(at(1), "--api-k=" + TYPED, "status"),
                refused(at(1), "--apikey:" + TYPED, "status"),
                refused(at(1), "api-key=" + TYPED, "status"),
                refused(at(1), "\u2014api-key", TYPED, "status"),
                refused(at(3), "--api-key", "=", TYPED, "status"),
                refused(at(3), "--api-key", "=", "-z" + TYPED, "status"),
                refused(at(2), "-vvv", "--api-kye=" + TYPED, "status"),
                refused(at(3), "--api-key", TYPED, "staus"),
                refused(at(2), "cluster", "staus", "--api-key", TYPED),
                refused(at(1), "staus", "--api-key=" + TYPED),
                refused(at(1), TYPED),
                refused(at(3), "status", "node-a", TYPED),
                refused(at(2), "-k", TYPED, "status"),
                refused(PART, "-k" + TYPED, "status"),
                refused(KEY, "--api-key", "-k" + TYPED, "status"),
                refused(KEY, "--api-key=-k" + TYPED, "status"),
                refused(KEY, "status", "--api-key", "-k" + TYPED),
                refused(KEY, "status", "--api-key=-k" + TYPED),
                refused(KEY, "-vvv", "--api-key", "-k" + TYPED, "status"),
                refused(KEY, "--api-key", TYPED, "--api-key", TYPED + "2", "status"),
                refused(KEY, "--api-key=" + TYPED, "--api-key=" + TYPED + "2", "status"),
                refused("'--instances'", "scale", "g:a:1.0.0", "--api-key", "-n" + TYPED),
                refused("'--instances'", "scale", "g:a:1.0.0", "--api-kye", "-n" + TYPED),
                refused("'--instances'", "--api-key", TYPED, "scale"),
                refused("'--request-timeout'", "--api-key", TYPED, "--request-timeout", TYPED, "status"),
                refused("'--request-timeout'", "--api-ky", TYPED, "--request-timeout", TYPED, "status"),
                refused("'--request-timeout'", "--request-timeout", TYPED, "status"));

    /// What an argument file holds; the line is `@file status`.
    private static final List<Refused> FILES =
        List.of(refused(at(1), "--api-kye", TYPED),
                refused(at(1), "--api-kye=" + TYPED),
                refused(at(1), "--api-key=", TYPED),
                refused(KEY, "--api-key", "-k" + TYPED),
                refused(KEY, "--api-key=-k" + TYPED));

    private InProcessCli.Outcome run(String lines, String... args) throws IOException {
        var variables = new HashMap<>(System.getenv());

        variables.remove("AETHER_API_KEY");
        variables.remove("AETHER_ENDPOINT");

        return InProcessCli.run(home,
                                variables,
                                Option.some(Files.writeString(home.resolve("repl-input"), lines)),
                                args);
    }

    private String session(String... args) throws IOException {
        return run(String.join(" ", args) + "\nexit\n", "--connect", "http://127.0.0.1:1").output();
    }

    private String fileOf(int number, List<String> content) throws IOException {
        return "@" + Files.writeString(home.resolve("arguments-" + number), String.join("\n", content));
    }

    private List<Refused> everyLine() throws IOException {
        var lines = new ArrayList<>(LINES);

        for (int i = 0; i < FILES.size(); i++) {
            lines.add(refused(FILES.get(i).expected(), fileOf(i, FILES.get(i).args()), "status"));
        }

        return lines;
    }

    @Test
    void refusedLine_namesThePlaceOrTheOption_notWhatWasTyped() throws IOException {
        var softly = new SoftAssertions();

        for (var line : everyLine()) {
            var outcome = run("", line.args().toArray(String[]::new));

            softly.assertThat(outcome.exit()).as("exit of %s", line).isEqualTo(2);
            softly.assertThat(outcome.output()).as("%s", line).contains(line.expected()).doesNotContain(TYPED);
        }

        softly.assertAll();
    }

    @Test
    void refusedSessionLine_countsWhatWasTypedOnTheLine() throws IOException {
        var softly = new SoftAssertions();

        for (var line : everyLine()) {
            softly.assertThat(session(line.args().toArray(String[]::new)))
                  .as("%s", line)
                  .contains(line.expected())
                  .doesNotContain(TYPED);
        }

        softly.assertAll();
    }

    @Test
    void repeatedWord_isCountedWhereItWasRefused() throws IOException {
        assertThat(run("", "status", "node-a", "node-a").output()).contains(at(3));
        assertThat(session("status", "node-a", "node-a")).contains(at(3));
    }

    @Test
    void misspelledCommand_getsASuggestion() throws IOException {
        var outcome = run("", "staus");

        assertThat(outcome.exit()).as(outcome.output()).isEqualTo(2);
        assertThat(outcome.output()).contains(at(1), "Did you mean", "aether status").doesNotContain("staus");
    }

    @Test
    void refusedNumber_saysWhatWasExpected() throws IOException {
        assertThat(run("", "--request-timeout", TYPED, "status").output()).contains("'--request-timeout'", "(int)");
    }

    @Test
    void blankClusterTarget_saysThatItIsBlank() throws IOException {
        assertThat(run("", "--config", " ", "status").output()).contains("'--config'", "a blank value names no cluster");
    }

    /// The parser accepts this line; the session refuses it.
    @Test
    void sessionLineWithConfig_isRefusedWithoutItsValue() throws IOException {
        for (var args : List.of(List.of("--config", TYPED, "status"),
                                List.of("--config=" + TYPED, "status"),
                                List.of("cluster", "list-keys", "--config", TYPED),
                                List.of(fileOf(FILES.size(), List.of("--config", TYPED)), "status"))) {
            assertThat(session(args.toArray(String[]::new))).contains("--config is read only when a session is started",
                                                                      "Nothing was changed and nothing was sent",
                                                                      "leave the session")
                                                            .doesNotContain(TYPED);
        }
    }

    @Test
    void unreadableArgumentFile_isCountedNotNamed() throws IOException {
        var directory = "@" + Files.createDirectories(home.resolve(TYPED));
        var nested = fileOf(FILES.size(), List.of(directory));

        for (var file : List.of(directory, nested)) {
            var outcome = run("", "-v", file, "status");

            assertThat(outcome.exit()).as(outcome.output()).isEqualTo(1);
            assertThat(outcome.output()).contains("could not be read", at(2)).doesNotContain(TYPED, "Exception");
            assertThat(session("-v", file, "status")).contains("could not be read", at(2)).doesNotContain(TYPED, "Exception");
        }
    }
}
