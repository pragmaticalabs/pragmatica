// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.cli.cluster;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.cli.ExitCode;
import org.pragmatica.aether.cli.OutputOptions;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;

import org.pragmatica.lang.utils.Causes;
import picocli.CommandLine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// Regression tests for `aether cluster export` format routing — Phase 3 item C7.
///
/// Closes §3.3 I (first bullet) in `aether/docs/internal/audits/integration-test-audit-2026-05-21.md`:
/// the `--format json` flag was previously a silent no-op for the body. After the
/// fix, JSON requests emit the canonical management-API envelope verbatim, while
/// the default (TABLE) format continues to emit the embedded `tomlContent`.
class ClusterExportFormatDispatchTest {
    private static final String SAMPLE_RESPONSE = """
            {
              "tomlContent": "[cluster]\\nname = \\"demo\\"\\n",
              "clusterName": "demo",
              "configVersion": "3",
              "coreCount": "5"
            }
            """;

    private final ByteArrayOutputStream out = new ByteArrayOutputStream();
    private PrintStream originalOut;

    @BeforeEach
    void redirectStdout() {
        originalOut = System.out;
        System.setOut(new PrintStream(out));
    }

    @AfterEach
    void restoreStdout() {
        System.setOut(originalOut);
    }

    @Test
    void shouldEmitTomlBody_tableFormat_returnsTrue() {
        assertTrue(ClusterExportCommand.shouldEmitTomlBody(parseOptions()));
    }

    @Test
    void shouldEmitTomlBody_jsonFormat_returnsFalse() {
        assertFalse(ClusterExportCommand.shouldEmitTomlBody(parseOptions("--format", "json")));
    }

    @Test
    void shouldEmitTomlBody_valueFormat_returnsFalse() {
        assertFalse(ClusterExportCommand.shouldEmitTomlBody(parseOptions("--format", "value")));
    }

    @Test
    void renderTomlBody_default_emitsEmbeddedToml() {
        var exitCode = ClusterExportCommand.renderTomlBody(SAMPLE_RESPONSE, false);

        assertEquals(ExitCode.SUCCESS, exitCode);

        var stdout = out.toString();

        assertTrue(stdout.contains("[cluster]"), () -> "Expected TOML section header, got: " + stdout);
        assertTrue(stdout.contains("name = \"demo\""), () -> "Expected TOML body, got: " + stdout);
        assertFalse(stdout.contains("\"tomlContent\""), () -> "JSON envelope leaked into TOML output: " + stdout);
    }

    @Test
    void renderTomlBody_withStatus_emitsHeaderComments() {
        ClusterExportCommand.renderTomlBody(SAMPLE_RESPONSE, true);

        var stdout = out.toString();

        assertTrue(stdout.contains("Exported from cluster \"demo\""),
                   () -> "Expected status header line, got: " + stdout);
        assertTrue(stdout.contains("Config version: 3"),
                   () -> "Expected configVersion comment, got: " + stdout);
        assertTrue(stdout.contains("Core count: 5"),
                   () -> "Expected coreCount comment, got: " + stdout);
    }

    /// #4548: nothing listens at the endpoint, so there is no live status; the output says so and is still an export.
    @Test
    void renderTomlBody_liveStatusUnavailable_saysSoAndEmitsToml() {
        var exitCode = ClusterHttpClient.fromPristineConnection(ClusterExportFormatDispatchTest::exportFromClosedPort);

        assertEquals(ExitCode.SUCCESS, exitCode);
        assertTrue(out.toString().contains("# Live status unavailable: "), out::toString);
        assertTrue(out.toString().contains("name = \"demo\""), out::toString);
    }

    private static int exportFromClosedPort() {
        ClusterHttpClient.setEndpointOverride("http://127.0.0.1:1");

        return ClusterExportCommand.renderTomlBody(SAMPLE_RESPONSE, true);
    }

    @Test
    void renderTomlBody_malformedResponse_returnsErrorCode() {
        var exitCode = ClusterExportCommand.renderTomlBody("{not valid json", false);

        assertEquals(ExitCode.ERROR, exitCode);
    }

    @Test
    void namingTheMissingRole_refusedKey_namesTheAdminKey() {
        for (var status : new int[]{401, 403}) {
            var refusal = new ClusterHttpClient.HttpError.ApiError(status, "refused");
            var named = ClusterExportCommand.namingTheMissingRole(refusal);

            assertEquals("the configuration text needs an ADMIN key", named.message());
            assertEquals(refusal, named.source().unwrap());
        }
    }

    @Test
    void namingTheMissingRole_otherFailure_isUnchanged() {
        var notFound = new ClusterHttpClient.HttpError.ApiError(404, "No cluster configuration stored");

        assertEquals(notFound, ClusterExportCommand.namingTheMissingRole(notFound));
    }

    private static OutputOptions parseOptions(String... args) {
        var options = new OutputOptions();
        new CommandLine(new Holder(options)).parseArgs(args);

        return options;
    }

    @CommandLine.Command(name = "holder")
    private static class Holder {
        @CommandLine.Mixin
        private final OutputOptions options;

        Holder(OutputOptions options) {
            this.options = options;
        }
    }

    /// #4548: the live status lines were left out without a word. The output is TOML, so the reason stays on one comment line.
    @Test
    void liveStatusUnavailable_multiLineCause_isOneCommentLine() {
        assertEquals("# Live status unavailable: HTTP 503: {  \"error\": \"x\" }",
                     ClusterExportCommand.liveStatusUnavailable(Causes.cause("HTTP 503: { \n\"error\": \"x\"\r\n}")));
    }
}
