// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.cli;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;


/// #4069 — `--no-color` was accepted and read by nothing. The CLI's colour is picocli's, on help and on usage errors.
/// Each run forces it on with `picocli.ansi`, since a child process here has no terminal: without the positive controls
/// an output with no escape sequence would prove nothing.
class AetherCliColorTest {
    private static final String ESCAPE = "\u001B[";

    @TempDir
    Path home;

    @Test
    void help_isColoured_unlessNoColorIsGiven() throws Exception {
        assertThat(runCli("/dev/null", "--help")).contains(ESCAPE);
        assertThat(runCli("/dev/null", "--no-color", "--help")).contains("Usage").doesNotContain(ESCAPE);
        assertThat(runCli("/dev/null", "cluster", "--help", "--no-color")).contains("Usage").doesNotContain(ESCAPE);
    }

    @Test
    void usageError_isColoured_unlessNoColorIsGiven() throws Exception {
        assertThat(runCli("/dev/null", "--no-such-option")).contains(ESCAPE);
        assertThat(runCli("/dev/null", "--no-color", "--no-such-option")).contains("Unknown option")
                  .doesNotContain(ESCAPE);
    }

    @Test
    void session_startedWithNoColor_printsNoColourForItsLines() throws Exception {
        var lines = Files.writeString(home.resolve("lines"), "cluster --help\nexit\n").toString();

        assertThat(runCli(lines, "--no-color")).contains("aether>", "Usage").doesNotContain(ESCAPE);
    }

    @Test
    void sessionLine_withNoColor_isPlain_andTheNextLineIsColouredAgain() throws Exception {
        var lines = Files.writeString(home.resolve("lines"), "cluster --help --no-color\nexit\n").toString();

        assertThat(runCli(lines)).contains("aether>", "Usage").doesNotContain(ESCAPE);
        var both = Files.writeString(home.resolve("both"),
                                     "cluster --help --no-color\ncluster --help\nexit\n")
                        .toString();

        assertThat(runCli(both)).contains(ESCAPE);
    }

    /// #4069 — the value form picocli accepts means what it says, at the start and in a session.
    @Test
    void noColorWithAValue_isObeyed() throws Exception {
        assertThat(runCli("/dev/null", "--no-color=true", "--help")).contains("Usage").doesNotContain(ESCAPE);
        assertThat(runCli("/dev/null", "--no-color=false", "--help")).contains(ESCAPE);
        // Named at the root, read after a subcommand has been parsed.
        assertThat(runCli("/dev/null", "--no-color", "cluster", "--help")).contains("Usage").doesNotContain(ESCAPE);
        assertThat(runCli("/dev/null", "--no-color=true", "--no-such-option")).contains("Unknown option")
                  .doesNotContain(ESCAPE);
        var lines = Files.writeString(home.resolve("lines"), "cluster --help\nexit\n").toString();

        assertThat(runCli(lines, "--no-color=true")).contains("aether>", "Usage").doesNotContain(ESCAPE);
    }

    /// A line's own value beats the session's for that line, and the next line is the session's again.
    @Test
    void sessionLine_askingForColour_getsIt_andTheNextLineIsPlainAgain() throws Exception {
        var lines = Files.writeString(home.resolve("lines"), "cluster --help --no-color=false\nexit\n").toString();

        assertThat(runCli(lines, "--no-color")).contains("aether>", ESCAPE);
        var both = Files.writeString(home.resolve("both"),
                                     "cluster --help --no-color=false\ncluster --help\nexit\n")
                        .toString();
        var segments = runCli(both, "--no-color").split("aether> ", -1);

        assertThat(segments).hasSize(4);
        assertThat(segments[1]).contains(ESCAPE);
        assertThat(segments[2]).contains("Usage").doesNotContain(ESCAPE);
    }

    /// The real entry point in a child JVM: `main` ends with `System.exit`.
    private String runCli(String input, String... args) throws IOException, InterruptedException {
        var command = new ArrayList<String>();

        command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        command.add("-XX:+UseCompactObjectHeaders");
        command.add("-Duser.home=" + home);
        command.add("-Dpicocli.ansi=true");
        command.add("-cp");
        command.add(System.getProperty("java.class.path"));
        command.add(AetherCli.class.getName());
        command.addAll(List.of(args));
        var output = Files.createTempFile(home, "cli-", ".out");
        var builder = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(output.toFile());

        builder.environment().remove("AETHER_API_KEY");
        builder.environment().remove("AETHER_ENDPOINT");
        builder.environment().remove("NO_COLOR");
        var process = builder.redirectInput(Path.of(input).toFile()).start();

        if (!process.waitFor(60, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            fail("CLI did not exit within 60 s; output so far:\n" + Files.readString(output, StandardCharsets.UTF_8));
        }

        return Files.readString(output, StandardCharsets.UTF_8);
    }
}
