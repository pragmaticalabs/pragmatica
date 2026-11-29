/*
 *  Copyright (c) 2020-2025 Sergiy Yevtushenko.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 */
package org.pragmatica.consensus.leader.fsm;

/// #3846 S5: what building the leader election hands to its owner: the read-only [LeaderView] and the one granted
/// [LeaderInbound]. At L4b it replaces `LeaderElectionFsm.FsmWithContext`, which carries the context itself.
public record LeaderRuntime(LeaderView view, LeaderInbound inbound) {
    public static LeaderRuntime leaderRuntime(LeaderView view, LeaderInbound inbound) {
        return new LeaderRuntime(view, inbound);
    }
}
