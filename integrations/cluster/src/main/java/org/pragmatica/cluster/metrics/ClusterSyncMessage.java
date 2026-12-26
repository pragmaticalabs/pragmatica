// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// See LICENSE in the repository root for full terms.
package org.pragmatica.cluster.metrics;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import org.pragmatica.consensus.ProtocolMessage;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.drain.DrainView;
import org.pragmatica.consensus.drain.ReportedInstance;
import org.pragmatica.lang.Option;
import org.pragmatica.messaging.StreamType;
import org.pragmatica.serialization.Codec;

import static org.pragmatica.lang.Option.some;


/// Leader-independent observation exchange. Authority is checked separately by the receiver.
/// Fresh-cluster schema: no compatibility with earlier ping/pong layouts is provided.
@Codec
public sealed interface ClusterSyncMessage extends ProtocolMessage {
    @Override
    default StreamType streamType() {
        return StreamType.METRICS;
    }

    /// A partial producer batch never claims that omitted producers have disappeared.
    /// Only the authority-bearing batch may change drain, readiness, or provisioning state.
    /// `drainNodes` is the leader's drain command: each commanded node with the boot token of the process the command is bound to (`0` when
    /// unknown). A receiver acts only on an entry that names itself with its own boot token (#3980 D1 round 3, I1).
    record ClusterSyncPing(NodeId sender,
                           Map<NodeId, MetricObservation> observations,
                           long rabiaTerm,
                           long epochIncarnation,
                           long epochTerm,
                           long epochCounter,
                           Set<NodeId> evictionHints,
                           Map<NodeId, Long> drainNodes,
                           Map<NodeId, String> readinessView,
                           Set<NodeId> dispatchedNodes,
                           boolean completeMetricsRoster,
                           boolean carriesAuthority,
                           DirectoryVersion observedDirectoryGeneration,
                           Option<ClusterDirectory> directory,
                           Option<DrainView> drainView) implements ClusterSyncMessage {
        /// The shape before the drain view: a sender that stamps none. The leader's authority ping is the one that carries a view (#3413),
        /// and only while its store is exact; every other ping reads `none`.
        public ClusterSyncPing(NodeId sender,
                               Map<NodeId, MetricObservation> observations,
                               long rabiaTerm,
                               long epochIncarnation,
                               long epochTerm,
                               long epochCounter,
                               Set<NodeId> evictionHints,
                               Map<NodeId, Long> drainNodes,
                               Map<NodeId, String> readinessView,
                               Set<NodeId> dispatchedNodes,
                               boolean completeMetricsRoster,
                               boolean carriesAuthority,
                               DirectoryVersion observedDirectoryGeneration,
                               Option<ClusterDirectory> directory) {
            this(sender,
                 observations,
                 rabiaTerm,
                 epochIncarnation,
                 epochTerm,
                 epochCounter,
                 evictionHints,
                 drainNodes,
                 readinessView,
                 dispatchedNodes,
                 completeMetricsRoster,
                 carriesAuthority,
                 observedDirectoryGeneration,
                 directory,
                 Option.none());
        }

        /// The shape before the directory path: a node that holds no directory and attaches none. Production senders use the canonical
        /// constructor so the pair they hold is always reported.
        public ClusterSyncPing(NodeId sender,
                               Map<NodeId, MetricObservation> observations,
                               long rabiaTerm,
                               long epochIncarnation,
                               long epochTerm,
                               long epochCounter,
                               Set<NodeId> evictionHints,
                               Map<NodeId, Long> drainNodes,
                               Map<NodeId, String> readinessView,
                               Set<NodeId> dispatchedNodes,
                               boolean completeMetricsRoster,
                               boolean carriesAuthority) {
            this(sender,
                 observations,
                 rabiaTerm,
                 epochIncarnation,
                 epochTerm,
                 epochCounter,
                 evictionHints,
                 drainNodes,
                 readinessView,
                 dispatchedNodes,
                 completeMetricsRoster,
                 carriesAuthority,
                 DirectoryVersion.NONE,
                 Option.none(),
                 Option.none());
        }

        public ClusterSyncPing {
            observations = Map.copyOf(observations);
            evictionHints = Set.copyOf(evictionHints);
            drainNodes = Map.copyOf(drainNodes);
            readinessView = Map.copyOf(readinessView);
            dispatchedNodes = Set.copyOf(dispatchedNodes);
        }

        /// The admission probe a core sends to a peer whose membership is not committed: it asks for a pong and carries nothing.
        public static ClusterSyncPing observationProbe(NodeId sender) {
            return new ClusterSyncPing(sender,
                                       Map.of(),
                                       0,
                                       0,
                                       0,
                                       0,
                                       Set.of(),
                                       Map.of(),
                                       Map.of(),
                                       Set.of(),
                                       false,
                                       false);
        }

        /// Whether this ping is an [#observationProbe]. Every other ping carries at least its sender's own observation, so an empty roster
        /// without authority identifies the probe (#4678): it asks a question and is no evidence that the sender counts the receiver as a member.
        public boolean isObservationProbe() {
            return observations.isEmpty() && !carriesAuthority;
        }

        /// The same ping carrying `attached` as its directory.
        public ClusterSyncPing withDirectory(ClusterDirectory attached) {
            return new ClusterSyncPing(sender,
                                       observations,
                                       rabiaTerm,
                                       epochIncarnation,
                                       epochTerm,
                                       epochCounter,
                                       evictionHints,
                                       drainNodes,
                                       readinessView,
                                       dispatchedNodes,
                                       completeMetricsRoster,
                                       carriesAuthority,
                                       observedDirectoryGeneration,
                                       some(attached),
                                       drainView);
        }

        public Map<NodeId, Map<String, Double>> allMetrics() {
            return observations.entrySet()
                               .stream()
                               .collect(Collectors.toUnmodifiableMap(Map.Entry::getKey,
                                                                     entry -> entry.getValue()
                                                                                   .values()));
        }
    }

