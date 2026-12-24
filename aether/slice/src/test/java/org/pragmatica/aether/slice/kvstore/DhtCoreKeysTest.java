// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.pragmatica.aether.artifact.ArtifactBase;
import org.pragmatica.aether.slice.kvstore.AetherKey.ArtifactPointerKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.EncryptionMarkerCoveredKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.EncryptionMarkerKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.GlobalDeleteLogKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.GlobalGcSweepKey;
import org.pragmatica.cluster.state.kvstore.FencedWriteOnly;
import org.pragmatica.cluster.state.kvstore.LeaderAuthorizedKey;
import org.pragmatica.cluster.state.kvstore.WriteOnceKey;
import org.pragmatica.dht.api.GcStamp;
import org.pragmatica.lang.Option;

import static org.assertj.core.api.Assertions.assertThat;

/// DHT Wave 1 D3: the four Core KV keys of the sweep stamp, the delete log, the encryption markers and the artifact pointers.
///
/// Invariant "the four keys survive a whole-cluster restore" (D-I5's lossy-restore exemption presumes the delete log is in the backup;
/// C-D7U2-1 Q1 for the pointer). Enforcers: `ClusterStateKey.isBackedUp` (default true) AND a `KeyBinding` per key in
/// `BackupEntryCodec.BINDINGS`. Failing input: a backup built from a store holding `GlobalDeleteLogKey(7)` that omits it, or a decode that
/// refuses the line as an unknown key; the round-trip tests below drive the real codec.
///
/// Invariant "the pointer is per bound file" (C-D3-PTR-1): two files of one version have two pointer keys, so a restore names each file's
/// manifest by its own pointer. Enforcer: the key record's components.
class DhtCoreKeysTest {
    private static final BackupEntryCodec CODEC = BackupEntryCodec.backupEntryCodec(BackupFixtures.codec());
    private static final ArtifactBase BASE = ArtifactBase.artifactBase("org.example:orders-slice").unwrap();
    private static final byte[] BLOCK = new byte[32];

    private static List<AetherKey> keys() {
        return List.of(GlobalGcSweepKey.globalGcSweepKey(),
                       GlobalDeleteLogKey.globalDeleteLogKey(7).unwrap(),
                       EncryptionMarkerKey.forNamespace("orders-ns").unwrap(),
                       EncryptionMarkerCoveredKey.forNamespace("orders-ns").unwrap(),
                       ArtifactPointerKey.artifactPointerKey(BASE, "1.0.0", "slice.jar").unwrap());
    }

    @Test
    void asString_parsesBackToTheSameKey() {
        assertThat(GlobalGcSweepKey.globalGcSweepKey(GlobalGcSweepKey.globalGcSweepKey().asString()).unwrap())
            .isEqualTo(GlobalGcSweepKey.globalGcSweepKey());
        assertThat(GlobalDeleteLogKey.globalDeleteLogKey(GlobalDeleteLogKey.globalDeleteLogKey(7).unwrap().asString()).unwrap())
            .isEqualTo(GlobalDeleteLogKey.globalDeleteLogKey(7).unwrap());
        assertThat(EncryptionMarkerKey.encryptionMarkerKey(EncryptionMarkerKey.forNamespace("orders-ns").unwrap().asString()).unwrap())
            .isEqualTo(EncryptionMarkerKey.forNamespace("orders-ns").unwrap());
        assertThat(EncryptionMarkerCoveredKey.encryptionMarkerCoveredKey(EncryptionMarkerCoveredKey.forNamespace("orders-ns").unwrap().asString()).unwrap())
            .isEqualTo(EncryptionMarkerCoveredKey.forNamespace("orders-ns").unwrap());
        assertThat(ArtifactPointerKey.artifactPointerKey(ArtifactPointerKey.artifactPointerKey(BASE, "1.0.0", "slice.jar").unwrap().asString()).unwrap())
            .isEqualTo(ArtifactPointerKey.artifactPointerKey(BASE, "1.0.0", "slice.jar").unwrap());
    }

