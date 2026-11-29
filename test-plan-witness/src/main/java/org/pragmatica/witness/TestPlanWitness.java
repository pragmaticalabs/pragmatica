package org.pragmatica.witness;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

import org.junit.platform.engine.TestExecutionResult;
import org.junit.platform.engine.support.descriptor.MethodSource;
import org.junit.platform.launcher.TestExecutionListener;
import org.junit.platform.launcher.TestIdentifier;
import org.junit.platform.launcher.TestPlan;


/// Leaves a marker file under `target/test-plan-witness` for exactly as long as a test plan is executing
/// (#1344). The marker is written before the first test runs and deleted only from
/// [#testPlanExecutionFinished], which JUnit does not reach when a Throwable escapes the engine — the path
/// that let a fork say goodbye and exit 0 with five classes unrun. The root pom's `test-plan-gate` profile
/// fails the build when a marker survives the test phase.
///
/// The module directory comes from the `basedir` system property surefire and failsafe set in the fork;
/// without it (an IDE run, a plain launcher) the witness does nothing, so it never litters a source tree.
///
/// It is also the harness half of the one-write-path invariant (#3885): a marked key has exactly one write path
/// through the applier, `FencedWrite`, and a bare `Put` of one is dropped and counted by
/// `KVStore.processFencedWriteOnlyDrops()`. The listener reads that process counter by reflection around each test
/// (the class is absent in a module that cannot reach the applier, and then the read is 0; reflection keeps this
/// module free of any dependency on integrations/cluster) and, for a test whose delta is above zero, writes
/// `<plan>.fenced-write-only-drop` naming the test. At the end of the plan it compares the plan's total with the sum
/// of the test deltas, so a drop outside any test (class setup, a thread that outlives its test) is witnessed too,
/// attributed to the plan. The only allowed dropper is a test tagged `fenced-write-only-drop` whose class is in
/// package `org.pragmatica.cluster.state.kvstore` exactly. Not seen: a drop after the plan finished, and a drop in
/// another JVM. The module gate fails the build on any file left in the directory.
///
/// The marker lives in its own directory rather than in `surefire-reports`, because the fork cannot tell
/// whether surefire or failsafe launched it and the gate reads the same directory after either.
public final class TestPlanWitness implements TestExecutionListener {
    static final String MARKER_SUFFIX = ".plan-incomplete";
    static final String BASEDIR_PROPERTY = "basedir";
    static final String DROP_SUFFIX = ".fenced-write-only-drop";
    static final String DROP_TAG = "fenced-write-only-drop";
    static final String DROP_PACKAGE = "org.pragmatica.cluster.state.kvstore";
    static final String COUNTER_CLASS = "org.pragmatica.cluster.state.kvstore.KVStore";
    static final String COUNTER_METHOD = "processFencedWriteOnlyDrops";
    static final String WITNESS_DIR = "target/test-plan-witness";

    private final Path witnessDir;
    private final Map<String, Long> dropsAtStart = new ConcurrentHashMap<>();
    private final Queue<String> droppers = new ConcurrentLinkedQueue<>();
    private final AtomicLong testDrops = new AtomicLong();
    private volatile Path marker;
    private volatile String planName;
    private volatile long planDropsAtStart;

    /// The ServiceLoader entry point: rooted at the fork's `basedir`, inactive without one.
    public TestPlanWitness() {
        this(witnessDirFromBasedir());
    }

    private TestPlanWitness(Path witnessDir) {
        this.witnessDir = witnessDir;
    }

    /// A witness rooted at an explicit module directory, for pinning the mechanism without touching the
    /// running fork's own marker.
    public static TestPlanWitness rootedAt(Path basedir) {
        return new TestPlanWitness(basedir.resolve(WITNESS_DIR));
    }

    private static Path witnessDirFromBasedir() {
        var basedir = System.getProperty(BASEDIR_PROPERTY);

        return basedir == null
               ? null
               : Path.of(basedir, WITNESS_DIR);
    }

    /// `void` is JUnit's contract for a listener, not a choice made here.
    @Override
    @SuppressWarnings("JBCT-RET-01")
    public void testPlanExecutionStarted(TestPlan testPlan) {
        if (witnessDir == null) {
            return;
        }
        // One listener instance serves every plan of a JVM: what a plan counted belongs to that plan (L2, #3885).
        testDrops.set(0);
        droppers.clear();
        dropsAtStart.clear();
        planName = planName();
        planDropsAtStart = readDropCounter();
        marker = write(witnessDir.resolve(planName + MARKER_SUFFIX), content(testPlan));
    }

    /// `void` is JUnit's contract for a listener, not a choice made here.
    @Override
    @SuppressWarnings("JBCT-RET-01")
    public void executionStarted(TestIdentifier identifier) {
        if (witnessDir == null || !identifier.isTest()) {
            return;
        }

        dropsAtStart.put(identifier.getUniqueId(), readDropCounter());
    }

