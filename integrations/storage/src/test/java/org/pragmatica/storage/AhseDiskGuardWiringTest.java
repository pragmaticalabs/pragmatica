package org.pragmatica.storage;

import java.io.IOException;
import java.lang.reflect.Modifier;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.FileOps;
import org.pragmatica.testlogging.SourceWalk;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;
import static org.pragmatica.lang.Unit.unit;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.pragmatica.storage.AhseDiskGuardTest.CRITICAL;
import static org.pragmatica.storage.AhseDiskGuardTest.HARD_FLOOR;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;


/// #4197, C-STR-Q10: the guard at the write sites -- a storage instance's put and seal over a guarded local disk tier, the
/// tier's own put, and the write-ahead log -- and the one creation site of the seal's capability.
class AhseDiskGuardWiringTest {
    private static final String REF = "streams/orders/0/0-2";

    private static final byte[] BLOCK = "sealed block bytes, sixty-four of them at most, for the guard..".getBytes(StandardCharsets.UTF_8);

    private static final AnchorName ANCHOR_NAME = AnchorName.anchorName("main").unwrap();

    private static final byte[] WAL_PAYLOAD = new byte[500];

    @TempDir
    Path dir;

    private static boolean isStorageFull(Cause cause) {
        return cause instanceof StorageError.StorageFull || cause.source()
                                                                 .map(AhseDiskGuardWiringTest::isStorageFull)
                                                                 .or(false);
    }

    private static Cause failureOf(Result<?> result) {
        return result.fold(cause -> cause, _ -> fail("expected a refusal"));
    }

    private LocalDiskTier guardedDisk(AhseDiskGuard guard) {
        return LocalDiskTier.localDiskTier(dir.resolve("blocks"),
                                           1 << 20,
                                           guard)
                            .unwrap();
    }

    private StorageInstance storageOn(StorageTier tier) {
        return StorageInstance.storageInstance("streams",
                                               List.of(tier),
                                               MetadataStore.inMemoryMetadataStore("streams"),
                                               WritePolicy.WRITE_THROUGH,
                                               some(dir.resolve("logs")));
    }

    private static StorageTier encrypted(LocalDiskTier disk) {
        var encryptor = BlockEncryptor.aesGcm(new byte[32], "k1").unwrap();
        var keyring = EncryptionKeyring.encryptionKeyring(Map.of("k1", encryptor), "k1").unwrap();

        return EncryptingStorageTier.wrap(disk, keyring);
    }

    private static AppendLog logWithRecords(StorageInstance storage) {
        var wal = storage.openLog("orders/0").unwrap();

        IntStream.range(0, 3).forEach(i -> wal.append(i,
                                                      new byte[]{(byte) i},
                                                      1L)
                                              .await()
                                              .onFailure(cause -> fail(cause.message())));

        return wal;
    }

    private List<Path> filesUnder(Path root) throws IOException {
        if (!Files.exists(root)) {
            return List.of();
        }

        return SourceWalk.files(root);
    }

    @Nested
    class Seal {
        /// Must-fail (i): below the critical watermark an ordinary put is refused retryably, while a seal at the same free
        /// space writes its block into the band and advances the log's seal bound.
        @Test
        void put_belowCritical_isStorageFullWhileSealAtTheSameSpaceSucceeds() {
            var guard = new AhseDiskGuardTest.Volume(CRITICAL + 10).guard();
            var storage = storageOn(guardedDisk(guard));
            var wal = logWithRecords(storage);
            var refused = failureOf(storage.put(BLOCK).await());

            assertThat(isStorageFull(refused)).as(refused.message()).isTrue();
            assertThat(refused.isTransient()).isTrue();
            storage.seal(wal, 0, 2, REF, BLOCK).await().onFailure(cause -> fail(cause.message()));
            assertThat(wal.sealedThrough()).isEqualTo(2L);
        }

        /// The seal's band survives the encrypting wrapper: below critical, over an encrypted guarded disk tier, an ordinary
        /// put is refused with no file written while a seal's put is admitted into the band.
        @Test
        void put_throughEncryptedDiskBelowCritical_isRefusedWithNoFileWhileSealIsAdmitted() throws IOException {
            var guard = new AhseDiskGuardTest.Volume(CRITICAL + 10).guard();
            var storage = storageOn(encrypted(guardedDisk(guard)));
            var wal = logWithRecords(storage);
            var refused = failureOf(storage.put(BLOCK).await());

            assertThat(isStorageFull(refused)).as(refused.message()).isTrue();
            assertThat(filesUnder(dir.resolve("blocks"))).as("files under the tier").isEmpty();
            storage.seal(wal, 0, 2, REF, BLOCK).await().onFailure(cause -> fail(cause.message()));
            assertThat(wal.sealedThrough()).isEqualTo(2L);
            assertThat(filesUnder(dir.resolve("blocks"))).as("the seal's block").isNotEmpty();
        }

