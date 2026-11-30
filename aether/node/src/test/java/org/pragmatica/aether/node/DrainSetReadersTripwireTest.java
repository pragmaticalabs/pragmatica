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
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.pragmatica.testlogging.SourceWalk;

import static org.assertj.core.api.Assertions.assertThat;

/// #3413 P10a tripwires: the readers of the drain set at the rc6 tip, as an executable enumeration (the lane's file is
/// `oss/internal/s56/facts-i3413-p10a.md`). Each pin counts, per main-source file, the code occurrences of one token with
/// line comments removed. A reader that appears or disappears turns the pin red, so P10b and P10c cannot change the readers
/// of the leader's drain set without the enumeration changing with them.
///
/// The pair: the enabled pins assert today's reader set; the `@Disabled` pin beside them asserts the set after P10c has
/// deleted the observer chain and the ping's `drainNodes` (r3:207-217), and P10c enables it and deletes the pins it replaces.
/// The scan covers the five modules that hold every reader; a module that is not found fails loudly, because a scan of
/// nothing passes every "none" pin.
class DrainSetReadersTripwireTest {
    private static final String[] MODULES = {"aether/node", "aether/aether-metrics", "aether/aether-deployment", "integrations/dht", "integrations/cluster"};

    /// Readers and holders of the ping's drain set on the receiving side: the getter the departure push reads, its
    /// default, its field and the write in the ping handler (CSC:272, :411, :789, :1032; DDP:56, :124).
    @Test
    void commandedDrainNodes_isReadByTheCollectorAndTheDeparturePushOnly() {
        assertThat(occurrences("commandedDrainNodes")).containsOnly(Map.entry("ClusterSyncCollector.java", 5),
                                                                    Map.entry("DhtDeparturePush.java", 2));
    }

    /// The alert chain's input: the collector's observer slot, its setter and the one wiring in `DrainAssembly`
    /// (CSC:265, :405, :790, :1017; DA:292, :298, :465-472).
    @Test
    void drainSetObserver_isFedByTheCollectorAndWiredByDrainAssemblyOnly() {
        assertThat(occurrences("setDrainSetObserver")).containsOnly(Map.entry("ClusterSyncCollector.java", 2),
                                                                     Map.entry("DrainAssembly.java", 1));
        assertThat(occurrences("drainSetObserver")).containsOnly(Map.entry("ClusterSyncCollector.java", 3),
                                                                 Map.entry("DrainAssembly.java", 3));
    }

    /// The wire field: the ping record (CSM:37, :53, :65, :77, :91) and the one receiving read (CSC:789-795). The sender
    /// reads the supplier, not the field, so `ClusterSyncContext` names no `drainNodes` in code.
    @Test
    void drainNodes_isCarriedByThePingRecordAndReadByTheCollectorOnly() {
        assertThat(occurrences("drainNodes")).containsOnly(Map.entry("ClusterSyncCollector.java", 4),
                                                           Map.entry("ClusterSyncMessage.java", 6));
    }

    /// The leader-local registry's read side: the stamp (CSX:481), the scheduler wiring (CSA:211), the observer tick (DA:305), the sink's
    /// pending and in-flight reads (FDS). #3413 P11a B3: the drain port's pending read left this set, it reads the committed ledger's open
    /// entries (`DrainLedgerWriter#queuedTargets`) and no longer the registry. `DeparturePushRun.drainTargets` is a
    /// different, private method of the DHT that shares the name; it is counted here so the pin names it.
    @Test
    void drainTargets_isReadByTheStampTheSinkAndTheWiringOnly() {
        assertThat(occurrences("drainTargets")).containsOnly(Map.entry("ClusterSyncAssembly.java", 1),
                                                             Map.entry("ClusterSyncContext.java", 7),
                                                             Map.entry("DeparturePushRun.java", 6),
                                                             Map.entry("DrainAssembly.java", 1),
                                                             Map.entry("DrainCommandRegistry.java", 1),
                                                             Map.entry("FencedDrainSink.java", 9));
    }

    /// Every main-source file that names the registry type: its owner, the ledger writer (the registry's only writer, #3413 P11a B3+B6;
    /// `DrainRegistrySingleWriterScanTest` pins the calls) and the three assembly units that thread it (CSA, DA, MA). The topology
    /// manager's drain adapter no longer names it: it writes the ledger through the writer. The writer names it 8 times in code (import,
    /// record component, factory parameter, `mirrorAs`, two `requesterOf` return types, the two `Requester` constants of G37's projection);
    /// the pin read 6 and was stale from G37 (f0a78a8e97) on: the count is 8 at 22368d2e42 too, so G39 did not move it.
    @Test
    void drainCommandRegistry_isNamedByItsOwnerTheLedgerWriterAndTheAssemblyUnitsOnly() {
        assertThat(occurrences("DrainCommandRegistry")).containsOnly(Map.entry("ClusterSyncAssembly.java", 3),
                                                                     Map.entry("DrainAssembly.java", 2),
                                                                     Map.entry("DrainCommandRegistry.java", 4),
                                                                     Map.entry("DrainLedgerWriter.java", 8),
                                                                     Map.entry("MembershipAssembly.java", 2));
    }

    /// The control: the scan reads real files and a name no file holds comes back empty, so the "none" pin below can fail.
    @Test
    void theScan_findsTheKnownFile_andNothingForAnAbsentName() {
        assertThat(occurrences("commandedDrainNodes")).containsKey("ClusterSyncCollector.java");
        assertThat(occurrences("noSuchDrainReaderName")).isEmpty();
    }

    /// The real assertion for P10c: the observer chain, the getter and the ping's field are gone, and the view is read from
    /// the holder (r3:207-217). Enable it in P10c and delete the three enabled pins above that it replaces.
    @Disabled("P10c: enable once the observer chain, commandedDrainNodes and ClusterSyncPing.drainNodes are deleted")
    @Test
    void afterP10c_noReaderOfTheDeletedChainRemains() {
        assertThat(occurrences("commandedDrainNodes")).isEmpty();
        assertThat(occurrences("setDrainSetObserver")).isEmpty();
        assertThat(occurrences("drainSetObserver")).isEmpty();
        assertThat(occurrences("drainNodes")).isEmpty();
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
            var testClasses = Path.of(DrainSetReadersTripwireTest.class.getProtectionDomain()
                                                                       .getCodeSource()
                                                                       .getLocation()
                                                                       .toURI());

            return testClasses.getParent().getParent().getParent().getParent();
        } catch (URISyntaxException e) {
            throw new AssertionError("Cannot locate the repository root", e);
        }
    }
}