    @Test
    void asString_namesEachKeyUnderItsOwnPrefix() {
        assertThat(keys()).extracting(AetherKey::asString)
                          .containsExactly("global-gc-sweep",
                                           "global-delete-log/7",
                                           "encryption-marker/orders-ns",
                                           "encryption-marker-covered/orders-ns",
                                           "artifact-pointer/org.example:orders-slice/1.0.0/slice.jar");
    }

    @Test
    void parse_refusesAForeignPrefixAndMalformedBodies() {
        assertThat(GlobalGcSweepKey.globalGcSweepKey("global-gc-sweep/1").isFailure()).isTrue();
        assertThat(GlobalDeleteLogKey.globalDeleteLogKey("artifact-pointer/x").isFailure()).isTrue();
        assertThat(GlobalDeleteLogKey.globalDeleteLogKey("global-delete-log/seven").isFailure()).isTrue();
        assertThat(GlobalDeleteLogKey.globalDeleteLogKey("global-delete-log/-1").isFailure()).as("a negative partition").isTrue();
        assertThat(GlobalDeleteLogKey.globalDeleteLogKey(-1).isFailure()).as("a negative partition, built").isTrue();
        assertThat(EncryptionMarkerKey.encryptionMarkerKey("encryption-marker/").isFailure()).as("an empty namespace").isTrue();
        assertThat(EncryptionMarkerKey.encryptionMarkerKey("artifact-pointer/x").isFailure()).isTrue();
        assertThat(EncryptionMarkerCoveredKey.encryptionMarkerCoveredKey("encryption-marker-covered/").isFailure()).as("an empty namespace").isTrue();
        assertThat(ArtifactPointerKey.artifactPointerKey("artifact-content/org.example:orders-slice/1.0.0/slice.jar").isFailure())
            .as("the binding's prefix is not the pointer's").isTrue();
        assertThat(ArtifactPointerKey.artifactPointerKey("artifact-pointer/org.example:orders-slice/1.0.0").isFailure()).isTrue();
    }

    @Test
    void markerAndCoveredPrefixes_neverParseAsEachOther() {
        assertThat(EncryptionMarkerCoveredKey.encryptionMarkerCoveredKey("encryption-marker/x").isFailure())
            .as("a marker key is never read as its attestation").isTrue();
        assertThat(EncryptionMarkerKey.encryptionMarkerKey("encryption-marker-covered/x").isFailure())
            .as("an attestation is never read as the marker").isTrue();
    }

    @Test
    void deleteLogPartition_isBoundedByTheGlobalRingsPartitionCount() {
        assertThat(GlobalDeleteLogKey.globalDeleteLogKey(-1).isFailure()).as("partition -1, built").isTrue();
        assertThat(GlobalDeleteLogKey.globalDeleteLogKey(1024).isFailure()).as("partition 1024, built: the ring has 1,024 partitions, 0..1023").isTrue();
        assertThat(GlobalDeleteLogKey.globalDeleteLogKey("global-delete-log/1024").isFailure()).as("partition 1024, parsed").isTrue();
        assertThat(GlobalDeleteLogKey.globalDeleteLogKey(1023).isSuccess()).as("partition 1023, the last, built").isTrue();
        assertThat(GlobalDeleteLogKey.globalDeleteLogKey("global-delete-log/1023").isSuccess()).as("partition 1023, parsed").isTrue();
        assertThat(GlobalDeleteLogKey.globalDeleteLogKey(0).isSuccess()).as("partition 0, the first").isTrue();
    }

    @Test
    void artifactPointer_isOnePerBoundFile() {
        var jar = ArtifactPointerKey.artifactPointerKey(BASE, "1.0.0", "slice.jar").unwrap();
        var pom = ArtifactPointerKey.artifactPointerKey(BASE, "1.0.0", "slice.pom").unwrap();

        assertThat(jar).isNotEqualTo(pom);
        assertThat(jar.asString()).isNotEqualTo(pom.asString());
    }

    @Test
    void everyKey_isBackedUp_andIsNotARuntimeKey() {
        assertThat(keys()).allSatisfy(key -> {
            assertThat(key).isInstanceOf(AetherKey.ClusterStateKey.class);
            assertThat(BackupEntryCodec.isBackedUp(key)).as(key.asString()).isTrue();
        });
    }

