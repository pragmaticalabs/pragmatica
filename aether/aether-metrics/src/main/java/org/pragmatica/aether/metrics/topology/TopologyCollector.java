// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.metrics.topology;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.SliceRowSource;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.leader.LeaderManager;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.consensus.topology.TopologyManager;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Causes;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.pragmatica.lang.Option.option;
import static org.pragmatica.lang.Result.success;
import static org.pragmatica.lang.Result.unitResult;


public final class TopologyCollector {
    private static final Logger log = LoggerFactory.getLogger(TopologyCollector.class);

    private final AtomicReference<TopologyManager> topologyManager = new AtomicReference<>();
    private final AtomicReference<LeaderManager> leaderManager = new AtomicReference<>();
    private final AtomicReference<SliceRows> sliceRows = new AtomicReference<>();
    private final ConcurrentHashMap<String, NodeInfo> knownNodes = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> nodeSuspectTimes = new ConcurrentHashMap<>();

    private TopologyCollector() {}

    public static TopologyCollector topologyCollector() {
        return new TopologyCollector();
    }

    public Result<Unit> setTopologyManager(TopologyManager manager) {
        topologyManager.set(manager);
        option(manager).onPresent(this::registerSelf);

        return unitResult();
    }

    public Result<Unit> setLeaderManager(LeaderManager manager) {
        leaderManager.set(manager);

        return unitResult();
    }

    /// The store and the engine's per-node slice rows in it (#3411: `NodeArtifactKey` under LEGACY, the current `SliceObservedKey`
    /// rows under FSM2), which the slice distribution is counted from.
    @SuppressWarnings("JBCT-ACR-01")
    public Result<Unit> setKVStore(KVStore<AetherKey, AetherValue> store, SliceRowSource rows) {
        sliceRows.set(SliceRows.sliceRows(store, rows));

        return unitResult();
    }

    private record SliceRows(KVStore<AetherKey, AetherValue> store, SliceRowSource source) {
        static SliceRows sliceRows(KVStore<AetherKey, AetherValue> store, SliceRowSource source) {
            return new SliceRows(store, source);
        }
    }

    public Result<Unit> registerNode(NodeInfo node) {
        knownNodes.put(node.id().id(),
                       node);
        nodeSuspectTimes.remove(node.id().id());

        return unitResult();
    }

    public Result<Unit> unregisterNode(NodeId nodeId) {
        knownNodes.remove(nodeId.id());
        nodeSuspectTimes.remove(nodeId.id());

        return unitResult();
    }

    public Result<Unit> markSuspected(String nodeId) {
        nodeSuspectTimes.put(nodeId, System.currentTimeMillis());

        return unitResult();
    }

    public Result<Unit> clearSuspected(String nodeId) {
        nodeSuspectTimes.remove(nodeId);

        return unitResult();
    }

    /// Current topology. Fails with [SliceInfoUnavailable] when the slice rows cannot be read: a topology without them
    /// would read as a cluster that runs no slices.
    public Result<ClusterTopology> snapshot() {
        var topology = option(topologyManager.get());
        var leader = option(leaderManager.get());
        var rows = option(sliceRows.get());

        if (topology.isEmpty()) {
            log.trace("TopologyManager not set, returning empty topology");

            return success(ClusterTopology.EMPTY);
        }

        Option<String> leaderId = leader.flatMap(LeaderManager::leader).map(NodeId::id);
        int quorumSize = topology.map(TopologyManager::quorumSize).or(0);

        return rows.map(this::collectSliceInfo)
                   .or(success(Map.of()))
                   .map(sliceInfos -> assembleTopology(leaderId, quorumSize, sliceInfos));
    }

    private ClusterTopology assembleTopology(Option<String> leaderId,
                                             int quorumSize,
                                             Map<String, ClusterTopology.SliceInfo> sliceInfos) {
        var nodeInfos = buildNodeInfos(leaderId);
        int healthyCount = countHealthyNodes();
        boolean hasQuorum = healthyCount >= quorumSize;

        return new ClusterTopology(nodeInfos.size(),
                                   healthyCount,
                                   quorumSize,
                                   hasQuorum,
                                   leaderId,
                                   nodeInfos,
                                   sliceInfos);
    }

    private void registerSelf(TopologyManager m) {
        var self = m.self();

        knownNodes.put(self.id().id(),
                       self);
    }

    private ArrayList<ClusterTopology.NodeInfo> buildNodeInfos(Option<String> leaderId) {
        var nodeInfos = new ArrayList<ClusterTopology.NodeInfo>();

        knownNodes.forEach((nodeIdStr, node) -> nodeInfos.add(buildNodeInfo(nodeIdStr, node, leaderId)));

        return nodeInfos;
    }

    private ClusterTopology.NodeInfo buildNodeInfo(String nodeIdStr, NodeInfo node, Option<String> leaderId) {
        String address = node.address().host() + ":" + node.address().port();
        boolean isLeader = leaderId.map(id -> id.equals(nodeIdStr)).or(false);

        return nodeSuspectTimes.containsKey(nodeIdStr)
               ? ClusterTopology.NodeInfo.suspectedNodeInfo(nodeIdStr, address)
               : ClusterTopology.NodeInfo.nodeInfo(nodeIdStr, address, isLeader);
    }

    private int countHealthyNodes() {
        return (int) knownNodes.keySet()
                               .stream()
                               .filter(id -> !nodeSuspectTimes.containsKey(id))
                               .count();
    }

    private Result<Map<String, ClusterTopology.SliceInfo>> collectSliceInfo(SliceRows rows) {
        return Result.lift(SliceInfoUnavailable::sliceInfoUnavailable, () -> readSliceInfo(rows));
    }

    private Map<String, ClusterTopology.SliceInfo> readSliceInfo(SliceRows rows) {
        var sliceCounts = new HashMap<String, Map<String, Integer>>();
        Map<String, ClusterTopology.SliceInfo> sliceInfos = new HashMap<>();

        rows.source().forEachRow(rows.store(), (node, artifact, _) -> countSlice(sliceCounts, node, artifact));
        sliceCounts.forEach((artifact, distribution) -> sliceInfos.put(artifact, buildSliceInfo(artifact, distribution)));

        return sliceInfos;
    }

    private ClusterTopology.SliceInfo buildSliceInfo(String artifact, Map<String, Integer> distribution) {
        int totalInstances = distribution.values().stream().mapToInt(Integer::intValue).sum();

        return new ClusterTopology.SliceInfo(artifact, totalInstances, totalInstances, distribution);
    }

    private void countSlice(Map<String, Map<String, Integer>> sliceCounts, NodeId node, Artifact artifact) {
        sliceCounts.computeIfAbsent(artifact.asString(), _ -> new HashMap<>()).merge(node.id(), 1, Integer::sum);
    }

    /// The slice rows could not be read, so no topology is reported.
    public record SliceInfoUnavailable(Cause origin) implements Cause.Wrapped {
        public static SliceInfoUnavailable sliceInfoUnavailable(Throwable failure) {
            return new SliceInfoUnavailable(Causes.fromThrowable(failure));
        }

        @Override
        public String message() {
            return "Slice information is unavailable: " + origin.message();
        }
    }
}
