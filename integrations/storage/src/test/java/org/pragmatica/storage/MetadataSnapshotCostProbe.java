package org.pragmatica.storage;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.IntConsumer;
import java.util.function.Supplier;

import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.AnnotatedElementContext;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.io.TempDirFactory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;

/// #4419 cost measurement, not a gate: what it costs to make a confirmed upload's metadata durable by a metadata snapshot.
///
/// 1. One snapshot (`SnapshotManager.snapshotNow`, the production write path) at 1k, 10k and 100k blocks: time and bytes.
/// 2. Uploads per second through the content store with 1 and 32 callers, on the same metadata sizes. Arm `today`: an upload
///    resolves when its bytes and in-memory metadata are written. Arm `durable`: it then waits for a snapshot that began after
///    its last metadata write ([SharedSnapshot]). Arms are INTERLEAVED, so load drift on a shared host lands on both alike.
///
/// The periodic snapshot of a running node is in neither arm. The working directory is under `target`, not the system
/// temporary directory, which may be memory-backed and would make every force free.
///
/// Excluded from the normal suite by its tag and its name. Run with
/// `-Dtest=MetadataSnapshotCostProbe -Dsurefire.excludedGroups=`.
@Tag("Benchmark")
class MetadataSnapshotCostProbe {
    private static final long WARMUP_NANOS = 5_000_000_000L;
    private static final int WARMUP_MINIMUM = 20;
    private static final int SAMPLES = 40;
    private static final int ROUNDS = 5;
    private static final int UPLOAD_BYTES = 64 * 1024;
    private static final Namespace NAMESPACE = Namespace.namespace("default").unwrap();

    @TempDir(factory = UnderTarget.class)
    Path dir;

    @BeforeAll
    static void describeHost() throws IOException {
        var target = Files.createDirectories(Path.of("target"));
        var cpuInfo = Path.of("/proc/cpuinfo");
        var cpu = Files.isReadable(cpuInfo)
                  ? Files.readAllLines(cpuInfo).stream().filter(line -> line.startsWith("model name")).findFirst().orElse("unknown")
                  : System.getProperty("os.arch");

        report("host cpus=%d cpu=%s filesystem=%s java=%s maxHeapMiB=%d",
               Runtime.getRuntime().availableProcessors(),
               cpu,
               Files.getFileStore(target).type(),
               Runtime.version(),
               Runtime.getRuntime().maxMemory() >> 20);
    }

    /// `SEGMENTS`: every block is named by one ref, as sealed stream segments are. `OBJECTS`: a small named upload is four
    /// blocks (content, manifest, entry, name binding) and two refs.
    enum Profile {
        SEGMENTS,
        OBJECTS
    }

    @Test
    void oneSnapshot() throws IOException {
        for (var blocks : new int[]{1_000, 10_000, 100_000}) {
            for (var profile : Profile.values()) {
                measureSnapshot(profile, blocks);
            }
        }
    }

    @Test
    void uploadsAt1kBlocks() {
        measureUploads(1_000, 1, 200);
        measureUploads(1_000, 32, 640);
    }

    @Test
    void uploadsAt10kBlocks() {
        measureUploads(10_000, 1, 200);
        measureUploads(10_000, 32, 640);
    }

    @Test
    void uploadsAt100kBlocks() {
        measureUploads(100_000, 1, 100);
        measureUploads(100_000, 32, 640);
    }

    private void measureSnapshot(Profile profile, int blocks) throws IOException {
        var store = populated(profile, blocks);
        var path = dir.resolve("snapshots-" + profile + "-" + blocks);
        var snapshots = SnapshotManager.snapshotManager(store, SnapshotConfig.snapshotConfig(path, "node-1"));
        var started = System.nanoTime();

        for (var i = 0; i < WARMUP_MINIMUM || System.nanoTime() - started < WARMUP_NANOS; i++) {
            timedSnapshot(store, snapshots);
            timedInMemoryPart(store);
        }

        var total = new ArrayList<Double>();
        var inMemory = new ArrayList<Double>();

        for (var i = 0; i < SAMPLES; i++) {
            total.add(timedSnapshot(store, snapshots));
            inMemory.add(timedInMemoryPart(store));
        }

        report("snapshot profile=%s blocks=%d refs=%d samples=%d ms: min=%.2f median=%.2f p90=%.2f max=%.2f | in-memory part median=%.2f | fileBytes=%d directoryBytes=%d",
               profile,
               blocks,
               store.listAllRefs().size(),
               SAMPLES,
               quantile(total, 0),
               quantile(total, 0.5),
               quantile(total, 0.9),
               quantile(total, 1),
               quantile(inMemory, 0.5),
               newestSnapshotBytes(path),
               directoryBytes(path));
    }

