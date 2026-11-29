// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.metrics;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.pragmatica.cluster.metrics.ClusterSyncMessage.ClusterSyncPing;
import org.pragmatica.consensus.drain.DrainView;
import org.pragmatica.consensus.drain.DrainViewHolder;
import org.pragmatica.lang.Option;

import static org.assertj.core.api.Assertions.assertThat;

/// #3413 P10b pins (lane `oss/internal/s56/facts-i3413-p10b.md`): the ping's shape and the two injection seams (r3:189-217).
/// The behaviour (INV-L4, the receiver's offer, the leader's own holder) is in `DrainViewStampTest`.
class DrainViewWireTripwireTest {
    @Test
    void thePingCarriesTheViewBesideTheKeptDrainNodes() {
        assertThat(componentNames()).contains("drainView", "drainNodes");
        assertThat(ClusterSyncPing.class.getRecordComponents()[componentNames().indexOf("drainView")]
                                        .getGenericType()
                                        .getTypeName()).isEqualTo(Option.class.getName() + "<" + DrainView.class.getName() + ">");
    }

    @Test
    void theSchedulerTakesTheStampAndTheCollectorTakesTheHolder() {
        assertThat(methodNames(ClusterSyncScheduler.class)).contains("setDrainViewStamp");
        assertThat(methodNames(ClusterSyncCollector.class)).contains("setDrainViewHolder");
        assertThat(Arrays.stream(ClusterSyncCollector.class.getMethods())
                         .filter(method -> method.getName().equals("setDrainViewHolder"))
                         .map(method -> method.getParameterTypes()[0])
                         .toList()).containsExactly(DrainViewHolder.class);
    }

    /// The control: the helpers read real members, so the "does not contain" pins can fail.
    @Test
    void theReflection_findsKnownMembers() {
        assertThat(componentNames()).contains("sender", "carriesAuthority");
        assertThat(methodNames(ClusterSyncScheduler.class)).contains("setDrainTargets");
        assertThat(methodNames(ClusterSyncCollector.class)).contains("setDrainSetObserver");
    }

    private static List<String> componentNames() {
        return Arrays.stream(ClusterSyncPing.class.getRecordComponents())
                     .map(component -> component.getName())
                     .toList();
    }

    private static List<String> methodNames(Class<?> type) {
        return Arrays.stream(type.getMethods())
                     .map(Method::getName)
                     .toList();
    }
}
