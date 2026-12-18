// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.ember;

import org.junit.jupiter.api.TestInstance.Lifecycle;
import org.junit.jupiter.api.extension.AfterAllCallback;
import org.junit.jupiter.api.extension.AfterEachCallback;
import org.junit.jupiter.api.extension.BeforeEachCallback;
import org.junit.jupiter.api.extension.ExtensionContext;

/// Gives every test its own port back-off budget ([EmberTestPorts#EXHAUSTION_WAIT_MS]) and arms the probe for the test's
/// duration: [EmberTestPorts#freeBase] refuses to run unarmed. It releases every port claim the selections took (#4122, #4139)
/// when the test instance that owns the cluster ends, after that instance's own teardown has stopped the cluster: after each
/// test for a per-method instance, after the class for a `PER_CLASS` instance, whose one cluster spans every test of the
/// class and may stop and rebind its ports in a later test. Applied through [PortBudget].
public final class EmberPortBudgetReset implements BeforeEachCallback, AfterEachCallback, AfterAllCallback {
    @Override
    public void beforeEach(ExtensionContext context) {
        EmberTestPorts.resetBackoffBudget(EmberTestPorts.EXHAUSTION_WAIT_MS);
        EmberTestPorts.arm(true);
    }

    @Override
    public void afterEach(ExtensionContext context) {
        EmberTestPorts.arm(false);

        if (context.getTestInstanceLifecycle().orElse(Lifecycle.PER_METHOD) == Lifecycle.PER_METHOD) {
            EmberTestPorts.releaseClaims();
        }
    }

    @Override
    public void afterAll(ExtensionContext context) {
        EmberTestPorts.releaseClaims();
    }
}
