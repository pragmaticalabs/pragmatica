// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.storage;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordingFile;

import org.pragmatica.aether.node.storage.StorageIdentityError.ConfiguredPathMissing;
import org.pragmatica.aether.node.storage.StorageIdentityError.DataWithoutIdentity;
import org.pragmatica.aether.node.storage.StorageIdentityError.Malformed;
import org.pragmatica.aether.node.storage.StorageIdentityError.Unavailable;
import org.pragmatica.aether.node.storage.StorageIdentityError.Unreadable;
import org.pragmatica.aether.node.storage.StorageIdentityError.VolumeMissing;
import org.pragmatica.aether.node.storage.StorageIdentityError.WalDirectoryMissing;
import org.pragmatica.aether.node.storage.StorageIdentityLock.Mode;
import org.pragmatica.aether.node.storage.StorageIdentityLock.Outcome.WithoutId;
import org.pragmatica.aether.node.storage.StorageIdentityLock.Request;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.FileOps;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.storage.MountClaim;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

/// I-2, one stable id per volume (streams W1 S): the enforcer is [StorageIdentityLock#acquire].
///
/// `[guess]` rows are marked guesses: "a volume holds data" is any entry other than the
/// two claim files this lock and a tier keep and a root-level `lost+found` directory (a fresh ext4
/// mount root is empty).
class StorageIdentityLockTest {
    private static final String ID_FILE = "storage-id";
    private static final TimeSpan NO_WAIT = TimeSpan.timeSpan(0).millis();

    @TempDir
    Path volume;

    /// Holds a volume (`stream-segments`) and a WAL disk (`wal`) for the rows that need the volume itself to be absent or a link.
    @TempDir
    Path root;

