// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster;

import org.pragmatica.aether.deployment.DeploymentMap;
import org.pragmatica.aether.environment.AutoHealConfig;
import org.pragmatica.aether.environment.EnvironmentError;
import org.pragmatica.aether.environment.InstanceInfo;
import org.pragmatica.aether.environment.ProvisionSpec;
import org.pragmatica.aether.slice.kvstore.AetherValue.ClusterPhase;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.consensus.topology.GenerationSnapshotSource;
import org.pragmatica.consensus.topology.MembershipDecision;
import org.pragmatica.consensus.topology.MembershipView;
import org.pragmatica.consensus.topology.TopologyConfig;
import org.pragmatica.consensus.topology.TopologyObserver;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.net.tcp.NodeAddress;
import org.pragmatica.testlogging.LogCapture;

import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import org.apache.logging.log4j.Level;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.pragmatica.consensus.NodeId.nodeId;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// The harness for the tenure reds (#3413): a real `ClusterTopologyManagerRecord`, active, with the production order of events for a reap that
/// was ABANDONED while SWIM kept the node alive (`NodeRemoved`, then the liveness re-checks run out), and a hook that runs between the two
/// reads of `onSwimFaulty` (its guard and the capture of its epoch).
///
/// The hook is not a seam in production code. `onSwimFaulty` logs one line between its guard and its capture, so a [LogCapture] observer,
/// called on the logging thread, runs the hook at exactly that point and survives the migration to the tenure unchanged; if the line is ever
/// reworded the hook does not fire and [#faultyAcrossReactivation] fails on that, not on a count.
final class CtmTenureWorld implements AutoCloseable {
    static final NodeId SELF = nodeId("node-self").unwrap();
    static final NodeId PEER_D = nodeId("node-d").unwrap();

    private static final String LOGGER_NAME = "org.pragmatica.aether.deployment.cluster.ClusterTopologyManager";
    private static final String REARMING_LINE = "re-arming the abandoned reap";
    private static final String ABANDONED_LINE = "ABANDONED";
    private static final String DEFERRED_LINE = "DEFERRED";
    /// Four times the span of one chain (150ms provisioning timeout, 12 re-checks): the margin an ABSENCE is asserted after.
    private static final Duration SETTLE = Duration.ofMillis(600);

    private final AtomicReference<Set<NodeId>> swimAlive = new AtomicReference<>(Set.of());
    private final AtomicReference<Runnable> betweenGuardAndCapture = new AtomicReference<>(() -> {});
    private final LogCapture capture;
    private final ClusterTopologyManager ctm;

    private CtmTenureWorld() {
        capture = LogCapture.capture(LOGGER_NAME,
                                     Level.INFO,
                                     false,
                                     event -> fireHook(event.getMessage().getFormattedMessage()));
        ctm = newCtm();
    }

    static CtmTenureWorld ctmTenureWorld() {
        return new CtmTenureWorld();
    }

    ClusterTopologyManager ctm() {
        return ctm;
    }

    /// The production order of events up to a parked reap: activate, SWIM keeps `PEER_D` alive, `NodeRemoved` for it, and the re-checks run
    /// out (`ABANDONED`, parked in `abandonedReaps`). Returns once that is logged.
    void armAbandonedReap() {
        swimAlive.set(Set.of(PEER_D));
        ctm.activate();
        ctm.onMembershipDecision(MembershipDecision.nodeRemoved(PEER_D, List.of(SELF)));
        await().atMost(Duration.ofSeconds(10))
               .until(() -> abandonedLines() == 1);
    }

    /// SWIM FAULTY for the parked node, with the tenure replaced (`deactivate`, `activate`) between `onSwimFaulty`'s guard and its capture.
    /// SWIM still shows `PEER_D` alive afterwards, so every pass of a reap chain that starts logs `DEFERRED` (or `ABANDONED` on the last one).
    /// Returns the number of passes logged after the hook: the chain of the NEW tenure runs 13 (the first pass and 12 re-checks); a decision
    /// that stayed in the old tenure runs its own first pass and its first re-check drops out, so 1.
    long faultyAcrossReactivation() {
        var passesAtHook = new AtomicLong(-1);
        var tenureBefore = ctm.drainTenure();
        var tenureAfter = new AtomicLong();

        betweenGuardAndCapture.set(() -> replaceTenure(passesAtHook, tenureAfter));
        ctm.onSwimFaulty(PEER_D);
        settle();

        assertThat(passesAtHook.get()).as("the hook did not fire: the log line between the guard and the capture changed")
                                     .isNotNegative();
        assertThat(tenureAfter.get()).as("the hook must have replaced the tenure")
                                     .isPositive()
                                     .isNotEqualTo(tenureBefore);
        return chainPasses() - passesAtHook.get();
    }

