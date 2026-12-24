// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.pragmatica.aether.config.AppHttpConfig;
import org.pragmatica.aether.config.HttpProtocol;
import org.pragmatica.aether.config.SliceConfig;
import org.pragmatica.aether.config.StorageConfig;
import org.pragmatica.aether.config.StorageEncryptionConfig;
import org.pragmatica.aether.environment.EnvironmentIntegration;
import org.pragmatica.aether.environment.SecretsProvider;
import org.pragmatica.aether.resource.ResourceProvider;
import org.pragmatica.config.ConfigService;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.dht.DHTConfig;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.net.tcp.TlsConfig;
import org.pragmatica.storage.EncryptingStorageTier;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.pragmatica.net.tcp.NodeAddress.nodeAddress;

/// O-1219-ENC-B.am1/am2, the C-ENC-B-CENSUS Q6 enforcer: a node whose `artifacts` instance is encrypted and has a DHT
/// tier, with `[backup]` off, refuses to boot with `EncryptedDhtRequiresBackup` naming the instance. The package-private
/// `StorageFactory.createAll` overloads default `backupWithRemote` to true, so this boot-level case is what fails if the
/// production entry (`StorageAssembly`) stops passing the decision it derives from `[backup]`.
class AetherNodeEncryptedDhtBackupRefusalBootTest {
    private static final String SECRET_PATH = "path/to/k1";
    private static final String VALID_AES256_KEY = Base64.getEncoder().encodeToString(new byte[32]);
    private static final long DISK_MAX_BYTES = 64L * 1024 * 1024;

    @TempDir
    Path tempDir;

    private AetherNode node;

    @AfterEach
    void tearDown() {
        if (node != null) {
            node.stop()
                .await(timeSpan(10).seconds())
                .onFailure(cause -> {});
        }

        ConfigService.clear();
        ResourceProvider.clear();
    }

    @Test
    @Timeout(value = 60, unit = SECONDS)
    void aetherNode_refusesTheBoot_whenAnEncryptedDhtInstanceHasNoBackup() {
        var artifactsDir = tempDir.resolve("artifacts-disk");
        var self = NodeId.nodeId("encrypted-dht-backup-refusal-boot-test").unwrap();

        AetherNode.aetherNode(minimalConfig(self, artifactsDir), () -> {})
                   .onSuccess(booted -> {
                       node = booted;
                       fail("boot must refuse: 'artifacts' is encrypted over a DHT tier and no [backup] remote keeps its marker");
                   })
                   .onFailure(cause -> assertThat(cause.message()).as("the refusal names the instance and the [backup] remote it needs")
                                                                  .contains("'artifacts'")
                                                                  .contains("[backup]")
                                                                  .contains("remote"));

        assertThat(Files.exists(artifactsDir.resolve(EncryptingStorageTier.MARKER_FILE_NAME))).as("a refused boot stamps no marker on 'artifacts'")
                                                                                       .isFalse();
    }

    private AetherNodeConfig minimalConfig(NodeId self, Path artifactsDir) {
        SecretsProvider provider = path -> Promise.success(Map.of(SECRET_PATH, VALID_AES256_KEY).get(path));
        var environment = Option.some(EnvironmentIntegration.environmentIntegration(Option.none(),
                                                                                     Option.some(provider),
                                                                                     Option.none()));
        var encryption = Option.some(StorageEncryptionConfig.storageEncryptionConfig(Map.of("k1", "${secrets:" + SECRET_PATH + "}"),
                                                                                      "k1",
                                                                                      false));
        var artifactsConfig = StorageConfig.storageConfig(8L * 1024 * 1024,
                                                          DISK_MAX_BYTES,
                                                          artifactsDir.toString(),
                                                          tempDir.resolve("snapshots").toString(),
                                                          1000,
                                                          "60s",
                                                          5,
                                                          "",
                                                          true);
        var selfInfo = NodeInfo.nodeInfo(self, nodeAddress("localhost", ClusterTestPorts.freeClusterPort()).unwrap());

        return AetherNodeConfig.builder()
                                .self(self)
                                .coreNodes(List.of(selfInfo))
                                .managementPort(AetherNodeConfig.MANAGEMENT_DISABLED)
                                .sliceConfig(SliceConfig.sliceConfig())
                                .artifactRepo(DHTConfig.FULL)
                                .coreMax(1)
                                .appHttp(AppHttpConfig.appHttpConfig())
                                .tls(Option.none())
                                .quicTls(TlsConfig.selfSignedMutual())
                                .certificateProvider(Option.none())
                                .configProvider(Option.none())
                                .environment(environment)
                                .managementHttpProtocol(HttpProtocol.H1)
                                .storageConfig(Map.of("artifacts", artifactsConfig))
                                .build()
                                .withStorageEncryption(encryption);
    }
}
