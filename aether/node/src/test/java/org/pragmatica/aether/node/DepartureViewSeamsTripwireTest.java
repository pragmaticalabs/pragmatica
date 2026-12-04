// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.pragmatica.testlogging.SourceWalk;

import static org.assertj.core.api.Assertions.assertThat;

/// #3413 P12b lane A tripwires: the four files that carry the push's view seam (r3:201-206, r3:212, r2:184-188 sites 4-8), as an
/// executable enumeration (the lane's file is `oss/internal/s57/facts-i3413-p12b1.md`, sections 1 and 4). Each pin counts the code
/// occurrences of one token in those four files, line comments removed: `DhtDeparturePush` (DDP), `DHTRebalancer` (DHR),
/// `DeparturePushRun` (DPR) and `DHTTopologyListener` (DTL).
///
/// The pair: the enabled pins assert today's seams (suppliers, the ping's drain set, the public departing getter); the `@Disabled` pin
/// beside them asserts the seams after P12b lane B (every seam takes a `DrainViewSource`, the listener's `inboundSenders` is the one
/// inbound predicate). Lane B enables it and deletes the enabled pins it replaces; `DrainSetReadersTripwireTest`'s `commandedDrainNodes`
/// pin changes with it (DDP 2 becomes 0). The scan covers two modules; a module that is not found fails loudly.
class DepartureViewSeamsTripwireTest {
    private static final String[] MODULES = {"aether/node", "integrations/dht"};
    private static final Set<String> SEAM_FILES = Set.of("DhtDeparturePush.java",
                                                         "DHTRebalancer.java",
                                                         "DeparturePushRun.java",
                                                         "DHTTopologyListener.java");

    /// The push's supplier seam: DHR takes the supplier (DHR:120), DPR holds and passes it (DPR:265, :313, :335).
    @Test
    void today_theRebalancerAndTheRunTakeASupplierOfNodeIds() {
        assertThat(seams("Supplier<Set<NodeId>>")).containsOnly(Map.entry("DHTRebalancer.java", 1), Map.entry("DeparturePushRun.java", 3));
        assertThat(seams("DrainViewSource")).as("lane B: the seams take a DrainViewSource; enable afterP12b_theSeamsTakeTheViewSource").isEmpty();
    }

    /// The push reads the ping's drain set (DDP:56, :124) and the listener's public getter (DDP:125, DTL:242).
    @Test
    void today_theDeparturePushReadsThePingsDrainSetAndTheListenersGetter() {
        assertThat(seams("commandedDrainNodes")).containsOnly(Map.entry("DhtDeparturePush.java", 2));
        assertThat(seams("isDeparting")).containsOnly(Map.entry("DhtDeparturePush.java", 1), Map.entry("DHTTopologyListener.java", 1));
        assertThat(seams("inboundSenders")).isEmpty();
    }

    /// The control: the scan reads real files, a name no file holds comes back empty, and a name the four files hold is found, so the
    /// "none" pins can fail.
    @Test
    void theScan_findsTheKnownFiles_andNothingForAnAbsentName() {
        assertThat(seams("leavingSet")).containsOnlyKeys("DeparturePushRun.java");
        assertThat(seams("noSuchViewSeamName")).isEmpty();
    }

    /// The real assertion for P12b lane B (r3:212; r2:184-188 sites 4-7): each seam is typed by the view source, the ping's drain set
    /// and the getter are gone from the push, and `inboundSenders` is named by the push and by the listener that declares it.
    @Disabled("P12b lane B: enable once DDP, DHR, DPR and DTL take a DrainViewSource and the ping's drain set is not read (r3:212)")
    @Test
    void afterP12b_theSeamsTakeTheViewSource() {
        assertThat(seams("DrainViewSource")).containsOnlyKeys("DhtDeparturePush.java",
                                                              "DHTRebalancer.java",
                                                              "DeparturePushRun.java",
                                                              "DHTTopologyListener.java");
        assertThat(seams("Supplier<Set<NodeId>>")).isEmpty();
        assertThat(seams("commandedDrainNodes")).isEmpty();
        assertThat(seams("isDeparting")).isEmpty();
        assertThat(seams("inboundSenders")).containsOnlyKeys("DhtDeparturePush.java", "DHTTopologyListener.java");
    }

    private static Map<String, Integer> seams(String token) {
        var counts = new TreeMap<String, Integer>();

        occurrences(token).forEach((file, count) -> {
            if (SEAM_FILES.contains(file)) {
                counts.put(file, count);
            }
        });

        return counts;
    }

    private static Map<String, Integer> occurrences(String token) {
        var pattern = Pattern.compile("(?<![A-Za-z0-9_])" + Pattern.quote(token) + "(?![A-Za-z0-9_])");
        var counts = new TreeMap<String, Integer>();

        for (var module : MODULES) {
            var sourceRoot = repositoryRoot().resolve(module).resolve("src/main/java");

            assertThat(sourceRoot).as("the scan must find " + module + ", or every 'none' pin passes").isDirectory();
            javaFiles(sourceRoot).forEach(file -> countIn(file, pattern, counts));
        }

        return counts;
    }

    private static void countIn(Path file, Pattern pattern, Map<String, Integer> counts) {
        var code = readFile(file).lines()
                                 .map(line -> line.replaceFirst("//.*$", ""))
                                 .collect(Collectors.joining("\n"));
        var matcher = pattern.matcher(code);
        var found = 0;

        while (matcher.find()) {
            found++;
        }

        if (found > 0) {
            counts.merge(file.getFileName().toString(), found, Integer::sum);
        }
    }

    private static List<Path> javaFiles(Path root) {
        try {
            return SourceWalk.files(root)
                             .stream()
                             .filter(path -> path.getFileName().toString().endsWith(".java"))
                             .toList();
        } catch (IOException e) {
            throw new AssertionError("Cannot walk " + root, e);
        }
    }

    private static String readFile(Path path) {
        try {
            return Files.readString(path);
        } catch (IOException e) {
            throw new AssertionError("Cannot read " + path, e);
        }
    }

    /// `aether/node/target/test-classes` up to the repository root.
    private static Path repositoryRoot() {
        try {
            var testClasses = Path.of(DepartureViewSeamsTripwireTest.class.getProtectionDomain()
                                                                         .getCodeSource()
                                                                         .getLocation()
                                                                         .toURI());

            return testClasses.getParent().getParent().getParent().getParent();
        } catch (URISyntaxException e) {
            throw new AssertionError("Cannot locate the repository root", e);
        }
    }
}
