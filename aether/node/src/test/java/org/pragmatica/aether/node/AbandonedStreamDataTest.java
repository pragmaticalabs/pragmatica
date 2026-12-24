// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import org.apache.logging.log4j.Level;
import org.pragmatica.aether.node.storage.StorageIdentityLock;
import org.pragmatica.lang.Unit;
import org.pragmatica.storage.WriterGate;
import org.pragmatica.testlogging.LogCapture;
import org.pragmatica.utility.warning.OperatorWarning;
import org.pragmatica.utility.warning.OperatorWarningCode;
import org.pragmatica.utility.warning.OperatorWarningSink;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeFalse;


/// #2825 (D7): a node booted over a data root holding another NodeId's stream or WAL directories raises
/// `stream-data-abandoned` with the directories and their sizes; its own directory alone raises no warning; an unreadable
/// directory never stops the boot; nothing is ever deleted.
class AbandonedStreamDataTest {
    private static final String SELF = "node-new";
    private static final String STORAGE_ID = "0b6f2a52-6c0e-4a5e-9a43-1f1c7f3f6d10";

    @TempDir
    Path root;

    private final BlockingQueue<OperatorWarning> events = new LinkedBlockingQueue<>();
    private final OperatorWarningSink sink = OperatorWarningSink.handingOffTo(events::add);
    private final WriterGate gate = WriterGate.writerGate(Unit::unit);

    @Test
    void otherNodeDirectories_raiseOneWarningNamingBothBasesAndTheirSizes() throws Exception {
        var segments = root.resolve("stream-segments");
        var oldSegments = write(segments.resolve("node-old").resolve("segments").resolve("a.blk"),
                                1000);
        var oldWal = write(root.resolve("wal").resolve("node-old2").resolve("p0.wal"),
                           234);

        AbandonedStreamData.check(sink,
                                  segments.resolve(SELF),
                                  root.resolve("wal").resolve(SELF),
                                  SELF,
                                  gate);
        var warning = next();

        assertThat(warning.code()).isEqualTo(OperatorWarningCode.STREAM_DATA_ABANDONED);
        assertThat(warning.subject()).isEqualTo(SELF + "@" + segments.toAbsolutePath().normalize());
        assertThat(warning.message()).contains(segments.resolve("node-old").toAbsolutePath().normalize()
                                              + " (1000 bytes)")
                  .contains(root.resolve("wal").resolve("node-old2").toAbsolutePath().normalize() + " (234 bytes)")
                  .contains("Nothing was deleted or moved")
                  .contains("#1569");
        assertThat(events.poll(300, TimeUnit.MILLISECONDS)).isNull();
        assertThat(oldSegments).exists();
        assertThat(oldWal).exists();
        assertThat(segments.resolve(AbandonedStreamData.MARKER)).as("marker beside the data root").exists();
    }

    @Test
    void laterCleanBoot_withMarker_raisesTheClear_andDeletesTheMarker() throws Exception {
        var segments = root.resolve("stream-segments");
        var old = write(segments.resolve("node-old").resolve("a.blk"), 9);

        boot(segments);
        assertThat(next().code()).isEqualTo(OperatorWarningCode.STREAM_DATA_ABANDONED);
        Files.delete(old);
        Files.delete(old.getParent());
        boot(segments);
        var cleared = next();

        assertThat(cleared.code()).isEqualTo(OperatorWarningCode.STREAM_DATA_ABANDONED_CLEARED);
        assertThat(cleared.subject()).as("closes the warning of the node that raised it").isEqualTo(SELF + "@" + segments.toAbsolutePath().normalize());
        assertThat(segments.resolve(AbandonedStreamData.MARKER)).doesNotExist();
        boot(segments);
        assertNothingRaised();
    }

