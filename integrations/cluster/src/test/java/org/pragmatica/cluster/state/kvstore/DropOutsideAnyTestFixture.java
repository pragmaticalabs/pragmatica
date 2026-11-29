// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.cluster.state.kvstore;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.pragmatica.cluster.state.kvstore.BareDropFixtureSupport;

/// The drop happens in class setup, outside any test.
/// Run only by FencedWriteOnlyDropWitnessTest's nested launcher, never by surefire: the class name matches none of its includes.
class DropOutsideAnyTestFixture {
    @BeforeAll
    static void aBareMarkedPutIsAppliedInClassSetup() {
        BareDropFixtureSupport.applyABareMarkedPut();
    }

    @Test
    void nothingIsAppliedInTheTest() {}
}