    @Override
    public void close() {
        ctm.deactivate();
        capture.close();
    }

    private void replaceTenure(AtomicLong passesAtHook, AtomicLong tenureAfter) {
        passesAtHook.set(chainPasses());
        ctm.deactivate();
        ctm.activate();
        tenureAfter.set(ctm.drainTenure());
    }

    private long abandonedLines() {
        return linesContaining(ABANDONED_LINE);
    }

    /// Passes of any reap chain so far: each logs `DEFERRED`, or `ABANDONED` when the re-checks run out.
    private long chainPasses() {
        return linesContaining(DEFERRED_LINE) + linesContaining(ABANDONED_LINE);
    }

    private long linesContaining(String text) {
        return capture.messages()
                      .stream()
                      .filter(message -> message.contains(text))
                      .count();
    }

    private static void settle() {
        await().pollDelay(SETTLE)
               .atMost(SETTLE.plusSeconds(5))
               .until(() -> true);
    }

    private void fireHook(String message) {
        if (message.contains(REARMING_LINE)) {
            betweenGuardAndCapture.getAndSet(() -> {})
                                  .run();
        }
    }

    private MembershipLiveness evidence() {
        return MembershipLiveness.membershipLiveness(Set::of,
                                                     Set::of,
                                                     node -> swimAlive.get().contains(node),
                                                     _ -> false,
                                                     Set::of,
                                                     () -> 5,
                                                     _ -> Option.none());
    }

    private ClusterTopologyManager newCtm() {
        var snapshotSource = new GenerationSnapshotSource() {
            @Override
            public Option<MembershipView> currentMembershipView() {
                return Option.none();
            }

            @Override
            public long observedRabiaTerm() {
                return 0L;
            }
        };
        var info = NodeInfo.nodeInfo(SELF, NodeAddress.nodeAddress("localhost", 5000).unwrap());
        var config = new TopologyConfig(SELF, 1, timeSpan(60).seconds(), timeSpan(1).seconds(), List.of(info));
        var observer = TopologyObserver.topologyObserver(config, MessageRouter.mutable(), snapshotSource).unwrap();
        var autoHeal = AutoHealConfig.autoHealConfig(timeSpan(1).millis(), timeSpan(150).millis()).unwrap();

        return ClusterTopologyManagerRecord.clusterTopologyManagerRecord(observer,
                                                                         new IdleLifecycleManager(),
                                                                         autoHeal,
                                                                         DeploymentMap.deploymentMap(),
                                                                         snapshotSource,
                                                                         Option::none,
                                                                         _ -> Promise.success(List.of()),
                                                                         () -> ClusterPhase.NORMAL,
                                                                         System::currentTimeMillis,
                                                                         DrainSink.synchronous(_ -> {},
                                                                                               _ -> {}),
                                                                         _ -> {},
                                                                         Option::none,
                                                                         evidence());
    }

    /// Never provisions or terminates: activation only lists inventory through the interface defaults.
    private static final class IdleLifecycleManager implements NodeLifecycleManager {
        @Override
        public Promise<ActionResult> executeAction(NodeAction action) {
            return EnvironmentError.operationNotSupported("executeAction").promise();
        }

        @Override
        public Promise<InstanceInfo> provisionNode(ProvisionSpec spec) {
            return EnvironmentError.operationNotSupported("provisionNode").promise();
        }

        @Override
        public Promise<Unit> terminateNode(NodeId nodeId) {
            return Promise.success(Unit.unit());
        }

        @Override
        public boolean isCloudManaged() {
            return false;
        }
    }
}
