// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.

package org.pragmatica.aether.node;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// Ruling C-D7U2-1 Q-D dropped the artifact WARN wiring: the artifact store no longer keeps metadata under DHT keys (pointers live
/// in the KV store, manifests in storage), so no DHT miss is an artifact miss. Assembling an `AetherNode` is too heavy to drive from
/// a unit test, so this is a SOURCE-LEVEL tripwire: it pins that the artifact-repo client is the unobserved base client and that
/// the cache client stays scoped from that base.
class DhtResolveObserverWiringTest {
    @Test
    void assembly_artifactRepoDhtClientIsTheUnobservedBase() {
        var source = AssemblySource.spaced();

        assertThat(source).containsOnlyOnce("var dhtClient = baseDhtClient;")
                          .doesNotContain("withResolveFallbackObserver")
                          .doesNotContain("isArtifactMetadataKeyHex");
    }

    @Test
    void assembly_scopesTheCacheClientFromTheUnobservedBase() {
        var source = AssemblySource.spaced();

        // #1777 track 1: still scoped from the unobserved base; the declaration is now read live from the committed
        // `[cache]` section through a supplier
        assertThat(source).containsOnlyOnce("var cacheDhtClient = baseDhtClient.scoped(cacheDhtConfig::get);");
    }
}
