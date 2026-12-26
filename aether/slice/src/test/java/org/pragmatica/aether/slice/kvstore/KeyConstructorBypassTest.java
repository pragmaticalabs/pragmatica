// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.artifact.ArtifactBase;
import org.pragmatica.aether.slice.kvstore.AetherKey.ArtifactPointerKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.DeclaredRouteKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.EncryptionMarkerCoveredKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.EncryptionMarkerKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.GlobalDeleteLogKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.Streams;
import org.pragmatica.aether.slice.stream.ConsumerGroupId;
import org.pragmatica.aether.slice.stream.OwnerEpoch;
import org.pragmatica.aether.slice.stream.StreamUid;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.dht.api.GlobalRing;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;


/// #4254: no value of a key type whose field factory refuses a value can exist holding that value. The ONE enforcer is the canonical
/// constructor (the generated codec decodes through it too, as for `OwnerEpoch`), so a direct `new` of an out-of-range key is refused
/// instead of rendering key text its own parser refuses. Each test is red when that key's compact constructor stops checking.
class KeyConstructorBypassTest {
    private static final StreamUid UID = StreamUid.streamUid(11L, 22L);
    private static final ConsumerGroupId GROUP = ConsumerGroupId.consumerGroupId("orders", "fold");
    private static final NodeId NODE = NodeId.nodeId("core-7").unwrap();
    private static final Artifact ARTIFACT = Artifact.artifact("org.example:orders:1.0.0").unwrap();
    private static final ArtifactBase BASE = ArtifactBase.artifactBase("org.example:orders-slice").unwrap();

    @Test
    void partitionMetaKey_constructorRefusesNegativePartition() {
        assertThatThrownBy(() -> new Streams.PartitionMetaKey(UID, -1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Streams.LandingMarkKey(UID, -1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Streams.DeclaredLossKey(UID, -1, new OwnerEpoch(1L, 1L))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void cursorKey_constructorRefusesNegativePartition() {
        assertThatThrownBy(() -> new Streams.CursorKey(UID, GROUP, -1)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void entityCheckpointKey_constructorRefusesNegativePartition() {
        assertThatThrownBy(() -> new Streams.EntityCheckpointKey(UID, -1)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void streamHolderKey_constructorRefusesNegativeAttempt() {
        assertThatThrownBy(() -> new Streams.StreamHolderKey(UID, NODE, ARTIFACT, -1L)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void globalDeleteLogKey_constructorRefusesNegativePartition() {
        assertThatThrownBy(() -> new GlobalDeleteLogKey(-1)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void globalDeleteLogKey_constructorRefusesPartitionCount() {
        assertThatThrownBy(() -> new GlobalDeleteLogKey(GlobalRing.PARTITION_COUNT)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void encryptionMarkerKey_constructorRefusesBlankNamespace() {
        assertThatThrownBy(() -> new EncryptionMarkerKey(" ")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void encryptionMarkerCoveredKey_constructorRefusesBlankNamespace() {
        assertThatThrownBy(() -> new EncryptionMarkerCoveredKey(" ")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void artifactPointerKey_constructorRefusesVersionHoldingSlash() {
        assertThatThrownBy(() -> new ArtifactPointerKey(BASE, "1.0/0", "slice.jar")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void artifactPointerKey_constructorRefusesBlankFile() {
        assertThatThrownBy(() -> new ArtifactPointerKey(BASE, "1.0.0", "")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void declaredRouteKey_constructorRefusesNonAlphabeticMethod() {
        assertThatThrownBy(() -> new DeclaredRouteKey(ARTIFACT, "GET/1", "/orders")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void declaredRouteKey_constructorRefusesBlankTemplate() {
        assertThatThrownBy(() -> new DeclaredRouteKey(ARTIFACT, "GET", " ")).isInstanceOf(IllegalArgumentException.class);
    }

    /// Red when a constructor check is stricter than its factory: the boundary values the factories admit still construct and round-trip.
    @Test
    void constructors_acceptTheFactoryBoundaries() {
        assertThat(new Streams.PartitionMetaKey(UID, 0)).isEqualTo(Streams.PartitionMetaKey.partitionMetaKey(UID, 0).unwrap());
        assertThat(new Streams.LandingMarkKey(UID, 0)).isEqualTo(Streams.LandingMarkKey.landingMarkKey(UID, 0).unwrap());
        assertThat(new Streams.DeclaredLossKey(UID, 0, new OwnerEpoch(1L, 1L))).isEqualTo(Streams.DeclaredLossKey.declaredLossKey(UID, 0, new OwnerEpoch(1L, 1L)).unwrap());
        assertThat(new Streams.CursorKey(UID, GROUP, 0)).isEqualTo(Streams.CursorKey.cursorKey(UID, GROUP, 0).unwrap());
        assertThat(new Streams.EntityCheckpointKey(UID, 0)).isEqualTo(Streams.EntityCheckpointKey.entityCheckpointKey(UID,
                                                                                                                      0).unwrap());
        assertThat(new Streams.StreamHolderKey(UID, NODE, ARTIFACT, 0L)).isEqualTo(Streams.StreamHolderKey.streamHolderKey(UID,
                                                                                                                           NODE,
                                                                                                                           ARTIFACT,
                                                                                                                           0L).unwrap());
        assertThat(new GlobalDeleteLogKey(0)).isEqualTo(GlobalDeleteLogKey.globalDeleteLogKey(0).unwrap());
        assertThat(new GlobalDeleteLogKey(GlobalRing.PARTITION_COUNT - 1)).isEqualTo(GlobalDeleteLogKey.globalDeleteLogKey(GlobalRing.PARTITION_COUNT - 1).unwrap());
        assertThat(new EncryptionMarkerKey("tenant-a")).isEqualTo(EncryptionMarkerKey.forNamespace("tenant-a").unwrap());
        assertThat(new EncryptionMarkerCoveredKey("tenant-a")).isEqualTo(EncryptionMarkerCoveredKey.forNamespace("tenant-a").unwrap());
        assertThat(new ArtifactPointerKey(BASE, "1.0.0", "lib/a:b.jar")).isEqualTo(ArtifactPointerKey.artifactPointerKey(BASE,
                                                                                                                         "1.0.0",
                                                                                                                         "lib/a:b.jar").unwrap());
        assertThat(new DeclaredRouteKey(ARTIFACT, "get", "/orders/{id}")).isEqualTo(DeclaredRouteKey.declaredRouteKey(ARTIFACT,
                                                                                                                      "get",
                                                                                                                      "/orders/{id}").unwrap());
    }
}
