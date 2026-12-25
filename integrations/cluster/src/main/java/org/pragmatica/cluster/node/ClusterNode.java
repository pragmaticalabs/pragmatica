package org.pragmatica.cluster.node;

import java.util.List;

import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.Command;
import org.pragmatica.consensus.ConsensusError;
import org.pragmatica.consensus.rabia.CorrelationId;
import org.pragmatica.consensus.rabia.SubmissionIds;
import org.pragmatica.consensus.topology.TopologyManager;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;


public interface ClusterNode<C extends Command> {
    NodeId self();
    TopologyManager topologyManager();
    Promise<Unit> start();
    Promise<Unit> stop();
    <R> Promise<List<R>> apply(List<C> commands);

    /// This node's one source of submission ids (#4334): a caller that keeps an id across retries mints it here, so that it is above every
    /// stamp that refused this node. A production node type and a decorator override it; the default serves a node type without a source
    /// of its own and is shared by the whole process.
    default SubmissionIds submissionIds() {
        return SubmissionIds.processWide();
    }

    /// Submits `commands` under the caller's `submissionId`, for a caller that may retry (#4333): a retry with the same id and
    /// the same commands is the same submission. A node type that cannot carry the id refuses with
    /// [ConsensusError.SubmissionIdUnsupported] and submits nothing: falling back to [#apply(List)] would give the retry an id
    /// of its own, and its commands could be applied twice. A decorator passes the id on.
    default <R> Promise<List<R>> apply(CorrelationId submissionId, List<C> commands) {
        return new ConsensusError.SubmissionIdUnsupported(getClass().getName()).promise();
    }
}