    private void measureUploads(int blocks, int callers, int uploads) {
        var today = new ArrayList<Double>();
        var durable = new ArrayList<Double>();

        uploadsPerSecond("warmup", false, blocks, callers, uploads);
        uploadsPerSecond("warmup", true, blocks, callers, uploads);

        for (var round = 0; round < ROUNDS; round++) {
            today.add(uploadsPerSecond("round-" + round, false, blocks, callers, uploads));
            durable.add(uploadsPerSecond("round-" + round, true, blocks, callers, uploads));
        }

        report("uploads-summary blocks=%d callers=%d rounds=%d uploads/s today: min=%.1f median=%.1f max=%.1f | durable: min=%.1f median=%.1f max=%.1f | ratio of medians=%.3f",
               blocks,
               callers,
               ROUNDS,
               quantile(today, 0),
               quantile(today, 0.5),
               quantile(today, 1),
               quantile(durable, 0),
               quantile(durable, 0.5),
               quantile(durable, 1),
               quantile(durable, 0.5) / quantile(today, 0.5));
    }

    private double uploadsPerSecond(String round, boolean durable, int blocks, int callers, int uploads) {
        var root = dir.resolve(callers + "-callers-" + round + (durable ? "-durable" : "-today"));
        var store = populated(Profile.OBJECTS, blocks);
        var disk = LocalDiskTier.localDiskTier(root.resolve("blocks"), Long.MAX_VALUE).unwrap();
        var storage = StorageInstance.storageInstance("snapshot-cost", List.of(MemoryTier.memoryTier(64L << 20), disk), store);
        var contents = ContentStore.contentStore(storage, ContentStoreConfig.contentStoreConfig()).unwrap();
        var snapshots = SnapshotManager.snapshotManager(store, SnapshotConfig.snapshotConfig(root.resolve("snapshots"), "node-1"));
        var shared = new SharedSnapshot(() -> snapshots.snapshotNow().mapToUnit());
        var refsBefore = store.listAllRefs().size();
        var latencies = new AtomicLong();
        var started = System.nanoTime();

        runCallers(callers, uploads, index -> latencies.addAndGet(timedUpload(contents, durable, shared, index)));

        var elapsed = System.nanoTime() - started;
        var rate = uploads / (elapsed / 1e9);

        if (durable) {
            assertThat(snapshots.restoreFromLatest().unwrap().unwrap().refs()).as("every confirmed upload is in the newest snapshot on disk")
                                                                             .hasSize(refsBefore + uploads);
        }

        report("uploads %s arm=%s blocks=%d->%d callers=%d uploads=%d ms=%.1f uploads/s=%.1f meanLatencyMs=%.2f snapshots=%d meanSnapshotMs=%.2f",
               round,
               durable ? "durable" : "today",
               blocks,
               store.listAllLifecycles().size(),
               callers,
               uploads,
               elapsed / 1e6,
               rate,
               latencies.get() / 1e6 / uploads,
               shared.taken(),
               shared.meanMillis());

        return rate;
    }

    private static long timedUpload(ContentStore contents, boolean durable, SharedSnapshot shared, int index) {
        var started = System.nanoTime();
        var stored = ContentFixture.upload(contents,
                                           ObjectSpec.objectSpec("application/octet-stream"),
                                           ContentFixture.payload(UPLOAD_BYTES, System.nanoTime() ^ index),
                                           UPLOAD_BYTES);
        var confirmed = durable
                        ? stored.flatMap(_ -> shared.persist())
                        : stored.mapToUnit();

        confirmed.await().unwrap();

        return System.nanoTime() - started;
    }

    /// `callers` virtual threads take upload numbers from one counter until `uploads` are done; a failed upload fails the run.
    @Contract
    private static void runCallers(int callers, int uploads, IntConsumer upload) {
        var next = new AtomicInteger();
        var failure = new AtomicReference<Throwable>();
        var threads = new ArrayList<Thread>();

        for (var caller = 0; caller < callers; caller++) {
            threads.add(Thread.ofVirtual()
                              .uncaughtExceptionHandler((_, thrown) -> failure.compareAndSet(null, thrown))
                              .start(() -> takeUploads(next, uploads, upload)));
        }

        threads.forEach(MetadataSnapshotCostProbe::join);
        assertThat(failure.get()).as("no upload failed").isNull();
    }

    private static void takeUploads(AtomicInteger next, int uploads, IntConsumer upload) {
        for (var index = next.getAndIncrement(); index < uploads; index = next.getAndIncrement()) {
            upload.accept(index);
        }
    }

    private static void join(Thread thread) {
        Result.lift(() -> thread.join()).unwrap();
    }

    /// One metadata change first, so every sample has its own epoch and writes its own file, as a real mutation does.
    private static double timedSnapshot(MetadataStore store, SnapshotManager snapshots) {
        store.listAllRefs().entrySet().stream().findFirst().ifPresent(ref -> store.putRef(ref.getKey(), ref.getValue()));

        var started = System.nanoTime();

        snapshots.snapshotNow().unwrap();

        return (System.nanoTime() - started) / 1e6;
    }