    private static Cause failureOf(Result<?> result) {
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

    @Test
    void acquire_whoseIdWriterThrows_givesTheVolumeBack() {
        assertThatThrownBy(() -> StorageIdentityLock.acquire(StorageIdentityLock.Request.request(volume, "node-1"), (_, _) -> {
            throw new IllegalStateException("the id cannot be written");
        })).isInstanceOf(IllegalStateException.class);

        assertThat(StorageIdentityLock.acquire(volume, "node-2").isSuccess()).as("a throw holds nothing").isTrue();
    }

    // --- (b) a malformed id file ---
    /// #3923: the volume is given up only when its last admitted writer is done, so another holder never writes beside one.
    @Test
    void release_refusesNewWriters_andKeepsTheClaimUntilTheLastPermitIsBack() {
        var lock = StorageIdentityLock.acquire(volume, "node-1").unwrap();
        var permit = lock.writerGate().permit("writer").unwrap();

        lock.release();

        assertThat(lock.writerGate().permit("late").isFailure()).as("a released volume admits no writer").isTrue();
        assertThat(StorageIdentityLock.acquire(volume, "node-2").isFailure()).as("claimed while a writer holds a permit").isTrue();
        permit.giveBack();
        assertThat(StorageIdentityLock.acquire(volume, "node-2").isSuccess()).as("free once the last permit is back").isTrue();
    }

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

    /// The same holder taking the volume again is a node restarted in one JVM: its earlier run may still write, so it keeps the volume.
    @Test
    void sameHolderAcquiringAgain_isRefused_whileTheFirstLockIsHeld() {
        var first = StorageIdentityLock.acquire(volume, "node-1").unwrap();

        assertThat(failureOf(StorageIdentityLock.acquire(volume, "node-1"))).isInstanceOf(MountClaim.Held.class);
        first.release();
        assertThat(StorageIdentityLock.acquire(volume, "node-1").unwrap().storageId()).as("the same id after the release").isEqualTo(first.storageId());
    }

    @Test
    void refusalOfTheSameHolder_namesTheWriterStillRunning_orSaysItWasNeverStopped() {
        var lock = StorageIdentityLock.acquire(volume, "node-1").unwrap();

        assertThat(failureOf(StorageIdentityLock.acquire(volume, "node-1")).message()).contains("never stopped");

        var permit = lock.writerGate().permit("slow-writer").unwrap();
        lock.release();

        assertThat(failureOf(StorageIdentityLock.acquire(volume, "node-1")).message()).contains("slow-writer");
        permit.giveBack();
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

    // --- booting without an id: only when nothing shows earlier stream data ---
    @Test
    void unclaimableEmptyVolume_givesNoneToAnEmbeddedOrNonDurableNode_andRefusesARequiredOne() throws Exception {
        plantUnclaimable();

        assertThat(StorageIdentityLock.acquire(embedded(Option.none())).unwrap().lock().isPresent()).as("embedded: no id").isFalse();
        assertThat(StorageIdentityLock.acquire(request(Option.none(), Mode.REQUIRED, true)).unwrap().lock().isPresent())
            .as("non-durable streams allowed: no id")
            .isFalse();
        assertThat(failureOf(StorageIdentityLock.acquire(request(Option.none(), Mode.REQUIRED, false)))).isInstanceOf(Unavailable.class);
    }

    @Test
    void withoutAnId_theOutcomeSaysWhyTheVolumeWasUnavailable() throws Exception {
        plantUnclaimable();

        assertThat(StorageIdentityLock.acquire(embedded(Option.none())).unwrap())
            .isInstanceOfSatisfying(WithoutId.class, outcome -> assertThat(outcome.cause()).isInstanceOf(Unavailable.class));
    }

    @Test
    void heldVolume_isRefusedForAnEmbeddedNodeToo() {
        var other = StorageIdentityLock.acquire(rootVolume(), "node-2").unwrap();

        assertThat(failureOf(StorageIdentityLock.acquire(embedded(Option.none())))).isInstanceOf(MountClaim.Held.class);
        other.release();
    }

    @Test
    void unclaimableVolumeHoldingData_isRefused_neverNone() throws Exception {
        plantUnclaimable();
        Files.createDirectories(rootVolume().resolve("node-1"));

        assertThat(failureOf(StorageIdentityLock.acquire(embedded(Option.none())))).isInstanceOf(DataWithoutIdentity.class);
    }

    @Test
    void unclaimableVolumeWithAnIdFile_isRefused_neverNone() throws Exception {
        plantUnclaimable();
        Files.writeString(rootVolume().resolve(ID_FILE), UUID.randomUUID().toString());

        assertThat(failureOf(StorageIdentityLock.acquire(embedded(Option.none())))).isInstanceOf(Unavailable.class);
    }

    @Test
    void unclaimableVolumeAndOwnWalHoldingAFile_isRefused_neverNone() throws Exception {
        plantUnclaimable();
        Files.writeString(Files.createDirectories(walDisk().resolve("node-1")).resolve("records"), "payload");

        assertThat(failureOf(StorageIdentityLock.acquire(embedded(Option.some(walDisk()))))).isInstanceOf(DataWithoutIdentity.class);
    }

    @Test
    void unclaimableVolumeWithASentinel_isRefused_neverNone() throws Exception {
        plantUnclaimable();
        var sentinel = Files.writeString(root.resolve("sentinel"), "");
        var request = Request.request(rootVolume(), "node-1", Option.none(), Option.none(), Option.some(sentinel), Mode.BEST_EFFORT, false, NO_WAIT);

        assertThat(failureOf(StorageIdentityLock.acquire(request))).isInstanceOf(VolumeMissing.class);
    }

    @Test
    void volumeThatIsADanglingLink_isRefused_neverNone() throws Exception {
        Files.createSymbolicLink(rootVolume(), root.resolve("unmounted"));

        assertThat(failureOf(StorageIdentityLock.acquire(embedded(Option.none())))).isInstanceOf(Unreadable.class);
    }

    @Test
    void ownWalThatIsADanglingLink_isRefused_neverNone() throws Exception {
        plantUnclaimable();
        Files.createSymbolicLink(Files.createDirectories(walDisk()).resolve("node-1"), root.resolve("unmounted"));

        assertThat(failureOf(StorageIdentityLock.acquire(embedded(Option.some(walDisk()))))).isInstanceOf(Unreadable.class);
    }

    /// Without search permission the volume can be listed, and is empty, but whether it has an id file cannot be told.
    @Test
    void volumeWithoutSearchPermission_isRefused_neverNone() throws Exception {
        Files.createDirectories(rootVolume());
        Files.setPosixFilePermissions(rootVolume(), PosixFilePermissions.fromString("r--------"));

        try {
            assumeFalse(Files.isExecutable(rootVolume()), "running as a user that ignores permissions");

            assertThat(StorageIdentityLock.acquire(embedded(Option.none())).isFailure()).as("cannot tell is not absent").isTrue();
        } finally {
            Files.setPosixFilePermissions(rootVolume(), PosixFilePermissions.fromString("rwx------"));
        }
    }

    // --- explicit paths must exist ---
    @Test
    void missingExplicitDiskPath_isRefused_andNothingIsCreated() {
        var parent = root.resolve("unmounted");
        var request = Request.request(parent.resolve("stream-segments"),
                                      "node-1",
                                      Option.some(parent.resolve("artifacts")),
                                      Option.none(),
                                      Option.none(),
                                      Mode.BEST_EFFORT,
                                      false,
                                      NO_WAIT);

        assertThat(failureOf(StorageIdentityLock.acquire(request))).isInstanceOf(ConfiguredPathMissing.class);
        assertThat(parent).as("an operator-set path is never created").doesNotExist();
    }

    @Test
    void missingExplicitWalPath_isRefused_andNothingIsCreated() {
        assertThat(failureOf(StorageIdentityLock.acquire(embedded(Option.some(walDisk()))))).isInstanceOf(ConfiguredPathMissing.class);
        assertThat(walDisk()).as("an operator-set path is never created").doesNotExist();
        assertThat(rootVolume()).as("no id is minted, no volume created").doesNotExist();
    }

    // --- the mint and the WAL directory ---
    @Test
    void emptyVolume_butOwnWalHoldsAFile_isRefused_neverMinted() throws Exception {
        Files.writeString(Files.createDirectories(walDisk().resolve("node-1")).resolve("records"), "payload");

        assertThat(failureOf(StorageIdentityLock.acquire(required(walDisk())))).isInstanceOf(DataWithoutIdentity.class);
        assertThat(rootVolume().resolve(ID_FILE)).as("nothing is minted").doesNotExist();
    }

    @Test
    void idWriteThatFailsHalfway_leavesNoFile_andTheNextAcquireMints() {
        var request = request(Option.none(), Mode.REQUIRED, false);

        assertThat(failureOf(StorageIdentityLock.acquire(request, StorageIdentityLockTest::writeHalfThenFail))).isInstanceOf(Unavailable.class);
        assertThat(rootVolume().resolve(ID_FILE)).as("the partial id file is deleted").doesNotExist();
        assertThat(StorageIdentityLock.acquire(request).isSuccess()).as("the next acquire mints").isTrue();
    }

    @Test
    void walDirectoryThatCannotBeCreated_leavesNoId_andTheRepairedWalPathIsMintedOnce() throws Exception {
        Files.createDirectories(walDisk());
        Files.setPosixFilePermissions(walDisk(), PosixFilePermissions.fromString("r-x------"));

        try {
            assumeFalse(Files.isWritable(walDisk()), "running as a user that ignores permissions");

            assertThat(failureOf(StorageIdentityLock.acquire(required(walDisk())))).isInstanceOf(Unavailable.class);
            assertThat(rootVolume().resolve(ID_FILE)).as("no id without its WAL directory").doesNotExist();
        } finally {
            Files.setPosixFilePermissions(walDisk(), PosixFilePermissions.fromString("rwx------"));
        }

        var minted = StorageIdentityLock.acquire(required(walDisk())).unwrap().lock().unwrap();

        assertThat(walDisk().resolve(minted.storageId().value())).isDirectory();
        assertThat(idOn(rootVolume())).isEqualTo(minted.storageId().value());
    }

    @Test
    void idWithoutItsWalDirectory_isRefused_namingBothCausesAndTheCommand() throws Exception {
        Files.createDirectories(walDisk());
        var lock = StorageIdentityLock.acquire(rootVolume(), "node-1").unwrap();
        var directory = walDisk().resolve(lock.storageId().value());
        lock.release();

        var refused = failureOf(StorageIdentityLock.acquire(embedded(Option.some(walDisk()))));

        assertThat(refused).isInstanceOf(WalDirectoryMissing.class);
        assertThat(refused.message()).contains("is not mounted",
                                               "for the first time",
                                               "mkdir \"" + directory + "\"",
                                               rootVolume().resolve("node-1").resolve("wal").toString());
        Files.createDirectory(directory);
        assertThat(StorageIdentityLock.acquire(embedded(Option.some(walDisk()))).isSuccess()).as("the command repairs it").isTrue();
    }

    /// Proves the force calls and their order, not survival of a power loss.
    @Test
    void walPath_isForcedBeforeTheIdFile() throws Exception {
        Files.createDirectories(walDisk());

        var forced = forcedPathsDuring(() -> StorageIdentityLock.acquire(required(walDisk())).unwrap());

        assertThat(forced).contains(walDisk().toAbsolutePath(), rootVolume().resolve(ID_FILE).toAbsolutePath());
        assertThat(forced.indexOf(walDisk().toAbsolutePath())).isLessThan(forced.indexOf(rootVolume().resolve(ID_FILE).toAbsolutePath()));
    }

    // --- what a refusal tells the operator ---
    @Test
    void dataWithoutAnId_printsTheMintCommandInProduction_andTheDirectoryToDeleteElsewhere() throws Exception {
        var ownWal = Files.createDirectories(walDisk().resolve("node-1"));
        Files.writeString(ownWal.resolve("records"), "payload");

        assertThat(failureOf(StorageIdentityLock.acquire(required(walDisk()))).message())
            .contains("sh -c 'set -C; id=$(cat /proc/sys/kernel/random/uuid) && mkdir \"" + walDisk() + "/$id\" && sync \"" + walDisk()
                      + "\" && printf %s \"$id\" > \"" + rootVolume() + "/storage-id\" && sync \"" + rootVolume()
                      + "/storage-id\" && sync \"" + rootVolume() + "\"'")
            .doesNotContain("delete");
        assertThat(failureOf(StorageIdentityLock.acquire(embedded(Option.some(walDisk())))).message()).contains("delete " + ownWal)
                                                                                                    .doesNotContain("sh -c");
    }

    @Test
    void dataWithoutAnId_withRelativePaths_printsAbsolutePathsInTheCommand() {
        var volume = Path.of("data", "stream-segments");
        var wal = Path.of("wal-disk");
        var request = Request.request(volume, "node-1", Option.none(), Option.some(wal), Option.none(), Mode.REQUIRED, false, NO_WAIT);

        assertThat(DataWithoutIdentity.dataWithoutIdentity(request, volume, "records").message())
            .contains("mkdir \"" + wal.toAbsolutePath() + "/$id\" && sync \"" + wal.toAbsolutePath() + "\"")
            .contains("> \"" + volume.toAbsolutePath().resolve(ID_FILE) + "\"")
            .endsWith("sync \"" + volume.toAbsolutePath() + "\"'");
    }

    // The printed commands are run by `sh`, as an operator pasting them would, then the lock boots on the volume they repaired.
    @ParameterizedTest
    @ValueSource(strings = {"plain", "with space", "double\"quote", "dollar$HOME", "single'quote"})
    @EnabledOnOs(OS.LINUX)
    void printedMintCommand_runsOnAnyPath_andTheVolumeBoots(String name) throws Exception {
        mintsByRunningThePrintedCommand(oddVolume(name), Option.none());
    }

    @ParameterizedTest
    @ValueSource(strings = {"plain", "with space", "double\"quote", "dollar$HOME", "single'quote"})
    @EnabledOnOs(OS.LINUX)
    void printedMintCommand_withWalPath_runsOnAnyPath_andTheVolumeBoots(String name) throws Exception {
        var volume = oddVolume(name);

        mintsByRunningThePrintedCommand(volume, Option.some(Files.createDirectories(volume.resolveSibling("wal disk " + name))));
    }

    @ParameterizedTest
    @ValueSource(strings = {"plain", "with space", "double\"quote", "dollar$HOME", "single'quote"})
    @EnabledOnOs(OS.LINUX)
    void printedMkdirCommand_runsOnAnyPath_andTheVolumeBoots(String name) throws Exception {
        var volume = oddVolume(name);
        var wal = Files.createDirectories(volume.resolveSibling("wal disk " + name));
        StorageIdentityLock.acquire(volume, "node-1").unwrap().release();
        var request = Request.request(volume, "node-1", Option.none(), Option.some(wal), Option.none(), Mode.BEST_EFFORT, false, NO_WAIT);
        var message = failureOf(StorageIdentityLock.acquire(request)).message();

        runInShell(message.substring(message.indexOf("mkdir "), message.indexOf(" ; unsealed")));

        assertThat(StorageIdentityLock.acquire(request).isSuccess()).as("boots after: %s", message).isTrue();
    }

    private Path oddVolume(String name) throws IOException {
        return Files.createDirectories(root.resolve(name).resolve("stream-segments"));
    }

    private void mintsByRunningThePrintedCommand(Path volume, Option<Path> wal) throws Exception {
        Files.writeString(volume.resolve("records"), "payload");
        var request = Request.request(volume, "node-1", Option.none(), wal, Option.none(), Mode.REQUIRED, false, NO_WAIT);
        var message = failureOf(StorageIdentityLock.acquire(request)).message();

        runInShell(message.substring(message.indexOf("sh -c")));

        var lock = StorageIdentityLock.acquire(request).unwrap().lock().unwrap();
        assertThat(lock.storageId().value()).isEqualTo(idOn(volume));
        lock.release();
    }

    private static void runInShell(String command) throws Exception {
        var process = new ProcessBuilder("sh", "-c", command).redirectErrorStream(true).start();
        var output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);

        assertThat(process.waitFor()).as("%s -> %s", command, output).isZero();
    }

    private Path rootVolume() {
        return root.resolve("stream-segments");
    }

    private Path walDisk() {
        return root.resolve("wal");
    }

    private Request embedded(Option<Path> walPath) {
        return request(walPath, Mode.BEST_EFFORT, false);
    }

    private Request required(Path walPath) {
        return request(Option.some(walPath), Mode.REQUIRED, false);
    }

    private Request request(Option<Path> walPath, Mode mode, boolean nonDurableAllowed) {
        return Request.request(rootVolume(), "node-1", Option.none(), walPath, Option.none(), mode, nonDurableAllowed, NO_WAIT);
    }

    /// A file where the claim directory belongs: the claim fails for every user, root too, and the volume still counts as empty.
    private void plantUnclaimable() throws IOException {
        Files.writeString(Files.createDirectories(rootVolume()).resolve(StorageIdentityLock.CLAIM_DIR), "not a directory");
        Files.createDirectories(walDisk());
    }

    private static Result<Unit> writeHalfThenFail(Path file, byte[] content) {
        return FileOps.writeBytes(file, Arrays.copyOf(content, content.length / 2))
                      .flatMap(_ -> Causes.cause("disk full").<Unit> result());
    }

    private static List<Path> forcedPathsDuring(Runnable action) throws IOException {
        try (var recording = new Recording()) {
            recording.enable("jdk.FileForce").withThreshold(Duration.ZERO);
            recording.start();
            action.run();
            recording.stop();

            var dump = Files.createTempFile("file-force", ".jfr");

            try {
                recording.dump(dump);

                return RecordingFile.readAllEvents(dump)
                                    .stream()
                                    .filter(event -> event.getEventType().getName().equals("jdk.FileForce"))
                                    .sorted((a, b) -> a.getStartTime().compareTo(b.getStartTime()))
                                    .map(event -> Path.of(event.getString("path")).toAbsolutePath())
                                    .toList();
            } finally {
                Files.deleteIfExists(dump);
            }
        }
    }
}
