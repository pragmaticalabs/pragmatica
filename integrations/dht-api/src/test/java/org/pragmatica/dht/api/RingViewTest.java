// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.dht.api;

import java.util.HashSet;
import java.util.Set;

import org.pragmatica.consensus.NodeId;

import org.junit.jupiter.api.Test;

import static org.pragmatica.dht.api.RingId.Global.global;
import static org.pragmatica.dht.api.RingView.ringView;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;


/// A [RingView] is the value [RingViewStore#applyView] fences (D-I9): once constructed, its view sets never change,
/// whatever the caller does to the sets it passed in and whichever path built the view. The enforcer is the canonical
/// constructor, the one path every construction (factory, direct, generated decode) passes through.
class RingViewTest {
    private static final NodeId FIRST = NodeId.randomNodeId();
    private static final NodeId SECOND = NodeId.randomNodeId();
    private static final NodeId OTHER = NodeId.randomNodeId();

    @Test
    void constructor_keepsViews_whenSourceSetsAreMutatedAfterwards() {
        var write = new HashSet<>(Set.of(FIRST, SECOND));
        var read = new HashSet<>(Set.of(FIRST, SECOND));
        var view = new RingView(global(), 1, 1, 0, 2, 2, write, read);

        write.add(OTHER);
        read.clear();

        assertThat(view.writeView()).containsExactlyInAnyOrder(FIRST, SECOND);
        assertThat(view.readView()).containsExactlyInAnyOrder(FIRST, SECOND);
    }

    @Test
    void constructor_refusesMutation_ofTheStoredViews() {
        var view = new RingView(global(), 1, 1, 0, 2, 2, new HashSet<>(Set.of(FIRST)), new HashSet<>(Set.of(FIRST)));

        assertThatThrownBy(() -> view.writeView().add(OTHER)).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> view.readView().clear()).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void ringView_keepsViews_whenSourceSetsAreMutatedAfterwards() {
        var write = new HashSet<>(Set.of(FIRST, SECOND));
        var read = new HashSet<>(Set.of(FIRST, SECOND));
        var view = ringView(global(), 1, 1, 0, 2, 2, write, read);

        write.add(OTHER);
        read.clear();

        assertThat(view.writeView()).containsExactlyInAnyOrder(FIRST, SECOND);
        assertThat(view.readView()).containsExactlyInAnyOrder(FIRST, SECOND);
    }
}
