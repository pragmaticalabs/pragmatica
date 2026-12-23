// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.config;

import org.apache.logging.log4j.Level;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.pragmatica.testlogging.LogCapture;

import static org.assertj.core.api.Assertions.assertThat;

/// v1617 on #1725 — `[storage.streams]` only carries `wal_path` and `memory_max_bytes` (#4381); other keys there have no
/// effect. They were dropped silently, so an operator setting `disk_path` there believed it applied. The loader now
/// WARNs, naming them. Mutation that reddens it: drop the `warnIgnoredStreamsKeys` call.
class ConfigLoaderStreamsSectionTest {
    private LogCapture capture;

    @BeforeEach
    void setUp() {
        capture = LogCapture.capture(ConfigLoader.class, Level.WARN, false);
    }

    @AfterEach
    void tearDown() {
        capture.close();
    }

    @Test
    void streamsSectionWithOtherKeys_warnsNamingTheIgnoredKeys() {
        ConfigLoader.loadFromString("""
            [storage.streams]
            wal_path = "/tmp/wal"
            disk_path = "/tmp/streams"
            encrypted = true
            """);

        assertThat(capture.messages(Level.WARN)).as("the keys that have no effect are named")
                                                .anyMatch(message -> message.contains("[disk_path, encrypted]"));
    }

    /// CONTROL — wal_path alone, and other storage sections, produce no such WARN.
    @Test
    void walPathAlone_andOtherSections_doNotWarn() {
        ConfigLoader.loadFromString("""
            [storage.streams]
            wal_path = "/tmp/wal"

            [storage.vault]
            disk_path = "/tmp/vault"
            """);

        assertThat(capture.messages(Level.WARN)).noneMatch(message -> message.contains("[storage.streams]"));
    }

    /// #4381: the size of the streams memory tier takes effect, so writing it is not a no-op worth a warning.
    @Test
    void memoryMaxBytes_isCarried_andDoesNotWarn() {
        var written = memoryMaxBytes("""
            [storage.streams]
            memory_max_bytes = 67108864
            """);

        assertThat(written).isEqualTo(64L * 1024 * 1024);
        assertThat(capture.messages(Level.WARN)).noneMatch(message -> message.contains("[storage.streams]"));
    }

    /// An unset key must read as "derive from the heap" (0), never as the 256 MiB every other instance defaults to:
    /// the node could not tell that default from a written value and would take it from the heap. A section that only
    /// carries the shared tier leaves the key unset too.
    @Test
    void memoryMaxBytesUnset_readsAsDerive_notAsTheOtherInstancesDefault() {
        assertThat(memoryMaxBytes("[storage.streams]\nwal_path = \"/tmp/wal\"\n")).isZero();
        assertThat(memoryMaxBytes("[storage.streams.shared]\nkind = \"dht\"\n")).isZero();
        assertThat(ConfigLoader.loadFromString("[storage.vault]\ndisk_path = \"/tmp/vault\"\n").unwrap()
                               .storage().get("vault").memoryMaxBytes()).as("CONTROL: another instance keeps its default")
                                                                        .isEqualTo(256L * 1024 * 1024);
    }

    /// Below two of the largest sealed blocks (8 MiB each) the tier could not hold the block being read and the next one.
    @Test
    void memoryMaxBytesBelowTwoBlocks_isRefusedNamingTheKey() {
        for (var bad : new String[]{"16777215", "0", "-1", "\"many\""}) {
            var refusal = ConfigLoader.loadFromString("[storage.streams]\nmemory_max_bytes = " + bad + "\n")
                                      .fold(cause -> cause.message(), _ -> "accepted");

            assertThat(refusal).as("memory_max_bytes = %s", bad).contains("[storage.streams] memory_max_bytes");
        }

        assertThat(memoryMaxBytes("[storage.streams]\nmemory_max_bytes = 16777216\n")).as("the limit itself is accepted")
                                                                                       .isEqualTo(16L * 1024 * 1024);
    }

    /// Unset: one eighth of the heap, at least 32 and at most 128 MiB. Written: exactly that, whatever the heap.
    @Test
    void effectiveStreamsMemoryMaxBytes_derivesFromTheHeap_onlyWhenUnset() {
        assertThat(effectiveMib(0, 128)).as("the floor").isEqualTo(32);
        assertThat(effectiveMib(0, 512)).as("one eighth").isEqualTo(64);
        assertThat(effectiveMib(0, 4096)).as("the ceiling").isEqualTo(128);
        assertThat(effectiveMib(200, 4096)).as("a written value").isEqualTo(200);
    }

    private static long effectiveMib(long configuredMib, long heapMib) {
        return StorageConfig.effectiveStreamsMemoryMaxBytes(configuredMib << 20, heapMib << 20) >> 20;
    }

    private static long memoryMaxBytes(String toml) {
        return ConfigLoader.loadFromString(toml).unwrap().storage().get("streams").memoryMaxBytes();
    }
}
