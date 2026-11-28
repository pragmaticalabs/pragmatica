// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster.fsm2;

import java.util.List;
import java.util.Map;

import org.pragmatica.aether.slice.kvstore.AetherKey.ActivationDirectiveKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.DirectiveReceiptKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.ActivationDirectiveValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DirectiveReceiptValue;
import org.pragmatica.aether.slice.kvstore.CommunityState;
import org.pragmatica.consensus.NodeId;

import org.junit.jupiter.api.Test;

import static org.pragmatica.aether.deployment.cluster.fsm2.Fixtures.*;
import static org.assertj.core.api.Assertions.assertThat;


/// #3828 part B, ruling S2 (design 4.2, "worded by check G7"): every input to the decision to issue is a committed KV fact. `mayIssue` reads the
/// receipt mirror alone, so no value of the leader's token registry (`ClusterModel.admissions`) changes whether a directive is issued, nor what the
/// issued directive mutation is. Two layers, each of which fails when a token reaches the decision:
/// - the builder: `Directory.issue` over a model where a receipt binds the node returns nothing, and over a model with none returns the same pair,
///   for every admission the registry can hold under that node id;
/// - the FSM: a join under a receipt-bound id, whatever process it carries, drafts no directive; the join stays pending and is issued once the
///   receipt is retired.
class IssueSidePropertyTest {
    private static final NodeId WORKER = node("issue-s2-worker");

    private static final DirectiveReceiptValue RECEIPT_VALUE = DirectiveReceiptValue.directiveReceiptValue(ActivationDirectiveValue.WORKER);

    private static final ActivationDirectiveValue DIRECTIVE = ActivationDirectiveValue.worker("c1", "");
    private static final List<Long> TOKENS = List.of(0L, 1L, 21L, 22L, 0x4444L, Long.MAX_VALUE, -1L);

    // -- the builder ------------------------------------------------------------------------------------------------------------------------
    @Test
    void issue_underAReceipt_returnsNothing_forEveryAdmission() {
        var bound = model(true);

        assertThat(Directory.issue(bound, WORKER, DIRECTIVE)).as("no admission registered").isEmpty();
        TOKENS.forEach(token -> {
            bound.admissions = bound.admissions.put(WORKER, new Admission(process(token)));
            assertThat(Directory.issue(bound, WORKER, DIRECTIVE)).as("admission token %s", token)
                      .isEmpty();
        });
    }

    @Test
    void issue_withoutAReceipt_returnsTheSamePair_forEveryAdmission() {
        var free = model(false);
        var expected = Directory.issue(free, WORKER, DIRECTIVE);

        assertThat(expected).as("the pair: the directive put and the receipt put").hasSize(2);
        assertThat(expected.stream().map(mutation -> mutation.key()).toList()).as("the pair's keys")
                  .containsExactly(new ActivationDirectiveKey(WORKER),
                                   new DirectiveReceiptKey(WORKER));
        assertThat(expected.stream()
                           .allMatch(mutation -> mutation.expected()
                                                         .isEmpty() && mutation.replacement()
                                                                               .isPresent())).as("each put expects its key absent")
                  .isTrue();
        TOKENS.forEach(token -> {
            free.admissions = free.admissions.put(WORKER, new Admission(process(token)));
            assertThat(Directory.issue(free, WORKER, DIRECTIVE)).as("admission token %s", token)
                      .isEqualTo(expected);
        });
    }

    @Test
    void mayIssue_isFalseExactlyWhenTheMirrorBindsTheNode() {
        assertThat(Directory.mayIssue(model(true).receipts, WORKER)).isFalse();
        assertThat(Directory.mayIssue(model(false).receipts, WORKER)).isTrue();
        assertThat(Directory.mayIssue(model(true).receipts,
                                      node("another-node"))).as("the receipt is per node id")
                  .isTrue();
    }

    private static ClusterModel model(boolean bound) {
        var m = new ClusterModel();

        if (bound) {
            m.receipts = m.receipts.put(WORKER, RECEIPT_VALUE);
        }

        return m;
    }

    // -- the FSM ----------------------------------------------------------------------------------------------------------------------------
    /// A worker of an ACTIVE community whose receipt stands and who has no directive (the operator removed it, or the leader before it issued).
    private static MbWorld boundWithoutDirective() {
        var w = MbWorld.world(CORE_1).seams(seams -> seams.withMemberSource(Map.of(WORKER, "default")));

        w.community("c1", 5, CommunityState.ACTIVE);
        w.h.seedQuietly(new DirectiveReceiptKey(WORKER), RECEIPT_VALUE);

        return w.activate();
    }

    @Test
    void aJoinUnderABoundId_draftsNoDirective_whateverProcessItCarries() {
        TOKENS.forEach(token -> {
            var w = boundWithoutDirective();

            w.h.deliver(new ClusterInput.WorkerJoin(WORKER, w.admit(WORKER, token)));
            w.h.advanceBySeconds(10);
            assertThat(w.present(new ActivationDirectiveKey(WORKER))).as("no directive under the bound id, token %s",
                                                                         token)
                      .isFalse();
            assertThat(w.h.submits(ClusterModel.SubmitKind.DIRECTIVE)).as("no directive transaction, token %s", token)
                      .isEmpty();
        });
    }

    @Test
    void aWithheldJoin_staysPending_andIsIssuedOnceTheReceiptIsRetired() {
        var w = boundWithoutDirective();

        w.h.deliver(new ClusterInput.WorkerJoin(WORKER, w.admit(WORKER, 21L)));
        w.h.advanceBySeconds(10);
        assertThat(w.present(new ActivationDirectiveKey(WORKER))).as("precondition: withheld under the receipt")
                  .isFalse();
        w.h.seedRemove(new DirectiveReceiptKey(WORKER));
        w.h.advanceBySeconds(10);
        assertThat(w.present(new ActivationDirectiveKey(WORKER))).as("the pending join is issued once the receipt is retired")
                  .isTrue();
        assertThat(w.stored(new DirectiveReceiptKey(WORKER))).as("with a new receipt")
                  .isEqualTo(org.pragmatica.lang.Option.some(RECEIPT_VALUE));
    }
}