        /// The anchor that lets space be freed is written below the critical watermark, where an ordinary anchor is refused.
        @Test
        void putReclaimAnchor_belowCritical_isWrittenWhereAnOrdinaryAnchorIsRefused() {
            assertReclaimAnchorWritten(storageOn(guardedDisk(new AhseDiskGuardTest.Volume(CRITICAL + 10).guard())));
        }

        @Test
        void putReclaimAnchor_throughEncryptedDiskBelowCritical_isWrittenWhereAnOrdinaryAnchorIsRefused() {
            assertReclaimAnchorWritten(storageOn(encrypted(guardedDisk(new AhseDiskGuardTest.Volume(CRITICAL + 10).guard()))));
        }

        @Test
        void putReclaimAnchor_belowHardFloor_isRefusedWithNoFile() throws IOException {
            var storage = storageOn(guardedDisk(new AhseDiskGuardTest.Volume(HARD_FLOOR + 10).guard()));
            var refused = failureOf(storage.putReclaimAnchor(ANCHOR_NAME, 0, BLOCK).await());

            assertThat(isStorageFull(refused)).as(refused.message()).isTrue();
            assertThat(filesUnder(dir.resolve("blocks"))).as("files under the tier").isEmpty();
        }

        private static void assertReclaimAnchorWritten(StorageInstance storage) {
            var refused = failureOf(storage.putAnchor(ANCHOR_NAME, 0, BLOCK).await());

            assertThat(isStorageFull(refused)).as(refused.message()).isTrue();
            storage.putReclaimAnchor(ANCHOR_NAME, 0, BLOCK).await().onFailure(cause -> fail(cause.message()));
            assertThat(storage.latestAnchor(ANCHOR_NAME).await().unwrap().isPresent()).isTrue();
        }

        /// The private (cursor-commit) put is an ordinary write: below critical it is refused retryably, as the public put is,
        /// and writes no file -- it must not be handed the seal's capability (#4211 F3).
        @Test
        void privatePut_belowCritical_isStorageFullWithNoFile() throws IOException {
            var guard = new AhseDiskGuardTest.Volume(CRITICAL + 10).guard();
            var storage = storageOn(guardedDisk(guard));
            var refused = failureOf(storage.putRef("cursors/g/orders/0", BLOCK, TierScope.PRIVATE).await());

            assertThat(isStorageFull(refused)).as(refused.message()).isTrue();
            assertThat(refused.isTransient()).isTrue();
            assertThat(filesUnder(dir.resolve("blocks"))).as("files under the tier").isEmpty();
        }

        /// Must-fail (iii): a seal that would go below the hard floor is refused whole -- no block file and no partial
        /// file under the tier, and the log's seal bound does not move.
        @Test
        void seal_belowHardFloor_isRefusedWholeWithNoBlockOrPartialFile() throws IOException {
            var guard = new AhseDiskGuardTest.Volume(HARD_FLOOR + 10).guard();
            var storage = storageOn(guardedDisk(guard));
            var wal = logWithRecords(storage);
            var refused = failureOf(storage.seal(wal, 0, 2, REF, BLOCK).await());

            assertThat(isStorageFull(refused)).as(refused.message()).isTrue();
            assertThat(refused.isTransient()).isTrue();
            assertThat(filesUnder(dir.resolve("blocks"))).as("files under the tier").isEmpty();
            assertThat(wal.sealedThrough()).isEqualTo(-1L);
        }
    }

    @Nested
    class Tier {
        /// C-D9-PORT-1: a refused put committed nothing -- no file, and no bytes taken from the tier's cap.
        @Test
        void put_refused_leavesNoFileAndNoCapReservation() throws IOException {
            var disk = guardedDisk(new AhseDiskGuardTest.Volume(CRITICAL).guard());
            var id = BlockId.blockId(BLOCK).unwrap();

            assertThat(isStorageFull(failureOf(disk.put(id, BLOCK).await()))).isTrue();
            assertThat(failureOf(disk.putAnchor(AnchorName.anchorName("main").unwrap(),
                                                0,
                                                BLOCK).await())).isInstanceOf(StorageError.StorageFull.class);
            assertThat(filesUnder(dir.resolve("blocks"))).isEmpty();
            assertThat(disk.usedBytes()).isZero();
        }
    }

