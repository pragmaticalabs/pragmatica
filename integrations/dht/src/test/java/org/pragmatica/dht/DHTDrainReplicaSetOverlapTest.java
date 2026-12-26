package org.pragmatica.dht;

import org.junit.jupiter.api.Test;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.dht.DurableDeleteCluster.bytes;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// #4457: an acknowledged write (W=2 of 3) is seen by every later read (R=2) from any node, also while a node is being
/// drained. The overlap 2+2>3 holds only when the writer and the reader compute the same replica set. A commanded drain is
/// seen by the leader alone, so it changes no ring. The rings differ only while the removal of the node reaches one node
/// before another, and by then the draining node answers no read.
class DHTDrainReplicaSetOverlapTest {
    private static final DHTConfig RF3 = new DHTConfig(3, 2, 2, timeSpan(2).seconds());
    private static final byte[] KEY = bytes("overwritten-during-a-drain");

    @Test
    void readThroughAnotherNode_drainHeldOpenOnTheLeader_returnsTheAcknowledgedOverwrite() {
        var scenario = new Scenario();

        scenario.leaderSeesDrain();

        assertThat(scenario.replicasSeenBy(scenario.leader))
            .as("instrument: the leader's set still has the draining node")
            .containsExactly(scenario.draining, scenario.stale, scenario.leader);
        assertThat(scenario.replicasSeenBy(scenario.reader))
            .as("instrument: the reader's set still has the draining node")
            .containsExactly(scenario.draining, scenario.stale, scenario.leader);

        scenario.overwriteThroughLeader();

        assertThat(scenario.valueHeldBy(scenario.draining))
            .as("instrument: the draining node's acknowledgement counted for the overwrite").isEqualTo("new");
        assertThat(scenario.readThroughReader())
            .as("#4457: a read after the acknowledged overwrite").isEqualTo("new");
    }

    /// The leaving node's push has ended and the leader has removed it, the reader not yet: the leader writes to the newcomer
    /// instead, and the leaving node answers no read any more, although the reader's set still has it.
    @Test
    void readThroughAnotherNode_drainingNodeClosedToReads_returnsTheAcknowledgedOverwrite() {
        var scenario = new Scenario();

        scenario.leaderSeesDrain();
        scenario.drainingNodeClosesToReads();
        scenario.leaderRemovesDrainingNode();
        assertThat(scenario.replicasSeenBy(scenario.leader))
            .as("instrument: the leader's set has the newcomer in place of the draining node")
            .containsExactlyInAnyOrder(scenario.stale, scenario.leader, scenario.newcomer);

        scenario.overwriteThroughLeader();

        assertThat(scenario.valueHeldBy(scenario.draining))
            .as("instrument: the draining node holds the old value").isEqualTo("old");
        assertThat(scenario.replicasSeenBy(scenario.reader))
            .as("instrument: the reader still asks the draining node").contains(scenario.draining);
        assertThat(scenario.readThroughReader()).isEqualTo("new");
    }

    /// The control: the same nodes, key, missed put and answer order, without the drain.
    @Test
    void readThroughAnotherNode_noDrain_returnsTheAcknowledgedOverwrite() {
        var scenario = new Scenario();

        scenario.overwriteThroughLeader();

        assertThat(scenario.valueHeldBy(scenario.stale))
            .as("instrument: the replica that answers second still holds the old value").isEqualTo("old");
        assertThat(scenario.readThroughReader()).isEqualTo("new");
    }

    /// Five nodes. The key's replicas, in ring order: the draining node, a replica that has not received the overwrite yet, the
    /// leader. Requests go out in ring order and the network is synchronous, so the first two answer a read first.
    private static final class Scenario {
        final DurableDeleteCluster cluster = new DurableDeleteCluster(5, RF3);
        final NodeId draining;
        final NodeId stale;
        final NodeId leader;
        final NodeId newcomer;
        final NodeId reader;

        Scenario() {
            var walk = cluster.members().getFirst().node().ring().nodesFor(KEY, 5);

            draining = walk.get(0);
            stale = walk.get(1);
            leader = walk.get(2);
            newcomer = walk.get(3);
            reader = walk.get(4);
            assertThat(put(reader, "old")).as("setup: the first value is acknowledged").isTrue();
            assertThat(List.of(valueHeldBy(draining), valueHeldBy(stale), valueHeldBy(leader)))
                .as("setup: all three replicas hold the first value").containsOnly("old");
        }

        /// The leader's drain command through its real listener. No other node sees one until the draining node is gone.
        void leaderSeesDrain() {
            cluster.member(leader).listener().onNodeDraining(draining);
        }

        /// The removal reaches the leader first.
        void leaderRemovesDrainingNode() {
            cluster.member(leader).listener().onNodeRemoved(DurableDeleteCluster.removed(draining));
        }

        /// The put to `stale` does not arrive; the other two replicas of the leader's set acknowledge.
        void overwriteThroughLeader() {
            cluster.unreachable.add(stale);
            var acknowledged = put(leader, "new");

            cluster.unreachable.remove(stale);
            assertThat(acknowledged).as("instrument: the overwrite is acknowledged to the caller").isTrue();
        }

        void drainingNodeClosesToReads() {
            cluster.member(draining).node().closeToReadsAt(TimeUnit.MILLISECONDS.toNanos(cluster.clock.get()));
        }

        List<NodeId> replicasSeenBy(NodeId node) {
            return cluster.member(node).node().ring().nodesFor(KEY, 3);
        }

        String readThroughReader() {
            return text(cluster.member(reader).client().get(KEY).await().or(Option.none()));
        }

        String valueHeldBy(NodeId node) {
            return text(cluster.entryAt(node, KEY).map(DHTMessage.KeyValue::value));
        }

        private boolean put(NodeId writer, String value) {
            return cluster.member(writer).client().put(KEY, bytes(value)).await().isSuccess();
        }

        private static String text(Option<byte[]> value) {
            return value.map(found -> new String(found, StandardCharsets.UTF_8)).or("absent");
        }
    }
}
