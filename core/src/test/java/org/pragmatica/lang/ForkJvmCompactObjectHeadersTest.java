/*
 *  Copyright (c) 2025-2026 Sergiy Yevtushenko.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 *
 */
package org.pragmatica.lang;

import java.lang.management.ManagementFactory;

import com.sun.management.HotSpotDiagnosticMXBean;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// The test fork JVM runs with compact object headers (JEP 519): the root pom's `vthread.argLine` carries
/// `-XX:+UseCompactObjectHeaders`, so every surefire/failsafe fork has it. The VM option is read from the running
/// VM, not from the argument list alone, so a flag the VM did not honour cannot pass.
class ForkJvmCompactObjectHeadersTest {
    @Test
    void forkJvm_runsWithCompactObjectHeaders() {
        var diagnostics = ManagementFactory.getPlatformMXBean(HotSpotDiagnosticMXBean.class);

        assertThat(ManagementFactory.getRuntimeMXBean().getInputArguments())
            .as("the fork's command line carries the flag from the surefire argLine")
            .contains("-XX:+UseCompactObjectHeaders");
        assertThat(diagnostics.getVMOption("UseCompactObjectHeaders").getValue())
            .as("the running VM has compact object headers on")
            .isEqualTo("true");
    }
}
