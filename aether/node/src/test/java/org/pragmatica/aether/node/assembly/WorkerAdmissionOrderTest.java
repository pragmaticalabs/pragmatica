// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.assembly;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import org.pragmatica.aether.deployment.membership.fsm.MembershipFsm;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.hlc.HlcClock;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.net.tcp.NodeAddress;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;


/// #4778: a worker becomes a member only after its admission is committed.
class WorkerAdmissionOrderTest {
    private static final NodeId WORKER = new NodeId("worker-1");

    private final MembershipFsm membership = MembershipFsm.membershipFsm();
    private final List<NodeId> joined = new CopyOnWriteArrayList<>();

    @BeforeEach
    void describeTheWorker() {
        membership.onMemberDescriptor(NodeInfo.nodeInfo(WORKER,
                                                        new NodeAddress("worker-1", 6000),
                                                        Map.of(NodeInfo.LABEL_ROLE, "worker")));
    }

    @Test
    void aWorkerJoins_whenItsAdmissionIsCommitted_andNotBefore() {
        var commit = Promise.<Unit> promise();
        var pass = admitWorker(commit);

        assertThat(membership.countedMembers()).doesNotContain(WORKER);
        assertThat(joined).isEmpty();
        commit.succeed(Unit.unit());
        pass.await().unwrap();
        assertThat(membership.countedMembers()).contains(WORKER);
        assertThat(joined).containsExactly(WORKER);
    }

    @Test
    void aWorkerWhoseAdmissionIsRefused_doesNotJoin() {
        assertThat(admitWorker(Causes.cause("refused").promise()).await().isFailure()).isTrue();
        assertThat(membership.countedMembers()).doesNotContain(WORKER);
        assertThat(joined).isEmpty();
    }

    private Promise<Unit> admitWorker(Promise<Unit> commit) {
        return WorkerHierarchyAssembly.admitWorker(WORKER,
                                                   1L,
                                                   _ -> commit,
                                                   membership,
                                                   decision -> joined.add(decision.nodeId()),
                                                   HlcClock.hlcClock(WORKER));
    }
}
