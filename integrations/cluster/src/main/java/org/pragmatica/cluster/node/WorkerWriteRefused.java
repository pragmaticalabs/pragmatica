package org.pragmatica.cluster.node;

import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Functions.Fn2;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.utils.Causes;


/// A worker refused a cluster-state write it was handed: nothing was sent and nothing was applied (ruling C-RHA2-L2 am2). `leader` says
/// where to send it instead.
///
/// Transient: the same request can succeed at the leader, so the management API answers 503 and not 500.
public record WorkerWriteRefused(NodeId worker, String leader, String message) implements Cause.Transient {
    private static final Fn2<WorkerWriteRefused, NodeId, String> FACTORY = Causes.forTwoValues("Not applied: worker %s does not write cluster state itself; send the request to the management API of the leader (%s)",
                                                                                               WorkerWriteRefused::new);

    public static WorkerWriteRefused workerWriteRefused(NodeId worker, Option<NodeId> leader) {
        return FACTORY.apply(worker,
                             leader.map(NodeId::id).or("none is known now, retry later"));
    }
}
