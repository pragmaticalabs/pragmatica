// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.ember;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.assertj.core.api.Assertions.assertThat;


/// #4121, #4122, #4139: a port block is held from the moment it is selected until the test that selected it ends, so two
/// allocators never pick the same block, whether they are two threads of one JVM or two JVMs of one host (CI runs a
/// module-parallel reactor, and temper tickets share a host's ports).
///
/// The window is made deterministic, not raced: allocator A has SELECTED a base and bound nothing (a cluster that has not
/// started yet, or one that stopped and has not restarted, as in #4122), and only then does allocator B select. Before the
/// fix A held nothing, so B got the same base.
@PortBudget
class EmberTestPortsConcurrentAllocatorsTest {
    private Process child;

    @AfterEach
    void endChild() throws Exception {
        if (child != null) {
            child.getOutputStream().close();
            child.waitFor(30, TimeUnit.SECONDS);
        }
    }

    @Test
    @Timeout(120)
    void freeBase_twoAllocatorsInOneJvm_neverSelectTheSameBlock() throws Exception {
        var aSelected = new CountDownLatch(1);
        var bMayStart = new CountDownLatch(1);
        var a = CompletableFuture.supplyAsync(() -> {
            var base = EmberTestPorts.freeBase(StreamTripwireSupport.PORTS);

            aSelected.countDown();
            await(bMayStart);
            return base;
        });

        assertThat(aSelected.await(60, TimeUnit.SECONDS)).as("control: allocator A selected").isTrue();

        var b = CompletableFuture.supplyAsync(() -> EmberTestPorts.freeBase(StreamTripwireSupport.PORTS));
        var bBase = b.get(100, TimeUnit.SECONDS);

        bMayStart.countDown();
        assertThat(bBase).as("allocator B selected while A's block was selected and unbound")
                         .isNotEqualTo(a.get(10, TimeUnit.SECONDS));
    }

    @Test
    @Timeout(180)
    void freeBase_anotherJvmHoldingASelectedBlock_isNeverGivenTheSameBlock() throws Exception {
        var childBase = startChildAndReadItsBase();
        var mine = EmberTestPorts.freeBase(StreamTripwireSupport.PORTS);

        assertThat(mine).as("this JVM selected while the other JVM's block was selected and unbound").isNotEqualTo(childBase);
    }

    private int startChildAndReadItsBase() throws IOException {
        var java = System.getProperty("java.home") + File.separator + "bin" + File.separator + "java";

        child = new ProcessBuilder(java,
                                   "-cp",
                                   System.getProperty("java.class.path"),
                                   EmberPortPickChild.class.getName()).redirectError(ProcessBuilder.Redirect.INHERIT)
                                                                      .start();

        var reader = new BufferedReader(new InputStreamReader(child.getInputStream(), StandardCharsets.UTF_8));
        var line = reader.readLine();

        assertThat(line).as("control: the other JVM printed the base it selected").isNotNull();
        return Integer.parseInt(line.trim());
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(120, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError("interrupted", e);
        }
    }
}
