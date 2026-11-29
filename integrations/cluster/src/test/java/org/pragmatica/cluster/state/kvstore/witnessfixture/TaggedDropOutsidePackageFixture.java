// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.cluster.state.kvstore.witnessfixture;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.pragmatica.cluster.state.kvstore.BareDropFixtureSupport;

/// One TAGGED test, in a SUBPACKAGE (the package check is exact), applies a bare Put of a marked key.
/// Run only by FencedWriteOnlyDropWitnessTest's nested launcher, never by surefire: the class name matches none of its includes.
/// Public: the witness test, in another package, names it.
public class TaggedDropOutsidePackageFixture {
    @Test
    @Tag("fenced-write-only-drop")
    void aTaggedBareMarkedPutIsApplied() {
        BareDropFixtureSupport.applyABareMarkedPut();
    }
}
