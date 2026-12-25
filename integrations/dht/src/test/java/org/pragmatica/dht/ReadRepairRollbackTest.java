package org.pragmatica.dht;

import org.junit.jupiter.api.Test;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.dht.storage.OwnerEpochGate;
import org.pragmatica.dht.version.WriteVersion;
import org.pragmatica.hlc.HlcTimestamp;

import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.dht.DurableDeleteCluster.bytes;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// A read repair re-sends a write under the version of the writer that made it, so an entry with that version is not proof
/// that the repair stored it: catch-up may have placed the same write (#4617). Invariant: a repair refused by the owner-epoch
/// fence leaves the reader's slot as it is. The two remote puts of the repair are parked while the copy lands. RF3 / W2.
class ReadRepairRollbackTest {
    private static final DHTConfig RF3 = new DHTConfig(3, 2, 2, timeSpan(2).seconds());
    private static final long[] COPY_EPOCH = {0L, 1L, 1L};
    private static final long[] NEW_EPOCH = {0L, 2L, 2L};
    private static final NodeId WRITER = new NodeId("writer-a");
    private static final NodeId OTHER_WRITER = new NodeId("writer-b");
    private static final long READING = HlcTimestamp.pack(System.currentTimeMillis() - 3_600_000L, 0);
    private static final byte[] KEY = bytes("read-repair-rollback");

    /// The nodes whose high-water is already at the new epoch: they refuse a write stamped with the copy's epoch.
    private final Set<NodeId> advanced = ConcurrentHashMap.newKeySet();
    private final DurableDeleteCluster cluster = new DurableDeleteCluster(5, RF3, this::gate, _ -> OwnerEpochSource.zero());
    private final List<NodeId> replicas = cluster.replicasOf(KEY);
    private final NodeId reader = replicas.getFirst();

    @Test
    void refusedRepair_catchUpPlacedTheSameWrite_copyStays() {
        advanced.addAll(cluster.members().stream().map(DurableDeleteCluster.Member::id).toList());

        assertCopyStays(WRITER, false);
        assertRepairRefused();
    }

    /// The repair stored the entry itself, so `written` alone cannot tell the two copies apart: catch-up counted its own as held.
    @Test
    void refusedRepair_repairStoredFirstAndCatchUpOfferedTheSameWrite_copyStays() {
        advanced.addAll(replicas.subList(1, replicas.size()));

        assertCopyStays(WRITER, true);
        assertRepairRefused();
    }

    /// Control: an entry of another writer at the same clock reading has another version.
    @Test
    void refusedRepair_catchUpPlacedAnotherWritersEntry_entryStays() {
        advanced.addAll(cluster.members().stream().map(DurableDeleteCluster.Member::id).toList());

        assertCopyStays(OTHER_WRITER, false);
    }

    /// Control: no replica refuses the repair, so there is no rollback.
    @Test
    void acceptedRepair_catchUpPlacedTheSameWrite_copyStays() {
        assertCopyStays(WRITER, false);
    }

    private void assertCopyStays(NodeId placedWriter, boolean repairStoresFirst) {
        var stray = cluster.members()
                           .stream()
                           .map(DurableDeleteCluster.Member::id)
                           .filter(id -> !replicas.contains(id))
                           .findFirst()
                           .orElseThrow();
        var placed = copy(placedWriter);

        cluster.member(stray).node().applyMigrationData(List.of(copy(WRITER))).await();
        assertThat(cluster.holdsLive(stray, KEY)).as("arming: the stray holds the copy").isTrue();
        assertThat(replicas).as("arming: no replica holds it").noneMatch(id -> cluster.holdsLive(id, KEY));

        cluster.holding = true;
        var read = cluster.member(reader).client().get(KEY);

        awaitArmed("the repair's two remote puts are parked", () -> cluster.heldCount() == 2);
        if (repairStoresFirst) {
            awaitArmed("the repair stored its local copy", () -> cluster.holdsLive(reader, KEY));
        }

        cluster.member(reader).node().applyMigrationData(List.of(placed)).await();
        assertThat(versionAtReader()).as("arming: the copy is on the reader").isEqualTo(placed.version());

        cluster.holding = false;
        cluster.deliverHeld();

        assertThat(read.await().unwrap().isPresent()).as("the read answers the stray copy's value").isTrue();
        assertThat(versionAtReader()).as("the copy is still on the reader").isEqualTo(placed.version());
    }

    /// Without the refusal there is no rollback, and the invariant tests would check nothing.
    private void assertRepairRefused() {
        assertThat(cluster.holdsLive(replicas.get(1), KEY)).as("arming: an advanced replica refused the repair").isFalse();
    }

    private WriteVersion versionAtReader() {
        return cluster.entryAt(reader, KEY).map(DHTMessage.KeyValue::version).or(WriteVersion.UNSTAMPED);
    }

    private static void awaitArmed(String what, BooleanSupplier condition) {
        var deadline = System.nanoTime() + timeSpan(5).seconds().nanos();

        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
        assertThat(condition.getAsBoolean()).as("arming: " + what).isTrue();
    }

    private static DHTMessage.KeyValue copy(NodeId writer) {
        return new DHTMessage.KeyValue(KEY,
                                       bytes("v"),
                                       WriteVersion.writeVersion(new HlcTimestamp(READING, writer), writer),
                                       COPY_EPOCH[0],
                                       COPY_EPOCH[1],
                                       COPY_EPOCH[2]);
    }

    private OwnerEpochGate gate(NodeId id) {
        return new OwnerEpochGate() {
            @Override
            public boolean isStale(byte[] key, long incarnation, long term, long counter) {
                return advanced.contains(id) && Arrays.compare(NEW_EPOCH, new long[]{incarnation, term, counter}) > 0;
            }

            @Override
            public void advance(byte[] key, long incarnation, long term, long counter) {}
        };
    }
}
