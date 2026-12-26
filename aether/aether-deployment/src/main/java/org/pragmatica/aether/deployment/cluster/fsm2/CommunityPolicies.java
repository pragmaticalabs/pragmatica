// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster.fsm2;

import java.util.Map;

import org.pragmatica.aether.config.CommunitySizing;
import org.pragmatica.aether.config.cluster.CommunityPlacement;
import org.pragmatica.aether.config.cluster.CommunityPolicy;
import org.pragmatica.aether.config.cluster.StoredClusterConfig;
import org.pragmatica.aether.slice.kvstore.AetherValue.ClusterConfigValue;
import org.pragmatica.lang.Option;


/// The community policy the leader acts on (R-CF.16..18, #241, legacy `CommunityPolicyView`): the `[community_policy]` of the
/// COMMITTED cluster config when it carries one, otherwise the node-level sizing (`Settings`) with growth off. Reading it from the
/// committed config is what keeps a failover to a differently configured leader from changing the target or the floor of an existing
/// community.
public sealed interface CommunityPolicies {
    /// The committed policy, else the node-level fallback.
    static CommunityPolicy current(ClusterModel m, Ctx ctx) {
        return m.communityPolicy.or(() -> fallback(ctx.settings()));
    }

    static CommunityPolicy fallback(Settings settings) {
        return CommunityPolicy.communityPolicy(CommunitySizing.communitySizing(settings.communityTargetSize(),
                                                                               settings.communityViabilityFloor()));
    }

    /// Where the policies on the model come from (#4398).
    enum Origin {
        /// No configuration text is committed (none at all, or the bootstrap seed): the node-level sizing applies.
        DEFAULT,
        /// They were read from a committed text, the newest one that could be read.
        COMMITTED,
        /// A text is committed, it cannot be read, and this model has indexed no readable one: nobody knows the policies.
        UNKNOWN
    }

    /// The `[community_policy]` and the `[community.<id>]` placement policies (B-070) of a committed cluster config, put on the model with the
    /// config row, so the worker community choice (`Directory.place`) reads the committed row in commit order: the policy commit precedes
    /// every placement operation the reconciler derives from it, and so every node that operation provisions. Parsed once per committed config.
    static ClusterModel index(ClusterModel m, ClusterConfigValue value) {
        return StoredClusterConfig.storedClusterConfig(value.tomlContent()).fold(() -> policies(m,
                                                                                                Origin.DEFAULT,
                                                                                                Option.none(),
                                                                                                Map.of()),
                                                                                 config -> policies(m,
                                                                                                    Origin.COMMITTED,
                                                                                                    config.communityPolicy(),
                                                                                                    config.communities()),
                                                                                 _ -> unreadable(m));
    }

    /// True while the policies cannot be told: a caller assigns no worker and changes no community by a guessed one.
    static boolean unknown(ClusterModel m) {
        return m.communityPolicyOrigin == Origin.UNKNOWN;
    }

    private static ClusterModel policies(ClusterModel m,
                                         Origin origin,
                                         Option<CommunityPolicy> policy,
                                         Map<String, CommunityPlacement> placements) {
        m.communityPolicyOrigin = origin;
        m.communityPolicy = policy;
        m.communityPlacements = placements;

        return m;
    }

    // FER (degrade forward): guarantee: a text that cannot be read (#4398) changes no policy the last readable one set, and the leader never
    // halts on it. Mechanism: the policies on the model stay; with none read they are UNKNOWN and `Directory.place` and `Communities.run`
    // hold. The operator is told by `stored-cluster-config-unreadable` (the topology manager reads the same row).
    private static ClusterModel unreadable(ClusterModel m) {
        return m.communityPolicyOrigin == Origin.COMMITTED
               ? m
               : policies(m, Origin.UNKNOWN, Option.none(), Map.of());
    }

    record unused() implements CommunityPolicies {}
}
