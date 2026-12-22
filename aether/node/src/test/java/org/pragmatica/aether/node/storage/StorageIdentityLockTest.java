// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.storage;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

import org.pragmatica.aether.node.storage.StorageIdentityError.DataWithoutIdentity;
import org.pragmatica.aether.node.storage.StorageIdentityError.Malformed;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Result;
import org.pragmatica.storage.MountClaim;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

/// I-2, one stable id per volume (streams W1 S): the enforcer is [StorageIdentityLock#acquire].
///
/// `[guess]` rows are the manager's marked guesses, not rulings: "a volume holds data" is any entry other than the
/// two claim files this lock and a tier keep and a root-level `lost+found` directory (ruling of mgr-str1: a fresh ext4
/// mount root is empty), and a same-holder acquire takes over the earlier lock as [MountClaim] does.
class StorageIdentityLockTest {
    private static final String ID_FILE = "storage-id";

    @TempDir
    Path volume;

    private static Cause failureOf(Result<StorageIdentityLock> result) {
        return result.fold(cause -> cause,
                           _ -> fail("expected a refusal but the lock was acquired"));
    }

    private static String idOn(Path volume) throws Exception {
        return Files.readString(volume.resolve(ID_FILE));
    }

    // --- (a) the held volume ---
    @Test
    void secondAcquireFromAnotherHolder_whileTheFirstIsHeld_isRefused() {
        var first = StorageIdentityLock.acquire(volume, "node-1").unwrap();

        var second = StorageIdentityLock.acquire(volume, "node-2");

        assertThat(failureOf(second)).as("a held volume admits one holder").isInstanceOf(MountClaim.Held.class);
        assertThat(first.storageId()).isNotNull();
    }

    @Test
    void acquire_afterTheFirstHolderReleases_admitsAnother() {
        StorageIdentityLock.acquire(volume, "node-1").unwrap().release();

        assertThat(StorageIdentityLock.acquire(volume, "node-2").isSuccess()).as("release gives the volume back").isTrue();
    }

    // --- (b) a malformed id file ---
    @Test
    void notAUuid_isRefused_neverReMintedNorOverwritten() throws Exception {
        refusesAndLeavesAsFound("not-a-uuid");
    }

    @Test
    void emptyFile_isRefused_neverReMintedNorOverwritten() throws Exception {
        refusesAndLeavesAsFound("");
    }

    @Test
    void uuidWithTrailingGarbage_isRefused_neverReMintedNorOverwritten() throws Exception {
        refusesAndLeavesAsFound(UUID.randomUUID() + "garbage");
    }

    @Test
    void uuidWithTrailingNewline_isRefused_neverReMintedNorOverwritten() throws Exception {
        refusesAndLeavesAsFound(UUID.randomUUID() + "\n");
    }

    private void refusesAndLeavesAsFound(String content) throws Exception {
        Files.writeString(volume.resolve(ID_FILE), content);

        var refused = StorageIdentityLock.acquire(volume, "node-1");

        assertThat(failureOf(refused)).as("a malformed id file is refused, not repaired").isInstanceOf(Malformed.class);
        assertThat(idOn(volume)).as("the file is never rewritten").isEqualTo(content);
        assertThat(failureOf(StorageIdentityLock.acquire(volume, "node-2")))
            .as("the refused acquire gave its claim back: the next refusal is the file, not a held claim")
            .isInstanceOf(Malformed.class);
    }

    // --- (c) a volume that holds data but no id file ---
    @Test
    void volumeWithDataAndNoIdFile_isRefused_neverMinted() throws Exception {
        Files.createDirectories(volume.resolve("stream-segments"));
        Files.writeString(volume.resolve("stream-segments").resolve("seg-1"), "payload");

        var refused = StorageIdentityLock.acquire(volume, "node-1");

        assertThat(failureOf(refused)).as("data without an id is never given a fresh id").isInstanceOf(DataWithoutIdentity.class);
        assertThat(volume.resolve(ID_FILE)).as("nothing is minted").doesNotExist();
    }

    @Test
    void volumeHoldingOnlyClaimFiles_isMinted() throws Exception {
        Files.writeString(volume.resolve(MountClaim.CLAIM_FILE), "node=node-1\npid=1\n");

        var lock = StorageIdentityLock.acquire(volume, "node-1");

        assertThat(lock.isSuccess()).as("a tier's claim file is not data: %s", lock).isTrue();
    }

    /// #3923: an operator-set `disk_path` must exist before the node starts, so its parent (the volume) already holds an empty
    /// directory on a first boot; the shipped image pre-creates `/data/backups` the same way. No file, no data.
    @Test
    void volumeHoldingOnlyEmptyDirectories_isMinted() throws Exception {
        Files.createDirectories(volume.resolve("artifacts"));
        Files.createDirectories(volume.resolve("stream-segments").resolve("node-1").resolve("wal"));

        var lock = StorageIdentityLock.acquire(volume, "node-1");

        assertThat(lock.isSuccess()).as("directories holding no file are not data: %s", lock).isTrue();
    }

