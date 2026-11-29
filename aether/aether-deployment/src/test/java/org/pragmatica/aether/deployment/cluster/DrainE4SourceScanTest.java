// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import org.pragmatica.testlogging.SourceWalk;

import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// Source scans of E4 (#3413 P13a, lane A): R15 row 19 (one `processLive`, and E4's grant step calls it) and R3's scan (the TERMINATED input is
/// constructed at one site). The scans read source text with `//` comment lines removed, so a doc that names a call does not count as one.
///
/// Pairs as in [DrainE4DeriveTest]: the real assertion `@Disabled`, a `_today` tripwire beside it.
class DrainE4SourceScanTest {
    private static final Path CTMR = Path.of("src/main/java/org/pragmatica/aether/deployment/cluster/ClusterTopologyManagerRecord.java");
    private static final Path AETHER_ROOT = Path.of("..");
    private static final Pattern E4_READ_BODY = Pattern.compile("Promise<Unit> e4Read\\(NodeId target\\) \\{(.*?)\\n    \\}", Pattern.DOTALL);
    private static final Pattern PROCESS_LIVE_CALL = Pattern.compile("\\.processLive\\(");
    private static final Pattern DEMONSTRABLY_LIVE_CALL = Pattern.compile("\\.demonstrablyLive\\(");
    /// The input's constructor WITH arguments: `InstanceStatus`'s own zero-argument `Terminated.terminated()` is a different type.
    private static final Pattern TERMINATED_INPUT = Pattern.compile("Input\\.Terminated\\.terminated\\(|\\bTerminated\\.terminated\\([^)]");

    @Test
    void row19_today_e4ReadDoesNotCallProcessLive() throws IOException {
        assertThat(count(PROCESS_LIVE_CALL, e4ReadBody())).as("E4 is unwired: e4Read calls nothing. It calls processLive now: enable row19_ and delete this tripwire").isZero();
    }

    @Disabled("lane B: enable with E4-5; mutation: inline demonstrablyLive alone at E4's step")
    @Test
    void row19_e4ReadCallsProcessLive_andNoE4SiteReadsDemonstrablyLive() throws IOException {
        var body = e4ReadBody();

        assertThat(count(PROCESS_LIVE_CALL, body)).as("row 19: e4Read's grant step calls processLive").isEqualTo(1);
        assertThat(count(DEMONSTRABLY_LIVE_CALL, body)).as("row 19: no E4 site reads demonstrablyLive").isZero();
    }

    @Test
    void r3_today_noTerminatedInputIsConstructedInMainSources() throws IOException {
        assertThat(terminatedConstructions()).as("E4 is unwired: no constructor site. One exists now: enable r3_ and delete this tripwire").isZero();
    }

    @Disabled("lane B: enable with E4-7; mutation: build a TERMINATED input in reapConfirmed")
    @Test
    void r3_theTerminatedInputIsConstructedAtOneSite_inE4Read() throws IOException {
        assertThat(terminatedConstructions()).as("R3: one constructor site in aether main sources").isEqualTo(1);
        assertThat(count(TERMINATED_INPUT, e4ReadBody())).as("R3: that site is e4Read's grant branch").isEqualTo(1);
    }

    private static String e4ReadBody() throws IOException {
        var matcher = E4_READ_BODY.matcher(code(Files.readString(CTMR)));

        assertThat(matcher.find()).as("e4Read must be declared in ClusterTopologyManagerRecord").isTrue();

        return matcher.group(1);
    }

    private static long terminatedConstructions() throws IOException {
        var sources = SourceWalk.files(AETHER_ROOT)
                                .stream()
                                .filter(path -> path.toString().endsWith(".java"))
                                .filter(path -> path.toString().contains("/src/main/"))
                                .toList();
        var total = 0L;

        for (var source : sources) {
            total += count(TERMINATED_INPUT, code(Files.readString(source)));
        }

        return total;
    }

    private static long count(Pattern pattern, String text) {
        return pattern.matcher(text).results().count();
    }

    private static String code(String source) {
        return source.lines()
                     .filter(line -> !line.stripLeading().startsWith("//"))
                     .collect(Collectors.joining("\n"));
    }
}
