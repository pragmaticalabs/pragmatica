// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster.fsm2;

import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;

import static org.pragmatica.lang.Option.some;


/// #3884: the licence to request a reconcile pass from INSIDE a pass. A pass is level-triggered (`Reconcile#run`): reading an unchanged model it
/// has nothing to add, so it must not cause another pass. The one legal self-request is the consequence of an edge the pass itself took, a
/// transition of a member set that a later pass reads differently.
///
/// The constructor is private and the only instance is handed out by the two factories below, each of which returns it only when the set
/// before and the set after differ at the node. A call site cannot hold an Edge for a transition that did not happen.
final class Edge {
    private static final Edge TAKEN = new Edge();

    private Edge() {}

    /// The licensed request from inside a pass: the transition this Edge witnesses changed the model a later pass reads. Reachable only through
    /// an Edge instance, so no call site can pass a null or absent licence (#3884).
    ClusterModel request(ClusterModel m, Ctx ctx) {
        return Reconcile.enqueue(m, ctx);
    }

    /// `node` entered the map: it was absent from `before` and is present in `after` (a departure is recorded, DepartureFlow#depart).
    static <V> Option<Edge> entered(PMap<NodeId, V> before, PMap<NodeId, V> after, NodeId node) {
        return some(TAKEN).filter(_ -> !before.containsKey(node) && after.containsKey(node));
    }

    /// `node` left the set: it was present in `before` and is absent from `after` (departed to joined, Joins#markJoined).
    static Option<Edge> left(PSet<NodeId> before, PSet<NodeId> after, NodeId node) {
        return some(TAKEN).filter(_ -> before.contains(node) && !after.contains(node));
    }
}
