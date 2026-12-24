// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.Arrays;
import java.util.List;

import org.pragmatica.aether.node.AetherNode;
import org.pragmatica.lang.io.TimeSpan;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// #4232 enforcer 1 (C-4232-1, am1, am2): the node's declared stop budget is the one authority over every stop-path wait.
///
/// - the budget covers the sum of the enumerated bounds, listed here independently of how `AetherNode` composes them;
/// - `Main`'s stop bound is at least the budget and at most the 30 s envelope operators size their grace periods to;
/// - every stop-path bound `AetherNode` declares is listed here, so a new one cannot be added without the budget being looked at.
///
/// Ember's bound (>= the budget) is pinned in `EmberClusterStopBoundTest` in the ember module, which depends on this one.
class StopBudgetTest {
    /// Operators and orchestrators size their stop grace periods to this; raising it is a user-visible change (am1).
    private static final TimeSpan ENVELOPE = timeSpan(30).seconds();
    private static final List<String> STOP_BOUND_NAME_ENDINGS = List.of("_STOP_FLUSH_BOUND",
                                                                        "_STOP_BOUND",
                                                                        "_CLOSE_BOUND",
                                                                        "_RELEASE_BOUND",
                                                                        "_REAP_BOUND",
                                                                        "LEADER_DEACTIVATION_BOUND");

    @Test
    void stopBudget_coversTheSumOfTheEnumeratedBounds_withTheLeaveWiringCloseAndSealerBesideTheBackupFlushAndReap() {
        var backup = AetherNode.BACKUP_STOP_FLUSH_BOUND.millis() + AetherNode.BACKUP_STOP_REAP_BOUND.millis();
        var leave = quorumLeaveMillis()
                    + AetherNode.DEPLOYMENT_WIRING_STOP_BOUND.millis()
                    + Math.max(AetherNode.SEALER_STOP_FLUSH_BOUND.millis(), AetherNode.COMPONENT_TEARDOWN_STOP_BOUND.millis());
        var beside = Math.max(backup, leave);
        var sequential = Math.max(AetherNode.FINAL_SNAPSHOT_STOP_BOUND.millis(), besideTheFinalSnapshotsMillis())
                         + AetherNode.CLUSTER_NODE_STOP_BOUND.millis()
                         + AetherNode.KV_STORE_CLOSE_BOUND.millis();

        assertThat(AetherNode.STOP_BUDGET.millis()).as("the declared stop budget %s covers the enumerated stop-path bounds", AetherNode.STOP_BUDGET)
                                                   .isGreaterThanOrEqualTo(beside + sequential);
    }

    /// The three waits the router quiesce stands behind, beside each other.
    private static long quorumLeaveMillis() {
        return Math.max(AetherNode.LEADER_DEACTIVATION_BOUND.millis(),
                        Math.max(AetherNode.DEPLOYMENT_DRAIN_STOP_BOUND.millis(), AetherNode.CONSUMER_CURSOR_STOP_FLUSH_BOUND.millis()));
    }

    /// The bounded waits the final storage snapshots run beside, one after another (#4419).
    private static long besideTheFinalSnapshotsMillis() {
        return AetherNode.CONFIG_FEED_RELEASE_BOUND.millis()
               + AetherNode.HTTP_LISTENER_STOP_BOUND.millis()
               + AetherNode.SHARED_SCOPE_CLOSE_BOUND.millis();
    }

    @Test
    void finalSnapshotBound_isFiveSeconds_andCostsNoBudget_whileItFitsTheWaitsItRunsBeside() {
        assertThat(AetherNode.FINAL_SNAPSHOT_STOP_BOUND).isEqualTo(timeSpan(5).seconds());
        assertThat(AetherNode.FINAL_SNAPSHOT_STOP_BOUND.millis()).isLessThanOrEqualTo(besideTheFinalSnapshotsMillis());
    }

    /// #4259: beside the node's drain, so the consumers' final cursor commits lengthen no stop. A longer bound would.
    @Test
    void consumerCursorFlushBound_isThreeSeconds_andTheBudgetStaysTwentyEight() {
        assertThat(AetherNode.CONSUMER_CURSOR_STOP_FLUSH_BOUND).isEqualTo(timeSpan(3).seconds());
        assertThat(AetherNode.STOP_BUDGET.millis()).isEqualTo(timeSpan(28).seconds().millis());
    }

