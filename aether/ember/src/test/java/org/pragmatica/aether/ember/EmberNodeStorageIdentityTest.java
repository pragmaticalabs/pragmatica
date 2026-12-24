// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.ember;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.pragmatica.aether.node.AetherNode;
import org.pragmatica.aether.node.storage.StorageIdentityLock;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.io.TimeSpan;

import static org.assertj.core.api.Assertions.assertThat;

/// #3923: the nodes of one embedded cluster share a process, and a stream volume has one holder. Each node of a cluster over a data
/// directory therefore needs a volume of its own: with a shared one only the first node would get a storage id, and the others would
/// keep no stream data on disk. Forge gives its cluster a data directory the same way, so this covers its nodes too.
@PortBudget
class EmberNodeStorageIdentityTest {
    private static final int CLUSTER_SIZE = 3;
    private static final int SLOTS = 2 * CLUSTER_SIZE;
    private static final int MGMT_OFFSET = 40;
    private static final int APP_HTTP_OFFSET = 80;
    private static final EmberTestPorts.Block PORTS = new EmberTestPorts.Block(EmberTestPorts.POOL_FIRST, EmberTestPorts.POOL_LAST, EmberTestPorts.POOL_STEP, SLOTS, MGMT_OFFSET, APP_HTTP_OFFSET);
    private static final TimeSpan START_BOUND = TimeSpan.timeSpan(120).seconds();
    private static final TimeSpan STOP_BOUND = TimeSpan.timeSpan(60).seconds();

    @TempDir
    Path dataDir;

    private EmberCluster cluster;

    @AfterEach
    void tearDown() {
        if (cluster != null) {
            assertThat(cluster.stop().await(STOP_BOUND).fold(Cause::message, _ -> "stopped")).isEqualTo("stopped");
        }
    }

    @Test
    @Timeout(300)
    void everyNodeOfACluster_holdsItsOwnStreamVolume() {
        cluster = EmberTestPorts.startedCluster(PORTS,
                                                basePort -> StreamTripwireSupport.threeNodes(basePort, "volume", dataDir),
                                                START_BOUND);

        var volumes = cluster.allNodes().stream().map(this::volumeOf).toList();

        assertThat(volumes).hasSize(CLUSTER_SIZE).doesNotHaveDuplicates();
        assertThat(idsOn(volumes)).as("one storage id per node, on its own volume").hasSize(CLUSTER_SIZE).doesNotHaveDuplicates();
    }

    private Path volumeOf(AetherNode node) {
        return dataDir.resolve(node.self().id()).resolve("stream-segments");
    }

    private static List<String> idsOn(List<Path> volumes) {
        return volumes.stream()
                      .map(volume -> volume.resolve(StorageIdentityLock.ID_FILE))
                      .filter(Files::exists)
                      .map(EmberNodeStorageIdentityTest::contentOf)
                      .toList();
    }

    private static String contentOf(Path file) {
        try {
            return Files.readString(file);
        } catch (IOException e) {
            throw new AssertionError("cannot read " + file, e);
        }
    }
}
