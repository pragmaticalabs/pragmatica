// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.nio.file.Path;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.pragmatica.aether.resource.ResourceProvider;
import org.pragmatica.config.ConfigService;
import org.pragmatica.config.ConfigurationProvider;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;
import org.pragmatica.storage.BlockId;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;

/// #4419, through the REAL boot and stop: an orderly stop writes a final metadata snapshot of every storage instance before it gives that
/// instance's claim up, so a reference confirmed before the stop began is there after the restart.
class AetherNodeFinalSnapshotBootTest {
    private static final String NODE = "final-snapshot-boot-test";
    private static final String REF = "confirmed-before-the-stop";
    private static final BlockId BLOCK = BlockId.blockId("confirmed".getBytes(UTF_8)).unwrap();

    @TempDir
    Path tempDir;

    private AetherNode node;

    @AfterEach
    void tearDown() {
        Option.option(node).onPresent(booted -> booted.stop().await(AetherNode.STOP_BUDGET));
        ConfigService.clear();
        ResourceProvider.clear();
    }

    /// No periodic snapshot can have written the reference: the node is not started, so its tick is never armed.
    @Test
    @Timeout(value = 90, unit = SECONDS)
    void restart_rightAfterAWrite_findsTheReference_inEveryStorageInstance() {
        node = boot();

        assertThat(node.storageSetups()).as("fixture: the streams instance and at least one other").containsKey(StorageFactory.STREAMS_NAME).hasSizeGreaterThan(1);
        node.storageSetups().values().forEach(setup -> setup.metadataStore().putRef(REF, BLOCK));
        node.stop().await(AetherNode.STOP_BUDGET).unwrap();
        node = boot();

        assertThat(node.storageSetups()).allSatisfy((name, setup) -> assertThat(setup.metadataStore().resolveRef(REF)).as("the reference in '%s' after the restart", name)
                                                                                                                      .isEqualTo(Option.some(BLOCK)));
    }

    private AetherNode boot() {
        return AetherNode.aetherNode(AetherNodeContentStorageWarnBootTest.minimalConfig(NodeId.nodeId(NODE).unwrap(),
                                                                                        Option.none(),
                                                                                        Option.none(),
                                                                                        ConfigurationProvider.builder().build(),
                                                                                        Map.of("artifacts", HermeticStorage.storageConfigAt(tempDir, false))),
                                     () -> {})
                         .unwrap();
    }
}