    /// v3046c ruling 2: the aggregator key is code + subject. Two nodes with one data-root path must not share it, or node B's clear closes
    /// node A's open warning. The clear of each boot names the node that warned, read from the marker.
    @Test
    void twoNodesOverOnePath_warnAndClearUnderTheirOwnSubjects() throws Exception {
        var segments = root.resolve("stream-segments");
        var old = write(segments.resolve("node-old").resolve("a.blk"), 9);

        bootAs(segments, "node-a");
        var warnedA = next();
        bootAs(segments, "node-b");
        var warnedB = next();

        assertThat(warnedA.subject()).isNotEqualTo(warnedB.subject()).startsWith("node-a@");
        Files.delete(old);
        Files.delete(old.getParent());
        bootAs(segments, "node-c");
        var clears = List.of(next().subject(), next().subject());

        assertThat(clears).containsExactlyInAnyOrder(warnedA.subject(), warnedB.subject());
        assertThat(clears).as("one clear per warning that may be open").doesNotHaveDuplicates();
    }

    /// v3046c ruling 1: a marker that cannot be written must not hide the warning; its text says so and the next boot raises no clear.
    @Test
    void unwritableMarker_stillRaisesTheWarning_sayingItWillNotClear_andNothingClearsLater() throws Exception {
        var segments = root.resolve("stream-segments");
        var old = write(segments.resolve("node-old").resolve("a.blk"), 9);

        Files.setPosixFilePermissions(segments, PosixFilePermissions.fromString("r-x------"));
        try {
            assumeFalse(Files.isWritable(segments), "running as a user that ignores permissions");
            boot(segments);
            var warning = next();

            assertThat(warning.code()).isEqualTo(OperatorWarningCode.STREAM_DATA_ABANDONED);
            assertThat(warning.message()).contains("could not be written").contains("will not clear automatically");
            assertThat(segments.resolve(AbandonedStreamData.MARKER)).doesNotExist();
        } finally {
            Files.setPosixFilePermissions(segments, PosixFilePermissions.fromString("rwx------"));
        }
        Files.delete(old);
        Files.delete(old.getParent());
        boot(segments);
        assertNothingRaised();
    }

    @Test
    void cleanBoot_withoutMarker_raisesNothing() throws Exception {
        var segments = root.resolve("stream-segments");

        write(segments.resolve(SELF).resolve("a.blk"), 9);
        boot(segments);
        assertNothingRaised();
        assertThat(segments.resolve(AbandonedStreamData.MARKER)).doesNotExist();
    }

    @Test
    void crashBetweenRaiseAndMarkerDelete_raisesTheClearOnceMore_andThenSettles() throws Exception {
        var segments = root.resolve("stream-segments");
        var marker = segments.resolve(AbandonedStreamData.MARKER);

        Files.createDirectories(segments);
        Files.writeString(marker, "node-gone\n");

        boot(segments);
        assertThat(next().code()).isEqualTo(OperatorWarningCode.STREAM_DATA_ABANDONED_CLEARED);
        assertThat(marker).doesNotExist();
        Files.writeString(marker, "node-gone\n");
        boot(segments);
        assertThat(next().code()).isEqualTo(OperatorWarningCode.STREAM_DATA_ABANDONED_CLEARED);
        boot(segments);
        assertNothingRaised();
    }

    /// v3046: a node restarted in place on its old disk while the rest of the cluster stays up gets the same warning (the check reads
    /// the disk only). Its text must be accurate there: it names the directories, says they are not read by THIS node, and
    /// ties "all of them" to a whole-cluster restart instead of asserting one.
    @Test
    void rollingRestartInPlace_warnsWithATextThatDoesNotClaimAWholeClusterRestart() throws Exception {
        var segments = root.resolve("stream-segments");

        write(segments.resolve("node-before-the-restart").resolve("a.blk"), 5);
        boot(segments);
        var message = next().message();

        assertThat(message).contains("node-before-the-restart")
                           .contains("NOT read by this node")
                           .contains("after a whole-cluster restart that is all of them")
                           .doesNotContain("After a whole-cluster restart stream records");
    }

