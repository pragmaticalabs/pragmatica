/*
 *  Copyright (c) 2020-2025 Sergiy Yevtushenko.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 */
package org.pragmatica.consensus.leader.fsm;

import org.pragmatica.consensus.fsm.ClusterFsmEvent;
import org.pragmatica.statemachine.FsmTestHarness;

/// The leader FSM's production entry for [FsmTestHarness#dispatch] (#3846 L2): a `harness.dispatch(event)` runs as one
/// task on the node's serial drainer ([OnDrainer#dispatch]) and returns after the step and its queued follow-ups ran.
/// Production runs every `onEntered` hook inside such a step, so a hook that dispatches (`QuorumWaiting.advanceOrPoll`)
/// queues its follow-up; from a test thread the same dispatch would be refused by `EpisodeHandle#dispatch`, the
/// confinement that stays. Registered in `META-INF/services/org.pragmatica.statemachine.FsmTestHarness$Entry`.
public final class LeaderDrainerEntry implements FsmTestHarness.Entry {
    @Override
    public boolean dispatch(Object state, Object event) {
        if (state instanceof LeaderElectionState leaderState && event instanceof ClusterFsmEvent leaderEvent) {
            OnDrainer.dispatch(leaderState.ctx(), leaderEvent);
            return true;
        }
        return false;
    }
}