    @Test
    void backupCodec_roundTripsEachKeyWithItsD2Value() {
        var entries = Map.<AetherKey, AetherValue>of(GlobalGcSweepKey.globalGcSweepKey(),
                                                     AetherValue.GlobalGcSweepValue.globalGcSweepValue(GcStamp.gcStamp(2, 7)),
                                                     GlobalDeleteLogKey.globalDeleteLogKey(7).unwrap(),
                                                     AetherValue.GlobalDeleteLogValue.globalDeleteLogValue(7, List.of()),
                                                     EncryptionMarkerKey.forNamespace("orders-ns").unwrap(),
                                                     AetherValue.EncryptionMarkerValue.encryptionMarkerValue(true),
                                                     EncryptionMarkerCoveredKey.forNamespace("orders-ns").unwrap(),
                                                     AetherValue.EncryptionMarkerCoveredValue.encryptionMarkerCoveredValue(),
                                                     ArtifactPointerKey.artifactPointerKey(BASE, "1.0.0", "slice.jar").unwrap(),
                                                     AetherValue.ArtifactPointerValue.artifactPointerValue(BLOCK, Option.none()));

        var restored = CODEC.encode(42L, entries).flatMap(CODEC::decode);

        String outcome = restored.fold(cause -> cause.message(), _ -> "decoded");

        assertThat(restored.isSuccess()).as(outcome).isTrue();
        restored.onSuccess(document -> assertThat(document.entries()).containsExactlyInAnyOrderEntriesOf(entries));
    }

    @Test
    void backupCodec_keepsBothFilesOfOneVersion_eachUnderItsOwnPointer() {
        var jar = ArtifactPointerKey.artifactPointerKey(BASE, "1.0.0", "slice.jar").unwrap();
        var pom = ArtifactPointerKey.artifactPointerKey(BASE, "1.0.0", "slice.pom").unwrap();
        var entries = Map.<AetherKey, AetherValue>of(jar,
                                                     AetherValue.ArtifactPointerValue.artifactPointerValue(new byte[32], Option.none()),
                                                     pom,
                                                     AetherValue.ArtifactPointerValue.artifactPointerValue(new byte[]{1, 2, 3}, Option.none()));

        var restored = CODEC.encode(42L, entries).flatMap(CODEC::decode);

        assertThat(restored.isSuccess()).isTrue();
        restored.onSuccess(document -> assertThat(document.entries()).containsExactlyInAnyOrderEntriesOf(entries));
    }

    @Test
    void leaderAuthorization_marksOnlyTheSweepStampAndTheDeleteLog() {
        assertThat(GlobalGcSweepKey.globalGcSweepKey()).isInstanceOf(LeaderAuthorizedKey.class);
        assertThat(GlobalDeleteLogKey.globalDeleteLogKey(7).unwrap()).isInstanceOf(LeaderAuthorizedKey.class);
        assertThat(EncryptionMarkerKey.forNamespace("orders-ns").unwrap()).as("today's writers").isNotInstanceOf(LeaderAuthorizedKey.class);
        assertThat(EncryptionMarkerCoveredKey.forNamespace("orders-ns").unwrap())
            .as("a non-leader's graceful-stop flush attests too (C-ENC-B-CENSUS Q4)").isNotInstanceOf(LeaderAuthorizedKey.class);
        assertThat(ArtifactPointerKey.artifactPointerKey(BASE, "1.0.0", "slice.jar").unwrap()).as("today's writers").isNotInstanceOf(LeaderAuthorizedKey.class);
    }

    /// #4228 O-1219-ENC-A: the namespace marker is write-once (I1, the KVStore arm keyed by [WriteOnceKey]) and its one
    /// write path is a fenced write (C-D6MODE-1 Q3, [FencedWriteOnly]).
    @Test
    void encryptionMarkerKey_isWriteOnce_andFencedWriteOnly() {
        assertThat(EncryptionMarkerKey.forNamespace("orders-ns").unwrap()).isInstanceOf(WriteOnceKey.class)
                                                                         .isInstanceOf(FencedWriteOnly.class);
    }
}