    private void boot(Path segments) {
        bootAs(segments, SELF);
    }

    private void bootAs(Path segments, String id) {
        AbandonedStreamData.check(sink, segments.resolve(id), segments.resolve(id).resolve("wal"), id, gate);
    }

    private void assertNothingRaised() throws InterruptedException {
        assertThat(events.poll(300, TimeUnit.MILLISECONDS)).isNull();
    }

    @Test
    void bothBasesUnderOneRoot_reportEachDirectoryOnce() throws Exception {
        var segments = root.resolve("stream-segments");

        write(segments.resolve("node-old").resolve("a.blk"),
              7);
        AbandonedStreamData.check(sink, segments.resolve(SELF), segments.resolve(SELF), SELF, gate);
        var message = next().message();

        assertThat(message.split("node-old", -1)).as("one mention of the directory").hasSize(2);
    }

    @Test
    void regularFilesInTheRoot_areNotReported() throws Exception {
        var segments = root.resolve("stream-segments");

        write(segments.resolve(".encryption-enabled"), 3);
        write(segments.resolve("node-old").resolve("a.blk"),
              7);
        AbandonedStreamData.check(sink,
                                  segments.resolve(SELF),
                                  segments.resolve(SELF).resolve("wal"),
                                  SELF,
                                  gate);
        assertThat(next().message()).contains("node-old").doesNotContain(".encryption-enabled");
    }

    @Test
    void ownDirectoryOnly_raisesNoWarning() throws Exception {
        var segments = root.resolve("stream-segments");

        write(segments.resolve(SELF).resolve("segments").resolve("a.blk"),
              10);
        write(segments.resolve(SELF).resolve("wal").resolve("p0.wal"),
              10);
        AbandonedStreamData.check(sink,
                                  segments.resolve(SELF),
                                  segments.resolve(SELF).resolve("wal"),
                                  SELF,
                                  gate);
        assertNothingRaised();
    }

    @Test
    void missingRoot_raisesNoWarning() throws Exception {
        AbandonedStreamData.check(sink,
                                  root.resolve("absent").resolve(SELF),
                                  root.resolve("absent").resolve(SELF).resolve("wal"),
                                  SELF,
                                  gate);
        assertNothingRaised();
    }

    @Test
    void unreadableForeignDirectory_isReportedWithUnknownSize_andDoesNotThrow() throws Exception {
        var segments = root.resolve("stream-segments");
        var locked = segments.resolve("node-locked");

        write(locked.resolve("a.blk"), 5);
        Files.setPosixFilePermissions(locked, PosixFilePermissions.fromString("---------"));
        try {
            assumeFalse(Files.isReadable(locked), "running as a user that ignores permissions");
            AbandonedStreamData.check(sink,
                                      segments.resolve(SELF),
                                      segments.resolve(SELF).resolve("wal"),
                                      SELF,
                                      gate);
            var warning = next();

            assertThat(warning.code()).isEqualTo(OperatorWarningCode.STREAM_DATA_ABANDONED);
            assertThat(warning.message()).contains("node-locked (size unknown)");
        } finally {
            Files.setPosixFilePermissions(locked, PosixFilePermissions.fromString("rwx------"));
        }
    }

    @Test
    void unreadableRoot_doesNotThrowAndRaisesNoWarning() throws Exception {
        var segments = root.resolve("stream-segments");

        write(segments.resolve("node-old").resolve("a.blk"),
              5);
        Files.setPosixFilePermissions(segments, PosixFilePermissions.fromString("---------"));
        try {
            assumeFalse(Files.isReadable(segments), "running as a user that ignores permissions");
            AbandonedStreamData.check(sink,
                                      segments.resolve(SELF),
                                      segments.resolve(SELF).resolve("wal"),
                                      SELF,
                                      gate);
            assertNothingRaised();
        } finally {
            Files.setPosixFilePermissions(segments, PosixFilePermissions.fromString("rwx------"));
        }
    }

