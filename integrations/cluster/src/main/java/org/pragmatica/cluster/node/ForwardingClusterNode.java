package org.pragmatica.cluster.node;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

import org.pragmatica.cluster.node.forward.ForwardApplyRequest;
import org.pragmatica.cluster.node.forward.ForwardApplyResponse;
import org.pragmatica.cluster.state.kvstore.IncarnationTag;
import org.pragmatica.consensus.Command;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.ClusterNetwork;
import org.pragmatica.consensus.rabia.CorrelationId;
import org.pragmatica.consensus.rabia.SubmissionIds;
import org.pragmatica.consensus.topology.TopologyManager;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.CoreError;
import org.pragmatica.lang.io.TimeSpan;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.pragmatica.cluster.node.ForwardingError.OutcomeUnknown.outcomeUnknown;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;


/// A ClusterNode that forwards apply() calls to a core peer via TCP.
/// Used by worker nodes that cannot participate in consensus directly.
///
/// **What a failed `apply` says.** [ForwardingError.General] refusals mean the commands were not sent. [ForwardingError.OutcomeUnknown]
/// means they were handed to the transport and no answer came before the wait ended or this node stopped: they may have been applied. Any
/// other cause is the core's own answer: typed if the core knows the submission as committed (#4333), otherwise relayed as text.
public final class ForwardingClusterNode<C extends Command> implements ClusterNode<C> {
    private static final Logger log = LoggerFactory.getLogger(ForwardingClusterNode.class);
    /// How long `apply` waits for the core's answer; also the longest the request frame may sit in an offline buffer.
    private static final TimeSpan FORWARD_APPLY_TIMEOUT = timeSpan(30).seconds();

    private final ClusterNode<C> underlying;
    private final ClusterNetwork network;
    private final TimeSpan applyWait;
    private final MintedTags mintedTags;
    private final AtomicLong correlationCounter = new AtomicLong();
    private final Map<Long, PendingForward> pendingRequests = new ConcurrentHashMap<>();
    private volatile NodeId[] peerArray;
    /// Set before [#stop] sweeps the pending forwards and read by [#apply] after it registered one, so a forward is swept or refused,
    /// never left waiting.
    private volatile boolean stopped;
    private final AtomicLong roundRobinIndex = new AtomicLong();

    /// A forward awaiting its answer, with the core it was sent to.
    @SuppressWarnings("rawtypes")
    private record PendingForward(NodeId core, Promise answer) {
        static PendingForward pendingForward(NodeId core, Promise<?> answer) {
            return new PendingForward(core, answer);
        }

        @SuppressWarnings("unchecked")
        Unit complete(ForwardApplyResponse<?> response) {
            answer.resolve(response.answer());

            return Unit.unit();
        }

        Unit abandon() {
            answer.fail(outcomeUnknown(core, ForwardingError.General.NODE_STOPPED));

            return Unit.unit();
        }
    }

    private ForwardingClusterNode(ClusterNode<C> underlying,
                                  ClusterNetwork network,
                                  Set<NodeId> corePeers,
                                  Supplier<IncarnationTag> contentTag,
                                  TimeSpan applyWait) {
        this.underlying = underlying;
        this.network = network;
        this.applyWait = applyWait;
        this.mintedTags = MintedTags.mintedTags(contentTag);
        this.peerArray = corePeers.toArray(new NodeId[0]);
    }

    /// `contentTag` reads the incarnation tag of the content this node decides from ([org.pragmatica.cluster.state.kvstore.KVStore#incarnationTag]).
    public static <C extends Command> ForwardingClusterNode<C> forwardingClusterNode(ClusterNode<C> underlying,
                                                                                     ClusterNetwork network,
                                                                                     Set<NodeId> corePeers,
                                                                                     Supplier<IncarnationTag> contentTag) {
        return forwardingClusterNode(underlying, network, corePeers, contentTag, FORWARD_APPLY_TIMEOUT);
    }

    /// The wait is a parameter for tests only; production always waits [#forwardApplyTimeout].
    static <C extends Command> ForwardingClusterNode<C> forwardingClusterNode(ClusterNode<C> underlying,
                                                                              ClusterNetwork network,
                                                                              Set<NodeId> corePeers,
                                                                              Supplier<IncarnationTag> contentTag,
                                                                              TimeSpan applyWait) {
        return new ForwardingClusterNode<>(underlying, network, corePeers, contentTag, applyWait);
    }

