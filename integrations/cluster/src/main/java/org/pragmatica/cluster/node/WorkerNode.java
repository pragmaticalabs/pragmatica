package org.pragmatica.cluster.node;

import java.util.function.Consumer;

import org.pragmatica.consensus.Command;
import org.pragmatica.consensus.leader.LeaderManager;
import org.pragmatica.consensus.net.ClusterNetwork;
import org.pragmatica.consensus.rabia.VoterConfiguration;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Unit;


/// What a node's assembly may use without a consensus engine behind it: [ClusterNode] plus transport, leadership and
/// the installed voter configuration.
///
/// Participation state ([RabiaNode#isActive], observer mode), the passive-client calls and every engine-only member are
/// deliberately absent, so a consumer typed with this interface cannot reach them.
public interface WorkerNode<C extends Command> extends ClusterNode<C> {
    ClusterNetwork network();

    LeaderManager leaderManager();

    /// Whether this node's locally applied frontier still trails the committed frontier it has observed.
    boolean isPendingCatchUp();

    /// Install a listener invoked after restored state has been applied and is queryable. Restore can run more than
    /// once per process, so listeners must be idempotent.
    @Contract
    void onStateRestored(Runnable listener);

    /// The installed voter configuration, empty while none is installed.
    Option<VoterConfiguration> voterConfiguration();

    /// Install a listener for voter configuration changes. No default: an implementation has to decide how its
    /// listeners fire.
    Unit onVoterConfiguration(Consumer<VoterConfiguration> listener);
}