    @Test
    void cleanBootWithoutMarker_logsNoWarning() throws Exception {
        var segments = root.resolve("stream-segments");

        Files.createDirectories(segments);
        try (var capture = LogCapture.capture(AbandonedStreamData.class, Level.WARN, true)) {
            AbandonedStreamData.check(sink,
                                      segments.resolve(SELF),
                                      segments.resolve(SELF).resolve("wal"),
                                      SELF,
                                      gate);

            assertNothingRaised();
            assertThat(capture.messages()).as("WARN lines on a clean boot without a marker").isEmpty();
        }
    }

    /// #3923: a volume's id directory under an explicit WAL root stays empty until streams are keyed by the id, so an empty
    /// directory is no data, whatever its name.
    @Test
    void emptyDirectory_underAnExplicitWalRoot_isNotReported() throws Exception {
        Files.createDirectories(root.resolve("wal").resolve(STORAGE_ID));
        Files.createDirectories(root.resolve("wal").resolve("node-old"));
        bootWithExplicitWal();
        assertNothingRaised();
    }

    /// #3923: no test on the name. Any entry makes a directory data: a file, or only an empty directory.
    @Test
    void directoryWithAnyEntry_underAnExplicitWalRoot_isReported_whateverItsName() throws Exception {
        var wal = root.resolve("wal");

        write(wal.resolve(STORAGE_ID).resolve("p0.wal"), 12);
        write(wal.resolve(StorageIdentityLock.CLAIM_DIR).resolve(".mount-claim"), 0);
        Files.createDirectories(wal.resolve("node-old").resolve("orders"));
        bootWithExplicitWal();

        assertThat(next().message()).contains(STORAGE_ID + " (12 bytes)")
                  .contains(StorageIdentityLock.CLAIM_DIR + " (0 bytes)")
                  .contains("node-old (0 bytes)");
    }

    @Test
    void directoryThatCannotBeListed_underAnExplicitWalRoot_isReported() throws Exception {
        var locked = Files.createDirectories(root.resolve("wal").resolve(STORAGE_ID));

        Files.setPosixFilePermissions(locked, PosixFilePermissions.fromString("---------"));
        try {
            assumeFalse(Files.isReadable(locked), "running as a user that ignores permissions");
            bootWithExplicitWal();

            assertThat(next().message()).contains(STORAGE_ID + " (size unknown)");
        } finally {
            Files.setPosixFilePermissions(locked, PosixFilePermissions.fromString("rwx------"));
        }
    }

    @Test
    void claimDirectory_underTheVolumeRoot_isNotReported() throws Exception {
        var segments = root.resolve("stream-segments");

        write(segments.resolve(StorageIdentityLock.CLAIM_DIR).resolve(".mount-claim"), 40);
        boot(segments);
        assertNothingRaised();
    }

    /// The volume root skips the claim directory only: an empty directory of another NodeId there is still reported.
    @Test
    void emptyDirectory_underTheVolumeRoot_isReported() throws Exception {
        var segments = root.resolve("stream-segments");

        Files.createDirectories(segments.resolve("node-old"));
        boot(segments);

        assertThat(next().message()).contains("node-old (0 bytes)");
    }

    @Test
    void volumeRootThatIsAlsoTheWalRoot_skipsTheClaimDirectory_andReportsTheData() throws Exception {
        var shared = root.resolve("stream-segments");

        write(shared.resolve(StorageIdentityLock.CLAIM_DIR).resolve(".mount-claim"), 40);
        write(shared.resolve("node-old").resolve("p0.wal"), 5);
        AbandonedStreamData.check(sink, shared.resolve(SELF), shared.resolve(SELF), SELF, gate);

        assertThat(next().message()).contains("node-old (5 bytes)").doesNotContain(StorageIdentityLock.CLAIM_DIR);
    }