    record ClusterSyncPong(NodeId sender,
                           MetricObservation observation,
                           long incarnation,
                           long observedRabiaTerm,
                           long observedEpochIncarnation,
                           long observedEpochTerm,
                           long observedEpochCounter,
                           String lifecycleState,
                           List<CommunityReport> communityReports,
                           List<PeerHealthObservation> peerHealth,
                           List<PeerConnectivityObservation> peerConnectivity,
                           Option<NodeId> readyCandidate,
                           DirectoryVersion observedDirectoryGeneration,
                           Option<ClusterDirectory> directory,
                           Option<ReportedInstance> reported) implements ClusterSyncMessage {
        /// The shape before the reported instance: a node that reports no instance answer. The invariant is that a pong carries the node's
        /// final `reported` answer or none, never a default derived from the sender's node id (#3413).
        public ClusterSyncPong(NodeId sender,
                               MetricObservation observation,
                               long incarnation,
                               long observedRabiaTerm,
                               long observedEpochIncarnation,
                               long observedEpochTerm,
                               long observedEpochCounter,
                               String lifecycleState,
                               List<CommunityReport> communityReports,
                               List<PeerHealthObservation> peerHealth,
                               List<PeerConnectivityObservation> peerConnectivity,
                               Option<NodeId> readyCandidate,
                               DirectoryVersion observedDirectoryGeneration,
                               Option<ClusterDirectory> directory) {
            this(sender,
                 observation,
                 incarnation,
                 observedRabiaTerm,
                 observedEpochIncarnation,
                 observedEpochTerm,
                 observedEpochCounter,
                 lifecycleState,
                 communityReports,
                 peerHealth,
                 peerConnectivity,
                 readyCandidate,
                 observedDirectoryGeneration,
                 directory,
                 Option.none());
        }

        /// The shape before the directory path: a node that holds no directory and attaches none.
        public ClusterSyncPong(NodeId sender,
                               MetricObservation observation,
                               long incarnation,
                               long observedRabiaTerm,
                               long observedEpochIncarnation,
                               long observedEpochTerm,
                               long observedEpochCounter,
                               String lifecycleState,
                               List<CommunityReport> communityReports,
                               List<PeerHealthObservation> peerHealth,
                               List<PeerConnectivityObservation> peerConnectivity,
                               Option<NodeId> readyCandidate) {
            this(sender,
                 observation,
                 incarnation,
                 observedRabiaTerm,
                 observedEpochIncarnation,
                 observedEpochTerm,
                 observedEpochCounter,
                 lifecycleState,
                 communityReports,
                 peerHealth,
                 peerConnectivity,
                 readyCandidate,
                 DirectoryVersion.NONE,
                 Option.none(),
                 Option.none());
        }

        public ClusterSyncPong {
            communityReports = List.copyOf(communityReports);
            peerHealth = List.copyOf(peerHealth);
            peerConnectivity = List.copyOf(peerConnectivity);
        }

        public Map<String, Double> metrics() {
            return observation.values();
        }
    }
}
