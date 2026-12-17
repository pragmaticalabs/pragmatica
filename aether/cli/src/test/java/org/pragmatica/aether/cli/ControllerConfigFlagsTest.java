// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.cli;

import java.util.List;

import org.junit.jupiter.api.Test;

import picocli.CommandLine;

import static org.assertj.core.api.Assertions.assertThat;

/// #4056 (C-4056-2): the four fields the control loop never read (`cpuScaleUpThreshold`, `cpuScaleDownThreshold`,
/// `callRateScaleUpThreshold`, `evaluationIntervalMs`) are refused by the route, so the flags that sent them are gone from
/// `aether controller config`.
class ControllerConfigFlagsTest {
    private static final List<String> RETIRED_FLAGS = List.of("--cpu-up", "--cpu-down", "--call-rate", "--interval");

    @Test
    void controllerConfig_hasNoFlagForAnUnreadField() {
        var spec = new CommandLine(new AetherCli.ControllerCommand.ConfigCommand()).getCommandSpec();

        assertThat(RETIRED_FLAGS.stream()
                                .filter(flag -> spec.findOption(flag) != null)).as("flags that send a field the control loop does not read")
                                                                              .isEmpty();
    }
}
