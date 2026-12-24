// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.ember.ports;

import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;


/// [EmberPortAllocator#tryClaim] (#4121, #4122, #4139): a port set is held from the claim until its `close()`, all or none,
/// against every claimant of the same lock directory. The ports are never bound, so the tests need no free port.
class EmberPortAllocatorTryClaimTest {
    private static final List<Integer> PORTS = List.of(41_001, 41_002, 41_103);

    @TempDir
    Path lockDir;

    private EmberPortAllocator allocator() {
        return EmberPortAllocator.emberPortAllocator().lockDir(lockDir);
    }

    @Test
    void tryClaim_aHeldPort_isRefusedUntilTheHolderCloses() {
        var allocator = allocator();
        var first = allocator.tryClaim(PORTS).unwrap().unwrap();

        assertThat(allocator.tryClaim(PORTS).unwrap().isEmpty()).as("the same set while held").isTrue();
        assertThat(allocator.tryClaim(List.of(41_103)).unwrap().isEmpty()).as("one port of it while held").isTrue();

        first.close();
        first.close();
        var again = allocator.tryClaim(PORTS).unwrap();

        assertThat(again.isPresent()).as("control: released, the set is claimable again (a repeated close harms nothing)").isTrue();
        again.unwrap().close();
    }

    @Test
    void tryClaim_anOverlappingSet_takesNothing_andLeavesTheFreePortsClaimable() {
        var allocator = allocator();
        var holder = allocator.tryClaim(List.of(41_103)).unwrap().unwrap();

        assertThat(allocator.tryClaim(PORTS).unwrap().isEmpty()).as("the overlapping set is refused").isTrue();

        var rest = allocator.tryClaim(List.of(41_001, 41_002));

        assertThat(rest.unwrap().isPresent()).as("all or none: the refused attempt kept no port of its own").isTrue();
        rest.unwrap().unwrap().close();
        holder.close();
    }

    @Test
    void tryClaim_anotherAllocatorOfTheSameLockDirectory_isRefused() {
        var holder = allocator().tryClaim(PORTS).unwrap().unwrap();

        assertThat(allocator().tryClaim(PORTS).unwrap().isEmpty()).as("a second allocator copy over the same directory").isTrue();
        holder.close();
    }
}
