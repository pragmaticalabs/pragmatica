// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.consensus.drain;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.pragmatica.lang.Option;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.consensus.drain.DrainFixtures.A;
import static org.pragmatica.consensus.drain.DrainFixtures.B;
import static org.pragmatica.consensus.drain.DrainFixtures.end;
import static org.pragmatica.consensus.drain.DrainFixtures.open;
import static org.pragmatica.consensus.drain.DrainFixtures.view;

/// The holder replaces the view whole iff the revision is higher, and reports a change of `queue` or `ends` only
/// (r3:193-195): the fifth reconcile trigger must not fire on a revision bump alone.
class DrainViewHolderTest {
    private final DrainViewHolder holder = DrainViewHolder.drainViewHolder();

    @Test
    void offer_higherRevisionWithChangedQueue_replacesAndReportsChange() {
        var offered = view(5, List.of(open(A, 7, false)), List.of());

        assertThat(holder.offer(offered)).isTrue();
        assertThat(holder.current()).isEqualTo(offered);
    }

    @Test
    void offer_higherRevisionWithChangedEnds_replacesAndReportsChange() {
        var offered = view(5, List.of(), List.of(end(A, 7, EndCause.COMPLETED, true)));

        assertThat(holder.offer(offered)).isTrue();
        assertThat(holder.current()).isEqualTo(offered);
    }

    @Test
    void offer_higherRevisionWithEqualContent_replacesButReportsNoChange() {
        var content = List.of(open(A, 7, true));
        holder.offer(view(5, content, List.of()));

        assertThat(holder.offer(view(6, content, List.of()))).isFalse();
        assertThat(holder.current().revision()).isEqualTo(6);
    }

    @Test
    void offer_equalRevision_keepsTheHeldViewAndReportsNoChange() {
        var held = view(5, List.of(open(A, 7, false)), List.of());
        holder.offer(held);

        assertThat(holder.offer(view(5, List.of(open(B, 8, false)), List.of()))).isFalse();
        assertThat(holder.current()).isEqualTo(held);
    }

    @Test
    void offer_lowerRevision_keepsTheHeldViewAndReportsNoChange() {
        var held = view(5, List.of(open(A, 7, false)), List.of());
        holder.offer(held);

        assertThat(holder.offer(view(4, List.of(), List.of()))).isFalse();
        assertThat(holder.current()).isEqualTo(held);
    }

    @Test
    void offer_firstViewAtRevisionZero_isAccepted() {
        var offered = view(0, List.of(open(A, 7, false)), List.of());

        assertThat(holder.offer(offered)).isTrue();
        assertThat(holder.current()).isEqualTo(offered);
    }

    @Test
    void offer_firstEmptyViewAtRevisionZero_isAcceptedWithoutChange() {
        assertThat(holder.offer(view(0, List.of(), List.of()))).isFalse();
        assertThat(holder.current().revision()).isZero();
    }

    @Test
    void drainView_copiesItsLists() {
        var queue = new ArrayList<>(List.of(open(A, 7, false)));
        var held = view(1, queue, List.of());
        queue.clear();

        assertThat(held.queue()).hasSize(1);
    }

    @Test
    void onContentChange_runsOnceAfterAContentChange_andNotAfterARevisionBumpWithEqualContent() {
        var runs = new AtomicInteger();
        var content = List.of(open(A, 7, true));

        holder.onContentChange(runs::incrementAndGet);
        holder.offer(view(5, content, List.of()));
        holder.offer(view(6, content, List.of()));

        assertThat(runs).as("one content change, one run; the bump with equal content runs none").hasValue(1);
    }

    @Test
    void onContentChange_doesNotRunForAnOfferTheHolderRefuses() {
        var runs = new AtomicInteger();

        holder.offer(view(5, List.of(open(A, 7, false)), List.of()));
        holder.onContentChange(runs::incrementAndGet);
        holder.offer(view(5, List.of(open(B, 8, false)), List.of()));
        holder.offer(view(4, List.of(), List.of()));

        assertThat(runs).hasValue(0);
    }

    @Test
    void onContentChange_theReturnedActionRemovesTheListener() {
        var runs = new AtomicInteger();
        var cancel = holder.onContentChange(runs::incrementAndGet);

        cancel.run();
        holder.offer(view(5, List.of(open(A, 7, false)), List.of()));

        assertThat(runs).hasValue(0);
    }

    @Test
    void head_isTheFirstQueueTarget_startedOrNot_andNoneForAnEmptyQueue() {
        assertThat(view(1, List.of(), List.of()).head()).isEqualTo(Option.none());
        assertThat(view(1, List.of(open(A, 7, false), open(B, 8, false)), List.of()).head()).isEqualTo(Option.some(A));
    }
}
