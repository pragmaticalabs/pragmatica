// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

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
    private static final Pattern ACTIVATE_BODY = Pattern.compile("public synchronized void activate\\(\\) \\{(.*?)\\n    \\}", Pattern.DOTALL);
    private static final Pattern ISSUE_MAP_CALL = Pattern.compile("\\be4Issues\\.(\\w+)\\(");
    private static final Pattern ISSUE_MAP_REMOVE_HEAD_ISSUE = Pattern.compile("\\be4Issues\\.remove\\([^,()]+,[^()]+\\)");
    /// Every way to take an entry out of the map or to hand out a view that can: the single remover is `remove(head, issue)`, plus activate's `clear()`.
    private static final Set<String> OTHER_REMOVERS = Set.of("removeIf", "compute", "computeIfPresent", "merge", "replace", "replaceAll", "keySet", "values", "entrySet");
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

    @Test
    void e4Issues_today_noCallSiteTouchesTheMap() throws IOException {
        assertThat(issueMapCalls(code(Files.readString(CTMR))).count()).as("E4 is unwired: nothing calls the issue map. Something does now: enable e4Issues_ and delete this tripwire").isZero();
    }

    @Disabled("lane B: enable with E4-8 and E4-9 (G26 r2 M3, M4); mutation: a second remover (remove(head), removeIf, compute) or activate clearing after tenure.begin")
    @Test
    void e4Issues_theOnlyRemovalIsRemoveHeadIssue_andActivateClearsItBeforeTheTenureBegins() throws IOException {
        var source = code(Files.readString(CTMR));
        var calls = issueMapCalls(source).toList();

        assertThat(calls.stream().filter("remove"::equals).count()).as("M3: one remove call on the issue map").isEqualTo(1);
        assertThat(count(ISSUE_MAP_REMOVE_HEAD_ISSUE, source)).as("M3: that remove is remove(head, issue), never remove(head)").isEqualTo(1);
        assertThat(calls.stream().filter(OTHER_REMOVERS::contains).toList()).as("M3: no other way to take an entry out").isEmpty();
        assertThat(calls.stream().filter("clear"::equals).count()).as("M4: one clear on the issue map").isEqualTo(1);

        var activate = activateBody(source);

        assertThat(activate).as("M4: activate clears the issue map").contains("e4Issues.clear()");
        assertThat(activate.indexOf("e4Issues.clear()")).as("M4: before tenure.begin()").isLessThan(activate.indexOf("tenure.begin()"));
        assertThat(activate).as("M4: activate clears the sightings").contains("e4Sightings.clear()");
        assertThat(activate.indexOf("e4Sightings.clear()")).as("M4: before tenure.begin()").isLessThan(activate.indexOf("tenure.begin()"));
    }

    private static Stream<String> issueMapCalls(String source) {
        return ISSUE_MAP_CALL.matcher(source).results().map(match -> match.group(1));
    }

    private static String activateBody(String source) {
        var matcher = ACTIVATE_BODY.matcher(source);

        assertThat(matcher.find()).as("activate must be declared in ClusterTopologyManagerRecord").isTrue();

        return matcher.group(1);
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
