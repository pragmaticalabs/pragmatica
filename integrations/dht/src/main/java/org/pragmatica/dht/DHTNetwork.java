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
package org.pragmatica.dht;

import java.util.Set;

import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.ProtocolMessage;
import org.pragmatica.consensus.net.WriteOutcome;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.io.TimeSpan;


/// Minimal network abstraction for DHT inter-node messaging.
/// Core replicas and worker clients use the ClusterNetwork adapter to reach the core DHT ring.
@FunctionalInterface
public interface DHTNetwork {
    /// Send a protocol message to the target peer and return the synchronous local-transport outcome.
    ///
    /// Adapters that can detect immediate refusals (notably the QUIC-backed `ClusterNetwork` adapter) surface them;
    /// DHT quorum collectors use this outcome to fail-fast against unreachable replicas instead of waiting the per-op
    /// 10s timeout. A simple implementation is a single lambda that reports [WriteOutcome.Sent].
    ///
    /// See `aether/docs/specs/dht-resilience-spec.md` Layer 1 and Layer 3.
    Promise<WriteOutcome> send(NodeId target, ProtocolMessage message);

    /// Sends a request frame whose caller waits at most `offlineTtl`. A transport that buffers frames for a disconnected peer
    /// must not deliver this one after `offlineTtl` has passed. The default is the plain [#send(NodeId, ProtocolMessage)],
    /// which is right only for a network that holds nothing back; a buffering transport has to override it.
    default Promise<WriteOutcome> send(NodeId target, ProtocolMessage message, TimeSpan offlineTtl) {
        return send(target, message);
    }

    /// Currently-reachable peer set. Used by `DistributedDHTClient` to filter the static
    /// consistent-hash target list down to peers that can actually be addressed right now
    /// — the ring continues to describe ownership, this set adds runtime reachability.
    /// When the live intersection falls below quorum, the operation fails fast with
    /// `DHTError.QuorumNotReached` instead of stalling on unreachable targets until the
    /// per-op timeout.
    ///
    /// Default impl returns an empty set, treated by `DistributedDHTClient` as
    /// "filter disabled" — adapters with real connectivity introspection override.
    ///
    /// See `aether/docs/specs/dht-resilience-spec.md` Layer 2.
    default Set<NodeId> livePeers() {
        return Set.of();
    }

    /// The peers a write goes to and a catch-up asks: [#livePeers] plus the members that are leaving but still run (#4457).
    /// A leaving node stores and acknowledges writes until it closes its store to them, and it closes before it lists the keys
    /// it owes, so what it acknowledged is pushed. Until it closes to reads it has every write it acknowledged, and it may
    /// be the only holder left that has one. After either close it refuses, which counts as no answer. A client read does
    /// not go to it. Empty means "filter disabled", as for [#livePeers].
    ///
    /// Default impl is [#livePeers]: an adapter whose view does not tell leaving members apart has nothing to add.
    default Set<NodeId> runningPeers() {
        return livePeers();
    }
}