    @Test
    void volumeHoldingOnlyALostAndFoundDirectory_isMinted() throws Exception {
        Files.createDirectories(volume.resolve("lost+found"));

        var lock = StorageIdentityLock.acquire(volume, "node-1");

        assertThat(lock.isSuccess()).as("a fresh ext4 mount root is an empty volume: %s", lock).isTrue();
    }

    @Test
    void lostAndFoundBesideData_isStillRefused() throws Exception {
        Files.createDirectories(volume.resolve("lost+found"));
        Files.createDirectories(volume.resolve("stream-segments"));

        var refused = StorageIdentityLock.acquire(volume, "node-1");

        assertThat(failureOf(refused)).as("lost+found hides nothing else").isInstanceOf(DataWithoutIdentity.class);
    }

    @Test
    void lostAndFoundThatIsARegularFile_isData() throws Exception {
        Files.writeString(volume.resolve("lost+found"), "payload");

        var refused = StorageIdentityLock.acquire(volume, "node-1");

        assertThat(failureOf(refused)).as("only a directory is the filesystem's own").isInstanceOf(DataWithoutIdentity.class);
    }

    @Test
    void freshVolume_isMintedWithACanonicalUuid() throws Exception {
        var lock = StorageIdentityLock.acquire(volume, "node-1").unwrap();

        assertThat(UUID.fromString(idOn(volume))).hasToString(lock.storageId().value());
    }

    // --- (d) a restart acquires the same id ---
    @Test
    void restart_acquiresTheSameId() {
        var first = StorageIdentityLock.acquire(volume, "node-1").unwrap();
        var id = first.storageId();
        first.release();

        var again = StorageIdentityLock.acquire(volume, "node-1").unwrap();

        assertThat(again.storageId()).isEqualTo(id);
    }

    @Test
    void restart_underAnotherHolderName_acquiresTheSameId() {
        var first = StorageIdentityLock.acquire(volume, "node-1").unwrap();
        var id = first.storageId();
        first.release();

        assertThat(StorageIdentityLock.acquire(volume, "node-2").unwrap().storageId()).isEqualTo(id);
    }

    /// `[guess]` the same holder taking the volume again is a node restarted in one JVM: it takes over, as [MountClaim] does.
    @Test
    void sameHolderAcquiringAgain_takesOver_withTheSameId() {
        var first = StorageIdentityLock.acquire(volume, "node-1").unwrap();

        var second = StorageIdentityLock.acquire(volume, "node-1").unwrap();

        assertThat(second.storageId()).isEqualTo(first.storageId());
    }

    // --- (e) a torn mint ---
    @Test
    void partialIdFileLeftByACrashedMint_isRefusedVisibly_neverCompletedNorOverwritten() throws Exception {
        var partial = UUID.randomUUID().toString().substring(0, 20);

        refusesAndLeavesAsFound(partial);
    }

    // --- links: every file-type decision is about the entry itself, never a link target ---
    @Test
    void lostAndFoundThatIsASymlinkToADirectory_isData() throws Exception {
        var elsewhere = Files.createDirectories(volume.resolve("..").resolve(volume.getFileName() + "-elsewhere"));
        Files.createSymbolicLink(volume.resolve("lost+found"), elsewhere);

        var refused = StorageIdentityLock.acquire(volume, "node-1");

        assertThat(failureOf(refused)).as("a link is data, not the filesystem's own directory").isInstanceOf(DataWithoutIdentity.class);
        assertThat(volume.resolve(ID_FILE)).as("nothing is minted").doesNotExist();
    }

    @Test
    void danglingIdFileSymlink_isRefused_neverMintedThrough() throws Exception {
        var target = volume.resolve("..").resolve(volume.getFileName() + "-target");
        Files.createSymbolicLink(volume.resolve(ID_FILE), target);

        var refused = StorageIdentityLock.acquire(volume, "node-1");

        assertThat(failureOf(refused)).as("an id file that is a link is refused visibly").isInstanceOf(Malformed.class);
        assertThat(target).as("nothing is written through the link").doesNotExist();
    }

    @Test
    void idFileSymlinkToAValidIdFile_isRefused_neverReadThrough() throws Exception {
        var target = Files.writeString(volume.resolve("..").resolve(volume.getFileName() + "-valid"), UUID.randomUUID().toString());
        Files.createSymbolicLink(volume.resolve(ID_FILE), target);

        var refused = StorageIdentityLock.acquire(volume, "node-1");

        assertThat(failureOf(refused)).as("a link to a valid id is not this volume's id").isInstanceOf(Malformed.class);
    }

    // --- the hazard: this lock and a tier's claim hold one volume at once ---
    @Test
    void holdingTheLockAndATiersClaimOfTheSameVolume_keepsBoth() {
        var lock = StorageIdentityLock.acquire(volume, "node-1").unwrap();
        var tier = MountClaim.claim(volume, "node-1").unwrap();

        assertThat(failureOf(StorageIdentityLock.acquire(volume, "node-2")))
            .as("the tier's same-holder claim must not have closed the lock's")
            .isInstanceOf(MountClaim.Held.class);
        assertThat(MountClaim.claim(volume, "node-2").isFailure()).as("the lock must not have closed the tier's claim").isTrue();
        tier.release();
        lock.release();
    }
}