    /// #3923: a node without a storage id writes nothing to the volume, the marker included, and still reports the data.
    @Test
    void nodeWithoutAStorageId_reportsTheData_andWritesNoMarker() throws Exception {
        var segments = Files.createDirectories(root.resolve("stream-segments"));

        write(root.resolve("wal").resolve("node-old").resolve("p0.wal"), 7);
        AbandonedStreamData.checkWithoutStorageId(sink,
                                                  segments.resolve(SELF),
                                                  root.resolve("wal").resolve(SELF),
                                                  SELF);
        var warning = next();

        assertThat(warning.code()).isEqualTo(OperatorWarningCode.STREAM_DATA_ABANDONED);
        assertThat(warning.message()).contains("node-old (7 bytes)").contains("will not clear automatically");
        assertThat(segments).isEmptyDirectory();
    }

    /// #3923: a volume that was given up may belong to another process, so the marker is not written there; the data is still reported.
    @Test
    void closedGate_refusesTheMarkerWrite_andStillRaisesTheWarning() throws Exception {
        var segments = root.resolve("stream-segments");

        write(segments.resolve("node-old").resolve("a.blk"), 9);
        gate.close();
        boot(segments);
        var warning = next();

        assertThat(warning.code()).isEqualTo(OperatorWarningCode.STREAM_DATA_ABANDONED);
        assertThat(warning.message()).contains("Storage is closed to writers").contains("will not clear automatically");
        assertThat(namesIn(segments)).as("the volume is unchanged").containsExactly("node-old");
    }

    @Test
    void closedGate_leavesAnEarlierMarkerAsItWas_whenABootWouldAddItsId() throws Exception {
        var segments = root.resolve("stream-segments");

        write(segments.resolve("node-old").resolve("a.blk"), 9);
        bootAs(segments, "node-a");
        next();
        gate.close();
        bootAs(segments, "node-b");

        assertThat(next().message()).contains("Storage is closed to writers");
        assertThat(segments.resolve(AbandonedStreamData.MARKER)).hasContent("node-a");
    }

    @Test
    void closedGate_refusesTheMarkerDelete_soTheNextBootClearsAgain() throws Exception {
        var segments = Files.createDirectories(root.resolve("stream-segments"));

        Files.writeString(segments.resolve(AbandonedStreamData.MARKER), SELF + "\n");
        gate.close();
        try (var capture = LogCapture.capture(AbandonedStreamData.class, Level.WARN, true)) {
            boot(segments);

            assertThat(next().code()).isEqualTo(OperatorWarningCode.STREAM_DATA_ABANDONED_CLEARED);
            assertThat(capture.messages()).anySatisfy(line -> assertThat(line).contains("Cannot delete marker")
                                                                              .contains("Storage is closed to writers"));
        }
        assertThat(namesIn(segments)).as("the volume is unchanged").containsExactly(AbandonedStreamData.MARKER);
        assertThat(segments.resolve(AbandonedStreamData.MARKER)).hasContent(SELF);
    }

    private static List<String> namesIn(Path dir) throws IOException {
        try (var entries = Files.list(dir)) {
            return entries.map(entry -> entry.getFileName().toString())
                          .sorted()
                          .toList();
        }
    }

    private void bootWithExplicitWal() {
        AbandonedStreamData.check(sink,
                                  root.resolve("stream-segments").resolve(SELF),
                                  root.resolve("wal").resolve(SELF),
                                  SELF,
                                  gate);
    }

    private OperatorWarning next() throws InterruptedException {
        var warning = events.poll(5, TimeUnit.SECONDS);

        assertThat(warning).as("operator warning handed to the sink").isNotNull();

        return warning;
    }

    private static Path write(Path file, int bytes) throws IOException {
        Files.createDirectories(file.getParent());

        return Files.write(file, new byte[bytes]);
    }
}