    /// #4211 F2: a write that fails after the guard admitted it gives its bytes back, at every write site. The volume has
    /// room for one write above the critical watermark and not for two, so a leaked reservation refuses the next write of
    /// the same size with no new reading (the clock does not move).
    @Nested
    class ReleaseOnFailure {
        private static final long ROOM = 10;

        private final AtomicBoolean writerFails = new AtomicBoolean(true);

        private AhseDiskGuard guardWithRoomFor(long bytes) {
            return new AhseDiskGuardTest.Volume(CRITICAL + bytes + ROOM).guard();
        }

        private LocalDiskTier tierWithInjectedWriter(AhseDiskGuard guard, long capBytes) {
            return LocalDiskTier.localDiskTier(dir.resolve("blocks"),
                                               capBytes,
                                               timeSpan(30).seconds(),
                                               none(),
                                               some(this::injectedWrite),
                                               none(),
                                               _ -> unit(),
                                               guard)
                                .unwrap();
        }

        private Result<Unit> injectedWrite(Path partial, byte[] bytes) {
            return writerFails.get()
                   ? StorageError.WriteError.writeError("injected").result()
                   : FileOps.writeBytesForced(partial, bytes);
        }

        private static void assertNextAdmitted(AhseDiskGuard guard, long bytes) {
            assertThat(guard.admit(AhseDiskGuard.NORMAL, bytes).isSuccess()).as("the next write of the same size is admitted").isTrue();
        }

        @Test
        void tierPut_whoseWriteFails_givesItsReservationBack() {
            var guard = guardWithRoomFor(BLOCK.length);
            var tier = tierWithInjectedWriter(guard, 1 << 20);
            var id = BlockId.blockId(BLOCK).unwrap();

            assertThat(failureOf(tier.put(id, BLOCK).await())).isInstanceOf(StorageError.WriteError.class);
            writerFails.set(false);
            assertThat(tier.put(id, BLOCK).await().isSuccess()).as("the next put is admitted and written").isTrue();
        }

        @Test
        void tierPut_refusedByTheCapAfterAdmission_givesItsReservationBack() {
            var guard = guardWithRoomFor(BLOCK.length);
            var tier = tierWithInjectedWriter(guard, BLOCK.length - 1L);
            var id = BlockId.blockId(BLOCK).unwrap();

            assertThat(failureOf(tier.put(id, BLOCK).await())).isInstanceOf(StorageError.TierFull.class);
            assertNextAdmitted(guard, BLOCK.length);
        }

        @Test
        void putAnchor_whoseWriteFails_givesItsReservationBack() {
            var guard = guardWithRoomFor(BLOCK.length);
            var tier = tierWithInjectedWriter(guard, 1 << 20);
            var name = AnchorName.anchorName("main").unwrap();

            assertThat(failureOf(tier.putAnchor(name, 0, BLOCK).await())).isInstanceOf(StorageError.WriteError.class);
            writerFails.set(false);
            assertThat(tier.putAnchor(name, 0, BLOCK).await().isSuccess()).as("the next anchor put is admitted and written").isTrue();
        }

        @Test
        void walWrite_whoseFrameWriteFails_givesItsReservationBack() throws Exception {
            var guard = guardWithRoomFor(WAL_PAYLOAD.length + 24);
            var wal = AppendLog.open(dir.resolve("p.log")).unwrap().withDiskGuard(guard);

            channelOf(wal).close();
            var failed = failureOf(wal.write(0, WAL_PAYLOAD, 1L));

            assertThat(failed).as("the frame write was attempted: not a refusal").isNotInstanceOf(StorageError.StorageFull.class);
            assertThat(wal.failStopped()).as("control: the frame write failed after admission").isTrue();
            assertNextAdmitted(guard, WAL_PAYLOAD.length + 24L);
        }

