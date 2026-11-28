package org.pragmatica.dht;

import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.pragmatica.consensus.NodeId;

import java.util.List;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.dht.DurableDeleteCluster.bytes;
import static org.pragmatica.dht.DurableDeleteCluster.joined;
import static org.pragmatica.dht.DurableDeleteCluster.removed;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// #3347 reachability, in the order production raises it. The route of [DHTRingChangeStrayResurrectionTest] changes C's OWN ring
/// (`changeRing(removeNode(c))` on every member, C included) and keeps C's anti-entropy running; production raises neither for a
/// holder cut off from the cluster:
///
/// - a cut-off holder in a partition loses quorum and self-drains (`DrainAssembly` quorum-loss chain), which ends in
///   `Runtime.halt(EXIT_DRAINED)` (`AetherNode`); the DHT store is memory-only (`AetherNode` builds `MemoryStorageEngine`), so
///   the process that returns has no stray;
/// - a holder whose process is PAUSED (suspended VM, SIGSTOP) for longer than the tombstone retention is the one case with no
///   guard found: the others declare it DEAD (their FSM raises `NodeRemoved`, `DHTTopologyListener.onNodeRemoved`) and, when it
///   resumes with the same boot token, re-admit it (`onNodeJoined`); the paused node itself raised nothing, so its ring, its
///   store and its stray bookkeeping are untouched and its anti-entropy has not run.
///
/// This class drives the pause: edges on the live nodes A, B, D only, C untouched and silent while paused.
class DHTPausedHolderResurrectionReachabilityTest {
    private static final DHTConfig RF3 = new DHTConfig(3, 2, 2, timeSpan(2).seconds());
    private static final long ONE_MINUTE = 60_000L;
    private static final int ROUNDS = 6;
    private static final String FIXED = "#3347 is fixed: the block no longer comes back after a holder's pause. Delete this "
                                        + "tripwire and enable the @Disabled test beside it. ";

    /// TRIPWIRE, asserts TODAY's behaviour (#3347): the paused holder's copy is live again on A, B and C.
    @Test
    void pausedHolderResumesAfterTheTombstoneIsCollected_resurrectsTheDeletedBlock_today() {
        var route = new Route();

        route.run();

        assertThat(route.liveAtEnd()).as(FIXED + "Trace: %s", route.trace)
                                     .containsExactlyInAnyOrder(route.a, route.b, route.c);
    }

    @Disabled("#3347: enable when a deleted block stays deleted across a holder's pause")
    @Test
    void pausedHolderResumesAfterTheTombstoneIsCollected_deletedBlockStaysDeleted() {
        var route = new Route();

        route.run();

        assertThat(route.liveAtEnd()).as("#3347 pause route: nodes holding the deleted block live. Trace: %s", route.trace)
                                     .isEmpty();
    }

    private static final class Route {
        final DurableDeleteCluster cluster = new DurableDeleteCluster(4, RF3);
        final byte[] key = bytes("t3347-paused-block");
        final StringBuilder trace = new StringBuilder();
        NodeId a;
        NodeId b;
        NodeId c;
        NodeId d;

        void run() {
            var replicas = cluster.replicasOf(key);

            c = replicas.getLast();
            d = cluster.members().stream().map(DurableDeleteCluster.Member::id).filter(id -> !replicas.contains(id)).findFirst().orElseThrow();
            a = replicas.getFirst();
            b = replicas.get(1);
            trace.append("roles[A=").append(a.id()).append(",B=").append(b.id()).append(",C=").append(c.id()).append(",D=").append(d.id()).append("] ");

            // (a) write K to A, B, C
            cluster.member(a).client().put(key, bytes("block")).await().unwrap();
            assertThat(replicas).as("(a) K is live on all three replicas").allMatch(id -> cluster.holdsLive(id, key));
            snapshot("a-written");

            // (b) C is paused: unreachable, and it raises nothing. A, B and D see it DEAD (their FSM's removal edge) and D takes
            // C's place through the catch-up the listener starts
            cluster.unreachable.add(c);
            reachable().forEach(m -> m.listener().onNodeRemoved(DurableDeleteCluster.removed(c)));
            reachable().forEach(m -> m.antiEntropy().catchUpNow());
            reachable().forEach(m -> m.antiEntropy().catchUpNow());
            assertThat(cluster.replicasOf(key)).as("(b) K's replica set is A, B and D in the live nodes' view").doesNotContain(c).contains(d);
            assertThat(cluster.holdsLive(d, key)).as("(b) D holds K after catching up").isTrue();
            assertThat(cluster.holdsLive(c, key)).as("(b) C still holds its copy").isTrue();
            snapshot("b-c-declared-dead");

            // (c) delete K; run rounds past the retention until the tombstone is collected on every live node
            cluster.member(a).client().remove(key).await().unwrap();
            assertThat(reachable().stream().map(m -> m.id())).as("(c) A, B and D hold the tombstone")
                                                              .allMatch(id -> cluster.holdsTombstone(id, key));
            cluster.advanceClockBy(cluster.members().getFirst().node().tombstoneRetention().millis() + ONE_MINUTE);

            for (var i = 0; i < ROUNDS && !collectedOnReachable(); i++) {
                reachable().forEach(m -> m.antiEntropy().synchronizeNow());
            }

            snapshot("c-collected");
            assertThat(collectedOnReachable()).as("(c) control: the tombstone is collected on A, B and D. Trace: %s", trace).isTrue();
            assertThat(cluster.holdsLive(c, key)).as("(c) C still holds its copy, paused").isTrue();

            // (d) C resumes with the same identity: the live nodes re-admit it (the join edge); C's own ring never changed
            cluster.unreachable.remove(c);
            reachable().forEach(m -> m.listener().onNodeJoined(DurableDeleteCluster.joined(c)));
            snapshot("d-resumed");

            for (var i = 0; i < ROUNDS; i++) {
                cluster.catchUpAll(1);
                snapshot("d-catchup-" + i);
                cluster.synchronizeAll();
                snapshot("d-sync-" + i);
            }
        }

        List<NodeId> liveAtEnd() {
            return cluster.members().stream().map(m -> m.id()).filter(id -> cluster.holdsLive(id, key)).toList();
        }

        private List<DurableDeleteCluster.Member> reachable() {
            return cluster.members().stream().filter(m -> !m.id().equals(c)).toList();
        }

        private boolean collectedOnReachable() {
            return reachable().stream().allMatch(m -> cluster.entryAt(m.id(), key).isEmpty());
        }

        private void snapshot(String step) {
            trace.append(step)
                 .append('[')
                 .append(cluster.members()
                                .stream()
                                .map(m -> m.id().id() + "=" + state(m.id()))
                                .collect(Collectors.joining(",")))
                 .append("] ");
        }

        private String state(NodeId id) {
            return cluster.holdsLive(id, key)
                   ? "live"
                   : cluster.holdsTombstone(id, key)
                     ? "tomb"
                     : "none";
        }
    }
}
