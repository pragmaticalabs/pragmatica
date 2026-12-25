// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.forge;

import java.nio.channels.FileLock;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;


/// [ForgePortsRelease] on a plain object, no cluster started. The block field is declared on a superclass, as it is for
/// the forge tests that share a base class.
class ForgePortsReleaseTest {
    static class HoldingBase {
        final ForgePorts ports = ForgePorts.forgePorts();
    }

    static final class Inheriting extends HoldingBase {}

    @Test
    void release_closesBlockClaim_heldInInheritedField() {
        var instance = new Inheriting();
        var locks = instance.ports.claim().locks();

        assertThat(locks).isNotEmpty().allMatch(FileLock::isValid);
        ForgePortsRelease.release(instance);
        assertThat(locks).noneMatch(FileLock::isValid);
    }
}
