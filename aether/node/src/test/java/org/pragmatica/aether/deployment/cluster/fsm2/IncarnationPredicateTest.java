// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster.fsm2;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.pragmatica.testlogging.SourceWalk;
import static org.assertj.core.api.Assertions.assertThat;

/// #4226 I-ID (design 3.6 "one predicate"): an incarnation is compared only through `Incarnations.sameIncarnation`. Pins its callers in
/// aether-deployment and aether/node main to the landed part of I-ID's site list (P2: site 4, `RetirementUnit`; P3 adds the CTM sites 1 to
/// 3, P4 the CPR and NRW sites 5 and 6), and that no epoch equality (`epochOf(...) ==`/`!=`, `epoch() ==`/`!=`) remains in those trees. Red
/// when a comparison site compares a raw epoch or a raw pair, or a new caller appears without growing this set.
class IncarnationPredicateTest {
    /// The P2 set of I-ID: site 4, every RU `decide` read.
    private static final Set<String> CALLERS = Set.of("RetirementUnit.java");
    private static final String DEFINITION = "Incarnations.java";
    /// The qualified call or its static import. Two unrelated private methods share the simple name at the pin (CTM's `sameIncarnation(NodeId,
    /// long generation)`, the reap ticket's generation; `KvBackupService.sameIncarnation(BackupHeader, BackupHeader)`), so the bare name is not
    /// the predicate.
    private static final Pattern CALL = Pattern.compile("\\bIncarnations\\.sameIncarnation\\(|^import static .*\\.Incarnations\\.sameIncarnation;");
    private static final Pattern EPOCH_EQUALITY = Pattern.compile("(epochOf\\((?:[^()]|\\([^()]*\\))*\\)|\\bepoch\\(\\))\\s*[!=]="
                                                                  + "|[!=]=\\s*[\\w.]*(epochOf\\(|\\bepoch\\(\\))");

    private static List<Path> roots() {
        var root = Tripwire.repositoryRoot();

        return List.of(root.resolve("aether/aether-deployment/src/main/java"), root.resolve("aether/node/src/main/java"));
    }

    private static boolean isCode(String line) {
        var trimmed = line.trim();

        return !(trimmed.startsWith("//") || trimmed.startsWith("*") || trimmed.startsWith("/*"));
    }

    private static List<Path> sources() throws IOException {
        var all = new ArrayList<Path>();

        for (var root : roots()) {
            SourceWalk.files(root)
                      .stream()
                      .filter(path -> path.toString()
                                          .endsWith(".java"))
                      .forEach(all::add);
        }

        return all;
    }

    private static Set<String> callers() throws IOException {
        var hits = new TreeSet<String>();

        for (var source : sources()) {
            var file = source.getFileName()
                             .toString();

            if (!file.equals(DEFINITION) && Files.readAllLines(source)
                                                 .stream()
                                                 .filter(IncarnationPredicateTest::isCode)
                                                 .anyMatch(line -> CALL.matcher(line)
                                                                       .find())) {
                hits.add(file);
            }
        }

        return hits;
    }

    private static List<String> epochEqualities() throws IOException {
        var hits = new ArrayList<String>();

        for (var source : sources()) {
            if (source.getFileName()
                      .toString()
                      .equals(DEFINITION)) {
                continue;
            }

            Files.readAllLines(source)
                 .stream()
                 .filter(IncarnationPredicateTest::isCode)
                 .filter(line -> EPOCH_EQUALITY.matcher(line)
                                               .find())
                 .forEach(line -> hits.add(source.getFileName() + ": " + line.trim()));
        }

        return hits;
    }

    @Test
    void sameIncarnation_isCalledOnlyFromTheLandedSitesOfIId() throws IOException {
        assertThat(sources()).as("precondition: the scan reaches RetirementUnit")
                             .anyMatch(path -> path.getFileName()
                                                   .toString()
                                                   .equals("RetirementUnit.java"));
        assertThat(callers()).as("the callers of sameIncarnation are I-ID's P2 set {4}")
                             .containsExactlyInAnyOrderElementsOf(CALLERS);
    }

    /// The predicate's own body is the one epoch equality allowed.
    @Test
    void noEpochEquality_remainsInDeploymentOrNodeMain() throws IOException {
        assertThat(epochEqualities()).as("every incarnation comparison goes through sameIncarnation")
                                     .isEmpty();
    }

    /// The scanner's own pin: it flags the shapes I-ID forbids and passes the two comparison-free readers left in fsm2.
    @Test
    void epochEqualityPattern_flagsRawComparisons_andPassesMaxAndAssignment() {
        assertThat(EPOCH_EQUALITY.matcher("               : epochOf(now.record) == epochOf(record)").find()).isTrue();
        assertThat(EPOCH_EQUALITY.matcher("return a.epoch() != b.epoch();").find()).isTrue();
        assertThat(EPOCH_EQUALITY.matcher("return x == Departures.epochOf(expected);").find()).isTrue();
        assertThat(EPOCH_EQUALITY.matcher("return Math.max(Departures.epochOf(expected), inFlightEpoch);").find()).isFalse();
        assertThat(EPOCH_EQUALITY.matcher("var e = Departures.epochOf(expected) + 1L;").find()).isFalse();
    }
}
