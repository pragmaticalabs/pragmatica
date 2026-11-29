/*
 *  Copyright (c) 2020-2025 Sergiy Yevtushenko.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */
package org.pragmatica.consensus.leader.fsm;

import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.leader.LeaderManager.FsmBackedLeaderManager;

import java.lang.reflect.Field;
import java.util.concurrent.atomic.AtomicLong;
import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;

/// Test seam (#3846 L4b): the [LeaderInbound] and [LeaderWiring] for tests that stand in for the inbound boundary
/// (`LeaderManager`) over a context they built themselves. The context grants its one [LeaderInbound] to the first
/// `LeaderInbound.leaderInbound(ctx)`; this seam makes that claim once per context and returns the same receiver to every
/// later call, so a test and the `FsmBackedLeaderManager` it builds share it. A context built by
/// `LeaderElectionFsm.leaderElectionFsm` was already claimed by its builder: use `LeaderWiring#start` for it, never this
/// seam.
///
/// The manager no longer has a `context()` accessor (S9), so [#manager] remembers the context it was built over and
/// [#contextOf] hands it back to the tests of this package (they built it; the seam lets them keep reading it). The
/// seam lives in the test tree: it is not an accessor of the product.
public final class LeaderInboundForTest {
    private static final Map<LeaderElectionContext, LeaderInbound> CLAIMED = Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<FsmBackedLeaderManager, LeaderElectionContext> BUILT = Collections.synchronizedMap(new WeakHashMap<>());

    private LeaderInboundForTest() {}

    public static LeaderInbound inbound(LeaderElectionContext ctx) {
        return CLAIMED.computeIfAbsent(ctx, LeaderInbound::leaderInbound);
    }

    public static LeaderWiring wiring(LeaderElectionContext ctx) {
        return LeaderWiring.leaderWiring(ctx, inbound(ctx));
    }

    /// The manager over `ctx`, built the way production builds it: from the context's [LeaderWiring].
    public static FsmBackedLeaderManager manager(LeaderElectionContext ctx, boolean localMode) {
        var manager = FsmBackedLeaderManager.fsmBackedLeaderManager(wiring(ctx), localMode);

        BUILT.put(manager, ctx);
        return manager;
    }

    /// The context `manager` was built over by [#manager]; a manager built any other way is not known.
    public static LeaderElectionContext contextOf(FsmBackedLeaderManager manager) {
        var ctx = BUILT.get(manager);

        if (ctx == null) {
            throw new AssertionError("manager was not built by LeaderInboundForTest.manager");
        }
        return ctx;
    }

    /// Whether the follower behind `view` is in `Led` with its leader suspected, for tests OUTSIDE this package that read
    /// what the view does not offer. The state types are package-private (#3846 L5), so the answer is computed here, in the
    /// test tree only.
    public static boolean isLeaderSuspected(LeaderView view) {
        return stateOf(view) instanceof LeaderElectionState.Led led && led.isLeaderSuspected();
    }

    /// Whether the follower behind `view` is in `Led` with `leader` as the leader of that entry (the stored one, unfiltered).
    public static boolean followsLeader(LeaderView view, NodeId leader) {
        return stateOf(view) instanceof LeaderElectionState.Led led && led.leader().equals(leader);
    }

    /// The state behind `view` as text, for a timed-out wait's failure message.
    public static String stateDescription(LeaderView view) {
        return String.valueOf(stateOf(view));
    }

    /// The view keeps its context in a private field and has no accessor; this reads it reflectively, in the test tree only.
    private static LeaderElectionState stateOf(LeaderView view) {
        try {
            Field field = LeaderView.class.getDeclaredField("ctx");

            field.setAccessible(true);
            return ((LeaderElectionContext) field.get(view)).current();
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("LeaderView no longer holds its context in a field named ctx", e);
        }
    }

    /// The cluster-state sequence of the manager built over `ctx` by [#manager]. The counter is private to the manager
    /// (#3846 L4b: it left the context), so the tests that observe or read it do so here, reflectively, in the test tree only.
    public static AtomicLong quorumSequenceOf(LeaderElectionContext ctx) {
        synchronized (BUILT) {
            for (var entry : BUILT.entrySet()) {
                if (entry.getValue() == ctx) {
                    return quorumSequenceField(entry.getKey());
                }
            }
        }
        throw new AssertionError("no manager was built over this context by LeaderInboundForTest.manager");
    }

    private static AtomicLong quorumSequenceField(FsmBackedLeaderManager manager) {
        try {
            Field field = FsmBackedLeaderManager.class.getDeclaredField("quorumSequence");

            field.setAccessible(true);
            return (AtomicLong) field.get(manager);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("FsmBackedLeaderManager no longer holds its sequence in a field named quorumSequence", e);
        }
    }
}
