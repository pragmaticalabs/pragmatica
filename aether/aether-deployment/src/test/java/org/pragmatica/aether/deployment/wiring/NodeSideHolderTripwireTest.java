// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.wiring;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;
import org.pragmatica.testlogging.SourceWalk;

import static org.assertj.core.api.Assertions.assertThat;


/// Lane L7a, beside `MembershipStepUnarmedTripwireTest`: the node's committed record state lives in one place, and the
/// only production reader is the NodeReady sender (lane L7c).
class NodeSideHolderTripwireTest {
    /// A field or local holding a `NodeSide` in an `AtomicReference`, simple or qualified.
    private static final Pattern ATOMIC_NODE_SIDE = Pattern.compile("AtomicReference\\s*<\\s*(?:[\\w$]+\\s*\\.\\s*)*NodeSide\\s*>");

    /// The holder, the monitor that steps and reads it (lane L7h: constructed only by the wiring, MSUT
    /// `productionSources_constructTheQuorumServingMonitorOnlyInTheWiring`), the core's wiring site (the route that writes it and
    /// the wiring that constructs it and the monitor over it), and its second reader, the NodeReady sender (lane L7c, C-L5A-1).
    private static final Set<String> HOLDER_AND_WIRING = Set.of("NodeSideHolder.java",
                                                               "QuorumServingMonitor.java",
                                                               "Fsm2Routes.java",
                                                               "DeploymentWiring.java",
                                                               "NodeReadySender.java");

    /// The enforcer pattern sees every spelling of the type argument: the three forms below were once missed.
    @Test
    void atomicNodeSidePattern_matchesQualifiedSpacedAndSimpleForms() {
        var forms = List.of("AtomicReference<org.pragmatica.aether.deployment.membership.committed.NodeRecordApplier.NodeSide>",
                            "AtomicReference<committed.NodeRecordApplier.NodeSide>",
                            "AtomicReference <NodeSide>",
                            "AtomicReference<NodeSide>",
                            "AtomicReference<NodeRecordApplier.NodeSide>",
                            "java.util.concurrent.atomic.AtomicReference<NodeSide>");

        assertThat(forms).allSatisfy(form -> assertThat(ATOMIC_NODE_SIDE.matcher(form).find()).as(form).isTrue());
    }

    /// ENFORCER of OneNodeSidePerNode: the holder is the only production class holding an `AtomicReference<NodeSide>`. When
    /// it fails, a second mutable copy of the node side exists, and a step on one copy is invisible to the other (a
    /// monitor on its own copy keeps serving after the holder applied DEPARTED).
    @Test
    void productionSources_holdAnAtomicNodeSide_onlyInTheHolder() {
        assertThat(productionFiles(code -> ATOMIC_NODE_SIDE.matcher(code).find())).as("one mutable NodeSide per node")
                  .containsExactly("NodeSideHolder.java");
    }

    /// ENABLED tripwire: no production file outside the holder, the monitor, the wiring site and the NodeReady sender names the
    /// holder. Its production readers are the monitor (`QuorumServingMonitor`, lane L7h) and the NodeReady sender (lane L7c). When
    /// it fails, another production reader consumes the holder's side: add it to the set with the lane that owns it.
    @Test
    void productionSources_readNoNodeSideHolder() {
        assertThat(productionFiles(code -> code.toLowerCase().contains("nodesideholder"))).as("a new NodeSideHolder reader: name it and its lane")
                  .isSubsetOf(HOLDER_AND_WIRING);
    }

    /// The scan is live: it finds the holder and its wiring site, so a subset of an empty result is not a scan of nothing.
    @Test
    void productionScan_findsTheHolderAndItsWiringSite() {
        assertThat(productionFiles(code -> code.toLowerCase().contains("nodesideholder"))).containsExactlyInAnyOrderElementsOf(HOLDER_AND_WIRING);
        assertThat(productionFiles(code -> code.contains("AtomicReference<"))).as("the scan reads code with atomic references")
                  .hasSizeGreaterThan(10);
    }

    private static List<String> productionFiles(Predicate<String> naming) {
        try {
            return SourceWalk.files(repoRoot())
                             .stream()
                             .filter(NodeSideHolderTripwireTest::isMainSource)
                             .filter(path -> naming.test(code(path)))
                             .map(path -> path.getFileName().toString())
                             .sorted()
                             .toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static Path repoRoot() {
        var dir = Path.of("").toAbsolutePath();

        while (dir != null && !(Files.isDirectory(dir.resolve("aether")) && Files.isDirectory(dir.resolve("integrations")))) {
            dir = dir.getParent();
        }

        return dir;
    }

    private static boolean isMainSource(Path path) {
        return path.toString().endsWith(".java")
               && path.toString().contains("/src/main/java/")
               && !path.toString().contains("/target/");
    }

    /// The source without its comment lines, so a javadoc mention is not a holder or a reader.
    private static String code(Path path) {
        try {
            return Files.readAllLines(path)
                        .stream()
                        .filter(line -> !line.stripLeading().startsWith("//"))
                        .reduce("", (all, line) -> all + line + "\n");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