    /// The backup flush is the crash-survival path (C-4232-1): no fit of the budget shortens it.
    @Test
    void backupFlushBound_staysTenSeconds() {
        assertThat(AetherNode.BACKUP_STOP_FLUSH_BOUND).isEqualTo(timeSpan(10).seconds());
    }

    /// C-4232-STOP: the wiring close sits in the branch beside the backup's, so its bound costs the budget nothing only while the leave, the close
    /// and the sealer fit within the flush plus the reap.
    @Test
    void deploymentWiringBound_costsNoBudget_whileTheLeaveBranchFitsTheBackupBranch() {
        var backup = AetherNode.BACKUP_STOP_FLUSH_BOUND.millis() + AetherNode.BACKUP_STOP_REAP_BOUND.millis();
        var leave = quorumLeaveMillis()
                    + AetherNode.DEPLOYMENT_WIRING_STOP_BOUND.millis()
                    + Math.max(AetherNode.SEALER_STOP_FLUSH_BOUND.millis(), AetherNode.COMPONENT_TEARDOWN_STOP_BOUND.millis());

        assertThat(leave).as("the leave branch fits inside the backup branch").isLessThanOrEqualTo(backup);
    }

    /// `NotificationDispatcher.JOIN_TIMEOUT_MILLIS` (cluster module, package-private) is 5 s; `DispatcherCloseJoinTest` pins that one.
    @Test
    void kvStoreCloseBound_matchesTheDispatcherJoinBound() {
        assertThat(AetherNode.KV_STORE_CLOSE_BOUND).isEqualTo(timeSpan(5_000).millis());
    }

    @Test
    void mainStopBound_isAtLeastTheBudget_andWithinTheEnvelope() {
        assertThat(Main.SHUTDOWN_TIMEOUT.millis()).as("Main's bound %s never cuts a stop that stays inside its own bounds", Main.SHUTDOWN_TIMEOUT)
                                                  .isGreaterThanOrEqualTo(AetherNode.STOP_BUDGET.millis());
        assertThat(Main.SHUTDOWN_TIMEOUT.millis()).as("Main's bound %s stays inside the %s envelope", Main.SHUTDOWN_TIMEOUT, ENVELOPE)
                                                  .isLessThanOrEqualTo(ENVELOPE.millis());
    }

    /// Every bound `AetherNode` declares for a stop-path wait must be one this test's sum knows. A new one fails here until it is
    /// added to the list below AND to the budget, instead of being silently outside it.
    @Test
    void everyDeclaredStopPathBound_isOneTheBudgetKnows() {
        var known = List.of("BACKUP_STOP_FLUSH_BOUND",
                            "BACKUP_STOP_REAP_BOUND",
                            "DEPLOYMENT_DRAIN_STOP_BOUND",
                            "CONSUMER_CURSOR_STOP_FLUSH_BOUND",
                            "DEPLOYMENT_WIRING_STOP_BOUND",
                            "SEALER_STOP_FLUSH_BOUND",
                            "COMPONENT_TEARDOWN_STOP_BOUND",
                            "LEADER_DEACTIVATION_BOUND",
                            "FINAL_SNAPSHOT_STOP_BOUND",
                            "CONFIG_FEED_RELEASE_BOUND",
                            "HTTP_LISTENER_STOP_BOUND",
                            "SHARED_SCOPE_CLOSE_BOUND",
                            "CLUSTER_NODE_STOP_BOUND",
                            "KV_STORE_CLOSE_BOUND");
        var declared = Arrays.stream(AetherNode.class.getDeclaredFields())
                             .filter(StopBudgetTest::isTimeSpanConstant)
                             .map(Field::getName)
                             .filter(StopBudgetTest::namesAStopBound)
                             .toList();

        assertThat(declared).as("AetherNode's declared stop-path bounds").containsExactlyInAnyOrderElementsOf(known);
    }

    private static boolean isTimeSpanConstant(Field field) {
        return field.getType() == TimeSpan.class && Modifier.isStatic(field.getModifiers());
    }

    private static boolean namesAStopBound(String name) {
        return STOP_BOUND_NAME_ENDINGS.stream().anyMatch(name::endsWith);
    }
}