        @Test
        void walAttributedWrite_whoseFrameWriteFails_givesItsReservationBack() throws Exception {
            var key = AppendLog.EpochKey.epochKey("1").unwrap();
            var sidecar = EpochHistory.encode(List.of(new AppendLog.EpochStart(key, 0))).length;
            var guard = guardWithRoomFor(WAL_PAYLOAD.length + 24 + sidecar);
            var wal = AppendLog.open(dir.resolve("p.log")).unwrap().withDiskGuard(guard);

            channelOf(wal).close();
            var failed = failureOf(wal.write(0, WAL_PAYLOAD, 1L, key, (later, earlier) -> true));

            assertThat(failed).as("the frame write was attempted: not a refusal").isNotInstanceOf(StorageError.StorageFull.class);
            assertThat(wal.failStopped()).as("control: the frame write failed after admission").isTrue();
            assertNextAdmitted(guard, WAL_PAYLOAD.length + 24L + sidecar);
        }

        private static FileChannel channelOf(AppendLog wal) throws ReflectiveOperationException {
            var field = AppendLog.class.getDeclaredField("channel");

            field.setAccessible(true);
            return (FileChannel) field.get(wal);
        }
    }

    @Nested
    class Wal {
        /// The plan's failing input: a guard below critical, then a write. It is refused retryably, the log is NOT
        /// fail-stopped, and the same offset is written once there is room.
        @Test
        void write_belowCritical_isStorageFullWithoutFailStopAndWritableOnceThereIsRoom() {
            var volume = new AhseDiskGuardTest.Volume(CRITICAL);
            var wal = AppendLog.open(dir.resolve("p.log")).unwrap().withDiskGuard(volume.guard());
            var payload = "record".getBytes(StandardCharsets.UTF_8);
            var refused = failureOf(wal.write(0, payload, 1L));

            assertThat(refused).isInstanceOf(StorageError.StorageFull.class);
            assertThat(refused.isTransient()).isTrue();
            assertThat(wal.failStopped()).isFalse();
            volume.change(1 << 20);
            assertThat(wal.write(0, payload, 1L).isSuccess()).isTrue();
            wal.append(1, payload, 1L).await().onFailure(cause -> fail(cause.message()));
            assertThat(wal.failStopped()).isFalse();
            wal.close();
        }
    }

    @Nested
    class Capability {
        /// A creation of the capability: a `new` (the name possibly qualified, the pieces possibly on separate lines), a
        /// constructor reference, or a class literal (the way a reflective creation names it).
        private static final Pattern CREATION = Pattern.compile("new\\s+(\\w+\\s*\\.\\s*)*ReclaimProgress\\s*\\(|ReclaimProgress\\s*::\\s*new|ReclaimProgress\\s*\\.\\s*class");

        /// The module's root is two levels above the module directory the tests run in.
        private static final Path REPOSITORY = Path.of("../..");

        private static final Path INSTANCE = Path.of("src/main/java/org/pragmatica/storage/StorageInstance.java");

        /// The detector sees every form of creation the enforcer must catch, and nothing it must not.
        @Test
        void creationPattern_seesNewReferenceSplitAndQualifiedForms_andNothingElse() {
            assertThat(CREATION.matcher("new AhseDiskGuard.ReclaimProgress()").find()).isTrue();
            assertThat(CREATION.matcher("new ReclaimProgress ()").find()).isTrue();
            assertThat(CREATION.matcher("new AhseDiskGuard\n        .ReclaimProgress()").find()).as("split across lines").isTrue();
            assertThat(CREATION.matcher("new\n  org.pragmatica.storage.AhseDiskGuard.ReclaimProgress()").find()).as("qualified").isTrue();
            assertThat(CREATION.matcher("Supplier<WriteClass> s = AhseDiskGuard.ReclaimProgress::new;").find()).as("reference").isTrue();
            assertThat(CREATION.matcher("ReclaimProgress\n   ::new").find()).as("reference, split").isTrue();
            assertThat(CREATION.matcher("var c = AhseDiskGuard.ReclaimProgress.class;").find()).as("class literal").isTrue();
            assertThat(CREATION.matcher("case ReclaimProgress _ -> watermarks.hardFloorBytes();").find()).isFalse();
            assertThat(CREATION.matcher("ReclaimProgress() {}").find()).isFalse();
        }

