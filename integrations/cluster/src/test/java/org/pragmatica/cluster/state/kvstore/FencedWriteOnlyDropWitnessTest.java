// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.cluster.state.kvstore;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.platform.launcher.core.LauncherConfig;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;
import org.junit.platform.launcher.core.LauncherFactory;
import org.pragmatica.cluster.state.kvstore.witnessfixture.TaggedDropOutsidePackageFixture;
import org.pragmatica.witness.TestPlanWitness;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.platform.engine.discovery.DiscoverySelectors.selectClass;

/// #3885 M1, Fwitness: the harness check that keeps a marked key's one write path honest. `TestPlanWitness` reads the process-wide
/// `KVStore.processFencedWriteOnlyDrops()` around each test and writes `<plan>.fenced-write-only-drop` (the module gate fails the build on any
/// file left there). Each test runs a nested launcher over one fixture, with the witness rooted at a scratch directory and listener
/// auto-registration off, so the real fork's own witness is untouched.
///
/// The counter is the REAL one, read by the real reflective path: renaming `KVStore` or `processFencedWriteOnlyDrops` makes the listener read 0
/// and the untagged test red (the rename pin). This class is tagged: the nested drops move the fork's process counter, and the real witness lets a
/// tagged test in this package drop.
///
/// Mutants: M14 (delete the drop check from `TestPlanWitness`) reds `anUntaggedDrop_leavesADropWitness`; M15 (the drop no longer increments the
/// process counter) reds the same test and `KVStoreFencedWriteTest`'s Fbare.
@Tag("fenced-write-only-drop")
class FencedWriteOnlyDropWitnessTest {
    private static final String DROP_SUFFIX = ".fenced-write-only-drop";
    /// The tripwires below assert what `TestPlanWitness` does until #3885 M1d: it writes no drop witness. Each fails, with this message, the
    /// day the drop check lands, and its `@Disabled` twin is then enabled.
    private static final String TODAY = "TestPlanWitness has no drop check today: enable the @Disabled real assertions in #3885 M1d, when TestPlanWitness gains the drop check";

    private static List<Path> witnessesLeftBy(Class<?> fixture, Path module) throws Exception {
        var config = LauncherConfig.builder()
                                   .enableTestExecutionListenerAutoRegistration(false)
                                   .build();
        var request = LauncherDiscoveryRequestBuilder.request()
                                                     .selectors(selectClass(fixture))
                                                     .build();

        LauncherFactory.create(config).execute(request, TestPlanWitness.rootedAt(module));

        return dropWitnessesIn(module.resolve("target/test-plan-witness"));
    }

    private static List<Path> dropWitnessesIn(Path witnessDir) throws Exception {
        if (!Files.isDirectory(witnessDir)) {
            return List.of();
        }

        try (Stream<Path> files = Files.list(witnessDir)) {
            return files.filter(file -> file.getFileName().toString().endsWith(DROP_SUFFIX)).toList();
        }
    }

    @Test
    @Disabled("#3885 M1d: enable when TestPlanWitness gains the drop check; the tripwire today_anUntaggedDrop_leavesNoWitness asserts the current behaviour")
    void anUntaggedDrop_leavesADropWitness(@TempDir Path module) throws Exception {
        var witnesses = witnessesLeftBy(UntaggedDropFixture.class, module);

        assertThat(witnesses).hasSize(1);
        assertThat(Files.readAllLines(witnesses.getFirst())).as("the witness names the fixture's test id")
                                                            .anyMatch(line -> line.contains(UntaggedDropFixture.class.getName())
                                                                              && line.contains("anUntaggedBareMarkedPutIsApplied"));
    }

    @Test
    void aTaggedDropInThisPackage_leavesNoWitness(@TempDir Path module) throws Exception {
        assertThat(witnessesLeftBy(TaggedDropFixture.class, module)).isEmpty();
    }

    @Test
    @Disabled("#3885 M1d: enable when TestPlanWitness gains the drop check; the tripwire today_aTaggedDropOutsideThisPackage_leavesNoWitness asserts the current behaviour")
    void aTaggedDropOutsideThisPackage_leavesAWitness(@TempDir Path module) throws Exception {
        assertThat(witnessesLeftBy(TaggedDropOutsidePackageFixture.class, module)).as("the package check is exact: a subpackage is outside")
                                                                                              .hasSize(1);
    }

    @Test
    @Disabled("#3885 M1d: enable when TestPlanWitness gains the drop check; the tripwire today_aDropOutsideAnyTest_leavesNoWitness asserts the current behaviour")
    void aDropOutsideAnyTest_leavesAWitness(@TempDir Path module) throws Exception {
        assertThat(witnessesLeftBy(DropOutsideAnyTestFixture.class, module)).as("a drop in class setup is attributed to the plan").hasSize(1);
    }

    @Test
    void noDrop_leavesNoWitness(@TempDir Path module) throws Exception {
        assertThat(witnessesLeftBy(NoDropFixture.class, module)).isEmpty();
    }

    @Test
    void today_anUntaggedDrop_leavesNoWitness(@TempDir Path module) throws Exception {
        assertThat(witnessesLeftBy(UntaggedDropFixture.class, module)).as(TODAY).isEmpty();
    }

    @Test
    void today_aTaggedDropOutsideThisPackage_leavesNoWitness(@TempDir Path module) throws Exception {
        assertThat(witnessesLeftBy(TaggedDropOutsidePackageFixture.class, module)).as(TODAY).isEmpty();
    }

    @Test
    void today_aDropOutsideAnyTest_leavesNoWitness(@TempDir Path module) throws Exception {
        assertThat(witnessesLeftBy(DropOutsideAnyTestFixture.class, module)).as(TODAY).isEmpty();
    }
}