    @Override
    @SuppressWarnings("JBCT-RET-01")
    public void executionFinished(TestIdentifier identifier, TestExecutionResult result) {
        var before = witnessDir == null
                     ? null
                     : dropsAtStart.remove(identifier.getUniqueId());

        if (before == null) {
            return;
        }

        var delta = readDropCounter() - before;

        if (delta > 0) {
            testDrops.addAndGet(delta);
            recordUnlessAllowed(identifier, delta);
        }
    }

    private void recordUnlessAllowed(TestIdentifier identifier, long delta) {
        if (!mayDrop(identifier)) {
            droppers.add(delta + " bare Put(s) of a marked key dropped in test " + identifier.getUniqueId());
        }
    }

    @Override
    @SuppressWarnings("JBCT-RET-01")
    public void testPlanExecutionFinished(TestPlan testPlan) {
        var current = marker;

        if (current == null) {
            return;
        }

        writeDropWitness();
        try {
            Files.deleteIfExists(current);
        } catch (IOException e) {
            warn("cannot remove " + current + " (" + e + "); the gate will fail this module");
        }
    }

    /// One line per test that dropped without being allowed to, plus one for drops no test window saw. A failed write
    /// can only be shouted: the plan is then unwitnessed for drops, as it is for an incomplete plan.
    private void writeDropWitness() {
        var outside = readDropCounter() - planDropsAtStart - testDrops.get();
        var lines = Stream.concat(droppers.stream(),
                                  outside > 0
                                  ? Stream.of(outside
                                             + " bare Put(s) of a marked key dropped outside any test (class setup, or a thread that outlived its test)")
                                  : Stream.<String> empty())
                          .toList();

        if (!lines.isEmpty()) {
            write(witnessDir.resolve(planName + DROP_SUFFIX), dropContent(lines));
        }
    }

    private static List<String> dropContent(List<String> lines) {
        var header = "# a bare Put of a key marked FencedWriteOnly reached the applier (#3885); the one write path of a marked key is FencedWrite. "
                   + "A test tagged '" + DROP_TAG
                   + "' in package " + DROP_PACKAGE
                   + " may drop; no other may.";

        return Stream.concat(Stream.of(header),
                             lines.stream())
                     .toList();
    }

    /// Tag AND package, both exact: a tag elsewhere, or a subpackage of the allowed one, is not allowed. Only a method source
    /// carries the class, so any other source is conservatively not allowed.
    private static boolean mayDrop(TestIdentifier identifier) {
        return hasDropTag(identifier) && declaredInDropPackage(identifier);
    }

    private static boolean hasDropTag(TestIdentifier identifier) {
        return identifier.getTags()
                         .stream()
                         .anyMatch(tag -> DROP_TAG.equals(tag.getName()));
    }

    private static boolean declaredInDropPackage(TestIdentifier identifier) {
        return identifier.getSource()
                         .filter(MethodSource.class::isInstance)
                         .map(source -> ((MethodSource) source).getClassName())
                         .filter(TestPlanWitness::inDropPackage)
                         .isPresent();
    }

    private static boolean inDropPackage(String className) {
        var dot = className.lastIndexOf('.');

        return dot > 0 && DROP_PACKAGE.equals(className.substring(0, dot));
    }

    /// The process-wide drop counter of the applier, or 0 when the module cannot reach it (class absent, or renamed: the
    /// pinned rename failure, `FencedWriteOnlyDropWitnessTest`). `initialize` is false because the method call initializes it.
    private static long readDropCounter() {
        try {
            var type = Class.forName(COUNTER_CLASS,
                                     false,
                                     Thread.currentThread().getContextClassLoader());

            return ((Number) type.getMethod(COUNTER_METHOD)
                                 .invoke(type)).longValue();
        } catch (ReflectiveOperationException | LinkageError e) {
            return 0L;
        }
    }

    /// The marker's absolute path, or `null` when the witness is inactive.
    public Path marker() {
        return marker;
    }

    /// The path is kept even when the write fails, so the finish is still a harmless delete; the failure
    /// itself can only be shouted, because a witness that cannot write has nothing for the gate to read.
    private static Path write(Path path, List<String> lines) {
        try {
            Files.createDirectories(path.getParent());
            Files.write(path, lines);
        } catch (IOException e) {
            warn("cannot write " + path + " (" + e + "); this plan is unwitnessed");
        }

        return path;
    }

    private static String planName() {
        return Instant.now()
                      .toString()
                      .replace(':', '-') + "-" + ManagementFactory.getRuntimeMXBean().getPid();
    }

    /// One header line, then the planned top-level containers by their reporting name (the class name for a
    /// test class): a reader of a surviving marker sees what the fork set out to run.
    private static List<String> content(TestPlan testPlan) {
        var header = "# test plan started " + Instant.now()
                   + "; this file is removed when the plan finishes. "
                   + "If it survived, the fork ended before running everything it planned (#1344).";

        return Stream.concat(Stream.of(header),
                             roots(testPlan))
                     .toList();
    }

    private static Stream<String> roots(TestPlan testPlan) {
        return testPlan.getRoots()
                       .stream()
                       .flatMap(root -> testPlan.getChildren(root)
                                                .stream())
                       .map(TestIdentifier::getLegacyReportingName)
                       .sorted();
    }

    private static void warn(String message) {
        System.err.println("[test-plan-witness] " + message);
    }
}