    /// The share of a snapshot that is not disk: capture, render with its hash, encode, read back, each once as
    /// the production path does.
    private static double timedInMemoryPart(MetadataStore store) {
        var started = System.nanoTime();
        var epoch = store.currentEpoch();
        var lifecycles = store.listAllLifecycles();
        var refs = store.listAllRefs();
        var body = MetadataSnapshot.render(epoch, lifecycles, refs);
        var snapshot = new MetadataSnapshot(epoch, System.currentTimeMillis(), "node-1", lifecycles, refs, body.hash());
        var readsBack = SnapshotReadBack.matches(snapshot, DefaultSnapshotManager.serializeBody(snapshot, body));
        var elapsed = (System.nanoTime() - started) / 1e6;

        assertThat(readsBack).isTrue();

        return elapsed;
    }

    private static MetadataStore populated(Profile profile, int blocks) {
        var store = MetadataStore.inMemoryMetadataStore("snapshot-cost");
        var lifecycles = new ArrayList<BlockLifecycle>(blocks);
        var refs = new LinkedHashMap<String, BlockId>();
        var now = System.currentTimeMillis();

        for (var i = 0; i < blocks; i++) {
            var id = BlockId.blockId(("block-" + i).getBytes(StandardCharsets.UTF_8)).unwrap();

            lifecycles.add(BlockLifecycle.blockLifecycle(id, Set.of(TierLevel.LOCAL_DISK), 1, now - i, now - 2L * i, i % 50));
            refOf(profile, i).onPresent(name -> refs.put(name, id));
        }

        store.restoreLifecycles(lifecycles);
        store.restoreRefs(Map.copyOf(refs));

        return store;
    }

    private static Option<String> refOf(Profile profile, int index) {
        return switch (profile) {
            case SEGMENTS -> some("streams/orders-created/" + index % 16 + "/" + 1000L * index + "-" + (1000L * index + 999));
            case OBJECTS -> switch (index % 4) {
                case 0 -> some(LocalCatalog.entryRef(NAMESPACE, ObjectId.objectId()));
                case 1 -> some("n/default/reports/2026/quarterly-report-" + index + ".pdf");
                default -> none();
            };
        };
    }

    private static long newestSnapshotBytes(Path path) throws IOException {
        return Files.size(path.resolve(Files.readString(path.resolve("LATEST")).trim()));
    }

    private static long directoryBytes(Path path) throws IOException {
        try (var files = Files.list(path)) {
            return files.mapToLong(file -> file.toFile().length()).sum();
        }
    }

    private static double quantile(List<Double> values, double fraction) {
        var sorted = values.stream().sorted().toList();

        return sorted.get((int) Math.round(fraction * (sorted.size() - 1)));
    }

    @Contract
    private static void report(String format, Object... values) {
        System.out.println("SNAPSHOT-COST " + String.format(Locale.ROOT, format, values));
    }

    static final class UnderTarget implements TempDirFactory {
        @Override
        public Path createTempDirectory(AnnotatedElementContext element, ExtensionContext extension) throws IOException {
            return Files.createTempDirectory(Files.createDirectories(Path.of("target")), "snapshot-cost");
        }
    }

    /// Waiting callers share one snapshot. A caller that asks while a snapshot is being written waits for the NEXT one: the
    /// running one may have captured the metadata before the caller's write. At most one runs and one waits.
    private static final class SharedSnapshot {
        private final Supplier<Result<Unit>> write;
        private final AtomicReference<Rounds> rounds = new AtomicReference<>(new Rounds(false, none()));
        private final AtomicInteger taken = new AtomicInteger();
        private final AtomicLong nanos = new AtomicLong();

        private record Rounds(boolean running, Option<Promise<Unit>> waiting) {
            Rounds joinedBy(Promise<Unit> caller) {
                return new Rounds(true, running ? waiting.orElse(some(caller)) : none());
            }

            Rounds finished() {
                return new Rounds(waiting.isPresent(), none());
            }
        }

        private SharedSnapshot(Supplier<Result<Unit>> write) {
            this.write = write;
        }

        Promise<Unit> persist() {
            var mine = Promise.<Unit> promise();
            var before = rounds.getAndUpdate(current -> current.joinedBy(mine));

            if (before.running()) {
                return before.waiting().or(mine);
            }

            start(mine);

            return mine;
        }

        int taken() {
            return taken.get();
        }

        double meanMillis() {
            return taken.get() == 0 ? 0 : nanos.get() / 1e6 / taken.get();
        }

        /// The write runs on its own task, never on the thread of the caller that asked for it.
        private void start(Promise<Unit> waiters) {
            Promise.promise(this::timedWrite).onResult(result -> finish(waiters, result));
        }

        private Result<Unit> timedWrite() {
            var started = System.nanoTime();
            var result = write.get();

            nanos.addAndGet(System.nanoTime() - started);
            taken.incrementAndGet();

            return result;
        }

        private void finish(Promise<Unit> waiters, Result<Unit> result) {
            rounds.getAndUpdate(Rounds::finished).waiting().onPresent(this::start);
            waiters.resolve(result);
        }
    }
}
