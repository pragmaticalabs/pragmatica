// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.forge.simulator;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;

/// #4548: a rate above the int range was dropped and the old rate stayed, with nothing said.
class SimulatorConfigRateTest {
    @Test
    void simulatorConfig_rateAboveIntRange_failsNamingTheEntryPoint() {
        SimulatorConfig.simulatorConfig("{\"placeOrder\":{\"callsPerSecond\":99999999999}}", true)
                       .onSuccess(config -> fail("accepted: " + config.toJson()))
                       .onFailure(cause -> assertThat(cause.message()).contains("callsPerSecond of 'placeOrder' must be at most 2147483647")
                                                                      .doesNotContain("99999999999"));
    }

    @Test
    void simulatorConfig_rateInRange_isApplied() {
        SimulatorConfig.simulatorConfig("{\"placeOrder\":{\"callsPerSecond\":4321}}", true)
                       .onFailure(cause -> fail(cause.message()))
                       .onSuccess(config -> assertThat(config.entryPoints().get("placeOrder").callsPerSecond()).isEqualTo(4321));
    }

    /// The form that toJson() writes. The first rate was taken for a rate of an entry point named "entryPoints", and dropped.
    @Test
    void simulatorConfig_ratesInsideEntryPoints_areAllApplied() {
        SimulatorConfig.simulatorConfig("{\"entryPoints\":{\"placeOrder\":{\"callsPerSecond\":4321},\"getOrderStatus\":{\"callsPerSecond\":1234}}}", true)
                       .onFailure(cause -> fail(cause.message()))
                       .onSuccess(config -> assertThat(config.entryPoints().get("placeOrder").callsPerSecond()).isEqualTo(4321))
                       .onSuccess(config -> assertThat(config.entryPoints().get("getOrderStatus").callsPerSecond()).isEqualTo(1234));
    }
}
