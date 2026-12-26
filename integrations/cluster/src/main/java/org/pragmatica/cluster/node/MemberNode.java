package org.pragmatica.cluster.node;

import java.util.List;
import java.util.Set;
import java.util.function.Supplier;

import org.pragmatica.consensus.Command;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.rabia.ClusterConfig;
import org.pragmatica.consensus.rabia.VoterConfiguration;
import org.pragmatica.consensus.rabia.VoterReconfigurationStatus;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.messaging.MessageRouter.Entry;
import org.pragmatica.utility.warning.OperatorWarningSink;


/// The node a whole assembly is built around, whichever role it has: [org.pragmatica.cluster.node.rabia.RabiaNode] on a core,
/// [WorkerMemberNode] on a configured worker.
///
/// No member has a default here: each role states its own answer, and one that needs a consensus engine is answered or refused by the
/// worker explicitly, never by omission.
public interface MemberNode<C extends Command> extends WorkerNode<C> {
    /// Whether a consensus engine of this node takes part in the protocol.
    boolean isActive();
    /// Whether a consensus engine of this node follows decisions without voting.
    boolean isObserving();
    /// Whether this node was asked to stop.
    boolean isEngineStopRequested();
    /// Whether the replicated state a non-voting node receives is complete enough to serve.
    boolean isPassiveClientReady();
    /// Sets what [#isPassiveClientReady] reports; the replica readiness computation is the only caller.
    Unit setPassiveClientReady(boolean ready);
    /// Fires the [#onStateRestored] listeners after a replica snapshot was installed.
    Unit completePassiveRestore();
    /// Replaces the cores a non-voting node finds its leader among.
    Result<Unit> installPassiveCoreDirectory(List<NodeId> members);
    /// Installs the electorate a core reported.
    Result<Unit> installPassiveVoters(VoterConfiguration configuration);
    /// Every node this one has known as a voter.
    Set<NodeId> verifiedVoterHistoryIds();
    /// The voters a retirement may be judged against, empty when this node cannot tell.
    Option<VoterConfiguration> retirementSafeVoters();
    /// The voters genesis was formed with, empty when this node took no part in it.
    Option<VoterConfiguration> genesisVoters();
    /// Proposes `configuration` as the next voter configuration.
    Promise<Unit> reconfigure(ClusterConfig configuration);
    /// Carries out a core activation directive.
    Result<Unit> admitActivation();
    VoterReconfigurationStatus voterReconfigurationStatus();
    Option<Cause> restoredStateSaveFailure();

    @Contract
    void useOperatorWarningSink(OperatorWarningSink sink);

    @Contract
    void useGenesisSeatRemedy(Supplier<String> remedy);

    /// The routes this node needs in the router it was built over.
    List<Entry<?>> routeEntries();
    /// The node that sends every write to a core. A core builds one that starts with `corePeers`; a worker returns the one it already
    /// forwards through, whose cores follow [#installPassiveCoreDirectory].
    ForwardingClusterNode<C> forwarding(Set<NodeId> corePeers);
}
