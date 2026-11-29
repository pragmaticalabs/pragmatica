// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Pattern;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// T6 (#3413): one representation of the activation. Over `ClusterTopologyManagerRecord` there is no `AtomicBoolean active`, no
/// `activationEpoch`, and so no read of the activation outside `tenure.current()` / `tenure.holds(..)`: the activation can only be read through
/// the tenure, because there is nothing else to read.
///
/// A tripwire pair. [#today_theTwoFieldsExistAndTheReadsAreTheEnumeratedOnes] pins the base (the counts of facts-i3413-t1a.md, taken at
/// 884dd5af60); [#theActivationIsReadOnlyThroughTheTenure] is the real assertion, enabled by lane 1 part B. When the migration lands, the first
/// goes red (the fields are gone): delete it and enable the second.
///
/// The scan reads source text, so what it counts is what a reader of the file sees: `//` comment lines are not code, and the real assertion
/// reads them too (a doc that names `active.get()` is a stale doc after the migration).
class CtmTenureSingleReadScanTest {
    private static final Path CTMR = Path.of("src/main/java/org/pragmatica/aether/deployment/cluster/ClusterTopologyManagerRecord.java");

    private static final Pattern ACTIVE_READ = Pattern.compile("\\bactive\\.get\\(\\)");
    private static final Pattern EPOCH_READ = Pattern.compile("\\bactivationEpoch\\.get\\(\\)");
    private static final Pattern ACTIVE_METHOD_REF = Pattern.compile("\\bactive::get\\b");
    private static final Pattern ACTIVE_WRITE = Pattern.compile("\\bactive\\.compareAndSet\\(");
    private static final Pattern EPOCH_WRITE = Pattern.compile("\\bactivationEpoch\\.incrementAndGet\\(");
    private static final Pattern ACTIVE_FIELD = Pattern.compile("AtomicBoolean active\\b");
    private static final Pattern EPOCH_FIELD = Pattern.compile("AtomicLong activationEpoch\\b");
    private static final Pattern ANY_EPOCH = Pattern.compile("\\bactivationEpoch\\b");
    /// Anything that reads or writes the activation through a representation other than the tenure.
    private static final Pattern OTHER_REPRESENTATION = Pattern.compile(ACTIVE_READ.pattern() + "|"
                                                                        + ACTIVE_METHOD_REF.pattern() + "|"
                                                                        + ACTIVE_WRITE.pattern() + "|"
                                                                        + ACTIVE_FIELD.pattern() + "|"
                                                                        + ANY_EPOCH.pattern());

    private String source;

    @BeforeEach
    void readSource() throws IOException {
        source = Files.readString(CTMR);
    }

    @Test
    void today_theTwoFieldsExistAndTheReadsAreTheEnumeratedOnes() {
        assertThat(count(source, ACTIVE_FIELD, true)).as("component `AtomicBoolean active`").isEqualTo(1);
        assertThat(count(source, EPOCH_FIELD, true)).as("component `AtomicLong activationEpoch`").isEqualTo(1);
        assertThat(count(source, ACTIVE_READ, true)).as("code lines reading `active.get()` (facts-i3413-t1a.md)").isEqualTo(34);
        assertThat(count(source, EPOCH_READ, true)).as("code lines reading `activationEpoch.get()`").isEqualTo(31);
        assertThat(countBoth(source, ACTIVE_READ, EPOCH_READ)).as("two-field reads on one line (the 15th fence spans 4281-4282)")
                                                              .isEqualTo(14);
        assertThat(count(source, ACTIVE_METHOD_REF, true)).as("`writer.whileActive(active::get)`").isEqualTo(1);
        assertThat(count(source, ACTIVE_WRITE, true)).as("`active.compareAndSet` in activate and deactivate").isEqualTo(2);
        assertThat(count(source, EPOCH_WRITE, true)).as("`activationEpoch.incrementAndGet` in activate").isEqualTo(1);
    }

    @Disabled("enable in lane 1 part B: CTMR migration")
    @Test
    void theActivationIsReadOnlyThroughTheTenure() {
        assertThat(count(source, OTHER_REPRESENTATION, false))
            .as("no `AtomicBoolean active`, no `activationEpoch`, no `active.get()` / `active::get` / `active.compareAndSet` in code or "
                + "docs of ClusterTopologyManagerRecord: the activation is read by `tenure.current()` or `tenure.holds(..)` only")
            .isZero();
    }

    @Test
    void scan_seesTheTwoFieldShapeAndSkipsCommentLines() {
        var twoFields = "        if (active.get() && activationEpoch.get() == epoch) {\n";
        var comment = "    /// the `active.get()` guard reads activationEpoch.get() once\n";

        assertThat(count(twoFields, ACTIVE_READ, true)).as("positive control: the pin's fence shape").isEqualTo(1);
        assertThat(countBoth(twoFields, ACTIVE_READ, EPOCH_READ)).isEqualTo(1);
        assertThat(count(twoFields, OTHER_REPRESENTATION, false)).isEqualTo(1);
        assertThat(count(comment, ACTIVE_READ, true)).as("a comment line is not code").isZero();
        assertThat(count(comment, ACTIVE_READ, false)).as("the real assertion reads comments too").isEqualTo(1);
        assertThat(count("        return tenure.holds(e) && inactive.get();\n", OTHER_REPRESENTATION, false))
            .as("negative control: a tenure read and a name that merely ends in `active`").isZero();
    }

    private static long count(String text, Pattern pattern, boolean codeOnly) {
        return text.lines()
                   .filter(line -> !codeOnly || !line.stripLeading().startsWith("//"))
                   .filter(line -> pattern.matcher(line).find())
                   .count();
    }

    private static long countBoth(String text, Pattern first, Pattern second) {
        return text.lines()
                   .filter(line -> !line.stripLeading().startsWith("//"))
                   .filter(line -> first.matcher(line).find() && second.matcher(line).find())
                   .count();
    }
}
