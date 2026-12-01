// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.lang.reflect.Method;
import java.util.Arrays;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// #3413 P10b edit round (G34): `da712a51e2` deleted three tests of `AetherNodeDrainSetObserverTest` with `DrainAssembly.leaderOnlyDrainRecordTick`.
/// One tripwire per deleted test, each naming the test that replaced it. A replacement that is deleted or renamed turns its tripwire red, so
/// the coverage the deleted test carried cannot leave without a decision.
class DeletedDrainTickTestsTripwireTest {
    @Test
    void ownRegistryTick_notLeader_feedsNothing_isReplacedBy_nonLeaderBroadcast_feedsItsAlertManagerNothing() {
        assertThat(testMethodsOf(DrainViewEditRoundNodeTest.class)).contains("nonLeaderBroadcast_feedsItsAlertManagerNothing");
    }

    @Test
    void ownRegistryTick_leader_feedsTheRegistryTargets_isReplacedBy_leaderBroadcast_isObservedByTheLeadersOwnAlertManager() {
        assertThat(testMethodsOf(DrainViewEditRoundNodeTest.class)).contains("leaderBroadcast_isObservedByTheLeadersOwnAlertManager");
    }

    @Test
    void formerLeader_withStaleRegistry_staysUnmarked_soTheNextCrashAlerts_isReplacedByItsRestatementOnTheBroadcastPath() {
        assertThat(testMethodsOf(DrainViewEditRoundNodeTest.class)).contains("formerLeader_withStaleRegistry_staysUnmarked_soTheNextCrashAlerts");
    }

    private static String[] testMethodsOf(Class<?> type) {
        return Arrays.stream(type.getDeclaredMethods())
                     .filter(method -> method.isAnnotationPresent(Test.class))
                     .map(Method::getName)
                     .toArray(String[]::new);
    }
}
