// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.ember;

import org.pragmatica.aether.deployment.membership.MembershipConfig;
import org.pragmatica.aether.node.AetherNode;
import org.pragmatica.aether.node.AetherNodeConfig;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.io.TimeSpan;

/// Gives every node of an Ember cluster a `membership.split_timeout` of 5 s instead of the default 15 s
/// ([MembershipConfig#DEFAULT_SPLIT_TIMEOUT]). For classes that wait for a lost core to be evicted and are not about how long that takes:
/// the membership keeps a suspect core counted for one split timeout, and auto-heal waits one more before it provisions.
///
/// 5 s is the SWIM convergence time the default is sized against.
/// `MembershipConfigSplitTimeoutOrderingTest` states the default of 15 s.
///
/// Not for tests that assert on replacements. The split timeout is also the membership's join grace, and 5 s lies below SWIM's own join grace
/// of about 12 s (the default lies above it, so that SWIM decides first): a replacement that is slow to become healthy can be reaped before
/// SWIM has given it up.
final class ShortSplitTimeout {
    static final TimeSpan SPLIT_TIMEOUT = TimeSpan.timeSpan(5).seconds();

    private ShortSplitTimeout() {}

    static EmberCluster withShortSplitTimeout(EmberCluster cluster) {
        cluster.nodeFactoryForTest((config, exit) -> AetherNode.aetherNode(shortened(config), exit));

        return cluster;
    }

    private static AetherNodeConfig shortened(AetherNodeConfig c) {
        return new AetherNodeConfig(c.topology(),
                                    c.protocol(),
                                    c.sliceAction(),
                                    c.sliceConfig(),
                                    c.managementPort(),
                                    c.artifactRepo(),
                                    c.cache(),
                                    c.tls(),
                                    c.quicTls(),
                                    c.appHttp(),
                                    c.controllerConfig(),
                                    c.configProvider(),
                                    c.environment(),
                                    c.autoHeal(),
                                    c.observability(),
                                    c.atomicity(),
                                    c.activationGated(),
                                    c.timeouts(),
                                    c.certificateProvider(),
                                    c.workerConfig(),
                                    c.deploymentDefaults(),
                                    c.managementHttpProtocol(),
                                    c.storageConfig(),
                                    c.backupConfig(),
                                    Option.some(new MembershipConfig(SPLIT_TIMEOUT)),
                                    c.streaming(),
                                    c.clusterName(),
                                    c.storageEncryption(),
                                    c.alerts(),
                                    c.clusterSecret());
    }
}
