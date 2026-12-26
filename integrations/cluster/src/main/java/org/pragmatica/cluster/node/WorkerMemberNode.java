package org.pragmatica.cluster.node;

import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Supplier;

import org.pragmatica.consensus.Command;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.leader.LeaderManager;
import org.pragmatica.consensus.net.ClusterNetwork;
import org.pragmatica.consensus.rabia.ClusterConfig;
import org.pragmatica.consensus.rabia.CorrelationId;
import org.pragmatica.consensus.rabia.VoterConfiguration;
import org.pragmatica.consensus.rabia.VoterReconfigurationStatus;
import org.pragmatica.consensus.topology.TopologyManager;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.messaging.MessageRouter.Entry;
import org.pragmatica.utility.warning.OperatorWarningSink;


/// The [MemberNode] of a configured worker: a [WorkerClusterNode] and no consensus engine.
///
/// **Its own `apply` refuses** with [WorkerWriteRefused], so a component handed this node cannot write cluster state by accident. A
/// component that is meant to write from a worker is handed [#forwarding] instead (ruling C-RHA2-L2 am2).
public final class WorkerMemberNode<C extends Command> implements MemberNode<C> {
    private final WorkerClusterNode<C> worker;
    private final List<Entry<?>> routes;
    /// Grows with every roster a core reported and never shrinks: a node that was a voter once stays a known identity.
    private final Set<NodeId> voterHistory = ConcurrentHashMap.newKeySet();
    private volatile boolean stopRequested;
    private volatile boolean replicaReady;

    private WorkerMemberNode(WorkerClusterNode<C> worker, List<Entry<?>> routes) {
        this.worker = worker;
        this.routes = routes;
    }

    /// The history listener is the first one the owner's code can observe, so a later voter listener reads a history that already holds the
    /// roster it was called for.
    public static <C extends Command> WorkerMemberNode<C> workerMemberNode(WorkerClusterNode.Assembled<C> assembled) {
        var node = new WorkerMemberNode<>(assembled.node(), assembled.routes());

        assembled.node().onVoterConfiguration(configuration -> node.voterHistory.addAll(configuration.members()));

        return node;
    }

    @Override
    public NodeId self() {
        return worker.self();
    }

    @Override
    public TopologyManager topologyManager() {
        return worker.topologyManager();
    }

    @Override
    public ClusterNetwork network() {
        return worker.network();
    }

    @Override
    public LeaderManager leaderManager() {
        return worker.leaderManager();
    }

    @Override
    public Promise<Unit> start() {
        stopRequested = false;

        return worker.start();
    }

    @Override
    public Promise<Unit> stop() {
        stopRequested = true;

        return worker.stop();
    }

    @Override
    public <R> Promise<List<R>> apply(List<C> commands) {
        return refusal().promise();
    }

    @Override
    public <R> Promise<List<R>> apply(CorrelationId submissionId, List<C> commands) {
        return refusal().promise();
    }

    private WorkerWriteRefused refusal() {
        return WorkerWriteRefused.workerWriteRefused(self(), leaderManager().leader());
    }

    @Override
    public ForwardingClusterNode<C> forwarding(Set<NodeId> corePeers) {
        return worker.forwarding();
    }

    @Override
    public boolean isPendingCatchUp() {
        return worker.isPendingCatchUp();
    }

    @Override
    @Contract
    public void onStateRestored(Runnable listener) {
        worker.onStateRestored(listener);
    }

    @Override
    public Option<VoterConfiguration> voterConfiguration() {
        return worker.voterConfiguration();
    }

    @Override
    public Unit onVoterConfiguration(Consumer<VoterConfiguration> listener) {
        return worker.onVoterConfiguration(listener);
    }

    @Override
    public boolean isActive() {
        return false;
    }

    @Override
    public boolean isObserving() {
        return false;
    }

    @Override
    public boolean isEngineStopRequested() {
        return stopRequested;
    }

    @Override
    public boolean isPassiveClientReady() {
        return replicaReady;
    }

    @Override
    public Unit setPassiveClientReady(boolean ready) {
        replicaReady = ready;

        return Unit.unit();
    }

    @Override
    public Unit completePassiveRestore() {
        return worker.completeRestore();
    }

    @Override
    public Result<Unit> installPassiveCoreDirectory(List<NodeId> members) {
        return worker.installCoreDirectory(members);
    }

    @Override
    public Result<Unit> installPassiveVoters(VoterConfiguration configuration) {
        return worker.installVoters(Option.some(configuration));
    }

    @Override
    public Set<NodeId> verifiedVoterHistoryIds() {
        return Set.copyOf(voterHistory);
    }

    /// Empty: only the leader judges a retirement.
    @Override
    public Option<VoterConfiguration> retirementSafeVoters() {
        return Option.none();
    }

    /// Empty: a worker takes no part in genesis.
    @Override
    public Option<VoterConfiguration> genesisVoters() {
        return Option.none();
    }

    @Override
    public Promise<Unit> reconfigure(ClusterConfig configuration) {
        return WorkerNodeError.NO_CONSENSUS_ENGINE.promise();
    }

    @Override
    public Result<Unit> admitActivation() {
        return WorkerNodeError.NO_CONSENSUS_ENGINE.result();
    }

    @Override
    public VoterReconfigurationStatus voterReconfigurationStatus() {
        return VoterReconfigurationStatus.unavailable();
    }

    /// Empty: a worker persists no consensus state that could fail to save.
    @Override
    public Option<Cause> restoredStateSaveFailure() {
        return Option.none();
    }

    /// Not kept: only a consensus engine raises warnings through it.
    @Override
    @Contract
    public void useOperatorWarningSink(OperatorWarningSink sink) {}

    /// Not kept: the genesis seat warning is raised by a consensus engine.
    @Override
    @Contract
    public void useGenesisSeatRemedy(Supplier<String> remedy) {}

    @Override
    public List<Entry<?>> routeEntries() {
        return routes;
    }
}
