// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.cluster.state.kvstore;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.pragmatica.cluster.state.kvstore.BareDropFixtureSupport;

/// One TAGGED test, in the allowed package, applies a bare Put of a marked key.
/// Run only by FencedWriteOnlyDropWitnessTest's nested launcher, never by surefire: the class name matches none of its includes.
class TaggedDropFixture {
    @Test
    @Tag("fenced-write-only-drop")
    void aTaggedBareMarkedPutIsApplied() {
        BareDropFixtureSupport.applyABareMarkedPut();
    }
}