    /// How long a worker's `apply` waits for the core's answer: the submitting path's timeout a worker's write timers
    /// must outlast (deployment spec R-3.4.4, G-6).
    public static TimeSpan forwardApplyTimeout() {
        return FORWARD_APPLY_TIMEOUT;
    }

    /// Update the set of core peers for forwarding.
    @Contract
    public void updateCorePeers(Set<NodeId> newCorePeers) {
        peerArray = newCorePeers.toArray(new NodeId[0]);
    }

    /// Handle a response from a core node. Called by the message router.
    ///
    /// The mint floor is raised before the waiting call is looked up (#4334): a refusal that arrives after the wait ended still tells this
    /// node which stamp its later submissions have to pass.
    @Contract
    public void onForwardApplyResponse(ForwardApplyResponse<?> response) {
        response.outcome().onPresent(underlying.submissionIds()::raiseTo);
        var pending = pendingRequests.remove(response.correlationId());

        if (pending == null) {
            log.warn("Received ForwardApplyResponse for unknown correlation {}", response.correlationId());

            return;
        }

        pending.complete(response);
    }

    @Override
    public NodeId self() {
        return underlying.self();
    }

    /// The content's incarnation changed (#4334). The owner of the store calls it before anything decides from the new content, so an id that
    /// was minted elsewhere than in [#submissionIds()] is told apart as well.
    @Contract
    public void onIncarnationChange() {
        mintedTags.observe(underlying.submissionIds());
    }

    /// The wrapped node's: a forwarded submission and one it submits itself come from one source. Whoever asks is about to mint, so the
    /// incarnation the new id belongs to is noted here ([MintedTags]).
    @Override
    public SubmissionIds submissionIds() {
        mintedTags.observe(underlying.submissionIds());

        return underlying.submissionIds();
    }

    @Override
    public TopologyManager topologyManager() {
        return underlying.topologyManager();
    }

    @Override
    public Promise<Unit> start() {
        stopped = false;

        return underlying.start();
    }

    @Override
    public Promise<Unit> stop() {
        stopped = true;
        pendingRequests.values().forEach(PendingForward::abandon);
        pendingRequests.clear();

        return underlying.stop();
    }

    @Override
    public <R> Promise<List<R>> apply(List<C> commands) {
        return apply(submissionIds().next(), commands);
    }

    /// The id travels with the commands (#4333): a retry normally reaches another core, which recognises the submission by it. So does the
    /// incarnation tag the id was minted under (#4334), never the one in force at the send: a write decided from the state of a cluster that
    /// was restored away must not reach the restored one under its tag.
    @Override
    public <R> Promise<List<R>> apply(CorrelationId submissionId, List<C> commands) {
        var peers = peerArray;

        if (peers.length == 0) {
            return ForwardingError.General.NO_CORE_PEERS.promise();
        }

        mintedTags.observe(underlying.submissionIds());
        var correlationId = correlationCounter.incrementAndGet();
        var target = selectPeer(peers);
        var promise = Promise.<List<R>> promise();

        pendingRequests.put(correlationId, PendingForward.pendingForward(target, promise));
        if (stopped) {
            pendingRequests.remove(correlationId);

            return ForwardingError.General.NODE_STOPPED.promise();
        }
        // The caller stops waiting at the same moment, so the frame must not outlive it in an offline buffer (#1996).
        network.send(target,
                     ForwardApplyRequest.forwardApplyRequest(self(),
                                                             correlationId,
                                                             submissionId,
                                                             mintedTags.tagOf(submissionId),
                                                             commands),
                     applyWait);

        return promise.timeout(applyWait)
                      .onResultRun(() -> pendingRequests.remove(correlationId))
                      .mapError(cause -> unknownIfTimedOut(target, cause));
    }

    /// Only this node's own wait produces a [CoreError.Timeout] here: a timeout on the core arrives as relayed text.
    private static Cause unknownIfTimedOut(NodeId core, Cause cause) {
        return cause instanceof CoreError.Timeout
               ? outcomeUnknown(core, cause)
               : cause;
    }

    private NodeId selectPeer(NodeId[] peers) {
        var index = (int)(roundRobinIndex.getAndIncrement() % peers.length);

        return peers[Math.abs(index)];
    }
}