        /// Enforcer: the reclaim capability has one package-private constructor and is created in exactly two places of
        /// StorageInstance.java, the seal and the anchor write that lets a seal truncate and retention delete. The method
        /// keeps its name because the push gate runs it by that name. Grep-based, because storage has no ArchUnit: the whole
        /// text of every main source of the repository is matched (not line by line), so a split `new`, a constructor reference and
        /// same-package code in another module's main sources are all seen.
        @Test
        void reclaimProgress_isCreatedOnlyBySeal() throws IOException {
            var constructors = AhseDiskGuard.ReclaimProgress.class.getDeclaredConstructors();

            assertThat(constructors).hasSize(1);
            assertThat(constructors[0].getModifiers() & (Modifier.PUBLIC | Modifier.PROTECTED | Modifier.PRIVATE)).as("package-private")
                      .isZero();
            var sites = mainSources().stream().flatMap(Capability::creationSites).toList();

            assertThat(sites).hasSize(2);
            assertThat(sites).allMatch(site -> site.startsWith("StorageInstance.java:"));
            assertCreatedIn("public Promise<BlockId> seal(", sites.getFirst());
            assertCreatedIn("public Promise<Unit> putReclaimAnchor(", sites.getLast());
        }

        /// The capability is only as narrow as the callers of the method that carries it: one main source outside the storage
        /// module writes a reclaim anchor, the partition storage, for its seal, its retention, its restart and its open. Any other
        /// anchor written this way would use the room the next seal needs.
        @Test
        void putReclaimAnchor_isCalledOnlyByThePartitionStorage() throws IOException {
            var call = Pattern.compile("(\\.|::)\\s*putReclaimAnchor\\b");
            var sites = mainSources().stream().flatMap(file -> creationSites(call, file)).toList();

            assertThat(sites).hasSize(1);
            assertThat(sites.getFirst()).startsWith("AhsePartitionStorage.java:");
        }

        private static List<Path> mainSources() throws IOException {
            assertThat(REPOSITORY.resolve("integrations/storage")).as("the repository root is found").isDirectory();
            var mainSources = SourceWalk.files(REPOSITORY)
                                        .stream()
                                        .filter(path -> path.toString().endsWith(".java"))
                                        .filter(path -> path.toString().replace('\\', '/').contains("/src/main/java/"))
                                        .toList();

            assertThat(mainSources).as("main sources walked").hasSizeGreaterThan(100);

            return mainSources;
        }

        /// `site` lies in the body of the one method of StorageInstance.java that `signature` opens.
        private static void assertCreatedIn(String signature, String site) {
            var instance = Result.lift(() -> Files.readString(INSTANCE)).unwrap();
            var methodOffset = instance.indexOf(signature);

            assertThat(methodOffset).as(signature).isNotNegative();
            assertThat(instance.indexOf(signature, methodOffset + 1)).as("one %s", signature).isNegative();
            assertThat(linesBetween(instance, methodOffset, Integer.parseInt(site.split(":") [2]))).as("the creation sits in the body of %s", signature)
                      .isBetween(1L, 6L);
        }

        /// The log's capability ([AhseDiskGuard.LogRewrite], #4212) has one package-private constructor and one creation site, in
        /// AppendLog.java.
        @Test
        void logRewrite_isCreatedOnlyByAppendLog() throws IOException {
            var constructors = AhseDiskGuard.LogRewrite.class.getDeclaredConstructors();
            var creation = Pattern.compile(CREATION.pattern().replace("ReclaimProgress", "LogRewrite"));

            assertThat(constructors).hasSize(1);
            assertThat(constructors[0].getModifiers() & (Modifier.PUBLIC | Modifier.PROTECTED | Modifier.PRIVATE)).as("package-private")
                      .isZero();
            assertThat(creation.matcher("new AhseDiskGuard.LogRewrite()").find()).as("control: the detector sees a creation").isTrue();
            var sites = SourceWalk.files(REPOSITORY)
                                  .stream()
                                  .filter(path -> path.toString().endsWith(".java"))
                                  .filter(path -> path.toString().replace('\\', '/').contains("/src/main/java/"))
                                  .flatMap(path -> creationSites(creation, path))
                                  .toList();

            assertThat(sites).hasSize(1);
            assertThat(sites.getFirst()).startsWith("AppendLog.java:");
        }

        private static long linesBetween(String text, int from, int to) {
            return text.substring(from, to).chars().filter(c -> c == '\n').count();
        }

        /// `file:line:offset` of every creation in `file`.
        private static Stream<String> creationSites(Path file) {
            return creationSites(CREATION, file);
        }

        private static Stream<String> creationSites(Pattern creation, Path file) {
            var text = Result.lift(() -> new String(Files.readAllBytes(file), StandardCharsets.UTF_8)).unwrap();

            return creation.matcher(text)
                           .results()
                           .map(match -> file.getFileName() + ":" + (linesBetween(text, 0, match.start()) + 1) + ":" + match.start());
        }
    }
}
