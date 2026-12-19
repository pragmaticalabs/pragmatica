package org.pragmatica.storage;

import java.io.IOException;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Result;
import org.pragmatica.testlogging.SourceWalk;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.pragmatica.lang.Option.some;
import static org.pragmatica.storage.AhseDiskGuardTest.CRITICAL;
import static org.pragmatica.storage.AhseDiskGuardTest.HARD_FLOOR;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;


/// #4197, C-STR-Q10: the guard at the write sites -- a storage instance's put and seal over a guarded local disk tier, the
/// tier's own put, and the write-ahead log -- and the one creation site of the seal's capability.
class AhseDiskGuardWiringTest {
    private static final String REF = "streams/orders/0/0-2";

    private static final byte[] BLOCK = "sealed block bytes, sixty-four of them at most, for the guard..".getBytes(StandardCharsets.UTF_8);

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
        private static final Pattern CREATION = Pattern.compile("new\\s+(AhseDiskGuard\\s*\\.\\s*)?ReclaimProgress\\s*\\(");

        private static final Path SOURCES = Path.of("src/main/java/org/pragmatica/storage");

        /// C-STR-Q10 enforcer: the seal's capability has one package-private constructor and is created in exactly one
        /// place, the seal in StorageInstance.java. Grep-based, because storage has no ArchUnit.
        @Test
        void reclaimProgress_isCreatedOnlyBySeal() throws IOException {
            var constructors = AhseDiskGuard.ReclaimProgress.class.getDeclaredConstructors();

            assertThat(constructors).hasSize(1);
            assertThat(constructors[0].getModifiers() & (Modifier.PUBLIC | Modifier.PROTECTED | Modifier.PRIVATE)).as("package-private")
                      .isZero();
            List<String> sites;

            try (Stream<Path> files = Files.list(SOURCES)) {
                sites = files.filter(path -> path.toString()
                                                 .endsWith(".java"))
                             .flatMap(AhseDiskGuardWiringTest.Capability::creationSites)
                             .toList();
            }

            assertThat(sites).hasSize(1);
            assertThat(sites.getFirst()).startsWith("StorageInstance.java:");
            var instance = Result.lift(() -> Files.readAllLines(SOURCES.resolve("StorageInstance.java"))).unwrap();
            var siteLine = Integer.parseInt(sites.getFirst().split(":") [1]) - 1;
            var sealLine = IntStream.range(0,
                                           instance.size())
                                    .filter(i -> instance.get(i)
                                                         .contains("public Promise<BlockId> seal("))
                                    .toArray();

            assertThat(sealLine).as("DefaultStorageInstance#seal").hasSize(1);
            assertThat(siteLine - sealLine[0]).as("the creation sits in the body of seal").isBetween(1, 6);
        }

        private static Stream<String> creationSites(Path file) {
            var lines = Result.lift(() -> Files.readAllLines(file)).unwrap();

            return IntStream.range(0,
                                   lines.size())
                            .filter(i -> CREATION.matcher(lines.get(i)).find())
                            .mapToObj(i -> file.getFileName() + ":" + (i + 1) + ":" + lines.get(i)
                                                                                           .strip());
        }
    }
}
