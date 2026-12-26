package org.pragmatica.dht;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.ProtocolMessage;
import org.pragmatica.dht.storage.OwnerEpochGate;
import org.pragmatica.dht.version.WriteVersion;
import org.pragmatica.hlc.HlcTimestamp;
import org.pragmatica.lang.Promise;
import org.pragmatica.testing.ControlledTime;

import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.dht.DurableDeleteCluster.bytes;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// A client write whose own local put stored nothing has nothing to roll back (#4617): the entry under its version on the
/// writer's replica was placed by catch-up, over an older value. Invariant: a write refused by the owner-epoch fence leaves
/// that entry where it is, so the key is not emptied. The two remote requests are parked while the copy lands. RF3 / W2.
class UnstoredSlotRollbackTest {
    private static final DHTConfig RF3 = new DHTConfig(3, 2, 2, timeSpan(2).seconds());
    private static final long[] NEW_EPOCH = {0L, 2L, 2L};
    private static final NodeId OLDER_WRITER = new NodeId("writer-b");
    private static final byte[] KEY = bytes("unstored-slot-rollback");

    @RegisterExtension
    final ControlledTime time = ControlledTime.controlledTime();

    private final Set<NodeId> advanced = ConcurrentHashMap.newKeySet();
    private DurableDeleteCluster cluster;
    private List<NodeId> replicas;
    private NodeId writer;

    @BeforeEach
    void setUp() {
        cluster = new DurableDeleteCluster(5, RF3, this::gate, _ -> OwnerEpochSource.zero());
        replicas = cluster.replicasOf(KEY);
        writer = replicas.getFirst();
    }

    /// The fence refusal arrives inside the evidence wait, so the local put never runs.
    @Test
    void refusedPut_localSlotSkipped_catchUpCopyStays() {
        assertPlacedCopyStays(false, false);
    }

    /// The evidence wait runs out first, so the local put runs, finds the write already there and reports nothing written.
    @Test
    void refusedPut_localPutStoredNothing_catchUpCopyStays() {
        assertPlacedCopyStays(false, true);
    }

    @Test
    void refusedRemove_localSlotSkipped_catchUpTombstoneStays() {
        assertPlacedCopyStays(true, false);
    }

    @Test
    void refusedRemove_localPutStoredNothing_catchUpTombstoneStays() {
        assertPlacedCopyStays(true, true);
    }

    private void assertPlacedCopyStays(boolean remove, boolean evidenceWaitElapses) {
        var older = new DHTMessage.KeyValue(KEY, bytes("older"), olderVersion(), 0L, 0L, 0L);

        cluster.member(writer).node().applyMigrationData(List.of(older)).await();
        assertThat(cluster.holdsLive(writer, KEY)).as("arming: the writer holds the older value").isTrue();
        advanced.addAll(replicas.subList(1, replicas.size()));
        cluster.holding = true;

        var client = cluster.member(writer).client();
        Promise<?> write = remove
                           ? client.remove(KEY)
                           : client.put(KEY, bytes("new"));

        assertThat(cluster.heldCount()).as("arming: the two remote requests are parked").isEqualTo(2);
        var placed = copyOf(cluster.heldRequests().getFirst());

        cluster.member(writer).node().applyMigrationData(List.of(placed)).await();
        assertThat(versionAtWriter()).as("arming: the copy is on the writer").isEqualTo(placed.version());
        if (evidenceWaitElapses) {
            time.advance(timeSpan(300).millis());
        }

        cluster.holding = false;
        cluster.deliverHeld();

        assertThat(write.await(timeSpan(5).seconds()).isFailure()).as("arming: the write was refused").isTrue();
        assertThat(versionAtWriter()).as("the copy is still on the writer").isEqualTo(placed.version());
    }

    private static DHTMessage.KeyValue copyOf(ProtocolMessage request) {
        return switch (request) {
            case DHTMessage.PutRequest put -> new DHTMessage.KeyValue(KEY, put.value(), put.version(), 0L, 0L, 0L);
            case DHTMessage.RemoveRequest removal ->
                new DHTMessage.KeyValue(KEY, new byte[0], removal.version(), 0L, 0L, 0L, true);
            default -> throw new AssertionError("arming: not a write request " + request);
        };
    }

    private static WriteVersion olderVersion() {
        var reading = HlcTimestamp.pack(System.currentTimeMillis() - 3_600_000L, 0);

        return WriteVersion.writeVersion(new HlcTimestamp(reading, OLDER_WRITER), OLDER_WRITER);
    }

    private WriteVersion versionAtWriter() {
        return cluster.entryAt(writer, KEY).map(DHTMessage.KeyValue::version).or(WriteVersion.UNSTAMPED);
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
