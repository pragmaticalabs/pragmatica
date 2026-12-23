// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.worker.governor;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

import org.pragmatica.aether.slice.kvstore.AetherValue.GovernorAnnouncementValue;
import org.pragmatica.cluster.state.kvstore.IncarnationTag;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.concurrent.CancellableTask;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.SharedScheduler;
import org.pragmatica.swim.SwimMember;


/// Worker-side nomination and renewal. Only a core-committed response activates a governor.
public interface GovernorAnnouncer {
    AtomicLong REQUEST_IDS = new AtomicLong();
    TimeSpan DEFAULT_REANNOUNCE_INTERVAL = TimeSpan.timeSpan(30).seconds();
    String communityId();

    @Contract
    void start();

    @Contract
    void stop();

    @Contract
    void onMembershipChange(List<SwimMember> members);

    /// The re-announce timer's tick, and the only request that asks the core to re-commit an unchanged announcement
    /// (#2542): it keeps the committed `announcedAt` fresh. A membership change never does.
    @Contract
    void refresh();

    boolean isGovernor();
    Option<NodeId> currentGovernor();

    /// `incarnation` reads the incarnation tag of the content `committed` reads from.
    static GovernorAnnouncer governorAnnouncer(NodeId self,
                                               Supplier<String> community,
                                               Supplier<String> address,
                                               Supplier<Option<GovernorAnnouncementValue>> committed,
                                               Supplier<IncarnationTag> incarnation,
                                               BooleanSupplier eligible,
                                               Function<GovernorAuthorityMessage.Request, Promise<GovernorAuthorityMessage.Response>> request) {
        return governorAnnouncer(self,
                                 community,
                                 address,
                                 committed,
                                 incarnation,
                                 eligible,
                                 request,
                                 DEFAULT_REANNOUNCE_INTERVAL);
    }

    /// `reannounceInterval` is the timer's period; the default is the one the core's freshness window is sized from.
    static GovernorAnnouncer governorAnnouncer(NodeId self,
                                               Supplier<String> community,
                                               Supplier<String> address,
                                               Supplier<Option<GovernorAnnouncementValue>> committed,
                                               Supplier<IncarnationTag> incarnation,
                                               BooleanSupplier eligible,
                                               Function<GovernorAuthorityMessage.Request, Promise<GovernorAuthorityMessage.Response>> request,
                                               TimeSpan reannounceInterval) {
        record Grant(IncarnationTag incarnation, GovernorAnnouncementValue authority) {
            static Grant grant(IncarnationTag incarnation, GovernorAnnouncementValue authority) {
                return new Grant(incarnation, authority);
            }
        }
        record announcer(NodeId self,
                         Supplier<String> community,
                         Supplier<String> address,
                         Supplier<Option<GovernorAnnouncementValue>> committed,
                         Supplier<IncarnationTag> incarnation,
                         BooleanSupplier eligible,
                         Function<GovernorAuthorityMessage.Request, Promise<GovernorAuthorityMessage.Response>> request,
                         TimeSpan reannounceInterval,
                         AtomicBoolean started,
                         AtomicBoolean pending,
                         AtomicBoolean refreshDue,
                         AtomicLong sequence,
                         AtomicReference<List<SwimMember>> members,
                         AtomicReference<Option<Grant>> granted,
                         CancellableTask timer) implements GovernorAnnouncer {
            @Override
            public String communityId() {
                return community.get();
            }

            @Override
            @Contract
            public void start() {
                if (started.compareAndSet(false, true)) {
                    timer.set(SharedScheduler.scheduleAtFixedRate(this::refresh, reannounceInterval));
                }
            }

            @Override
            @Contract
            public void stop() {
                started.set(false);
                sequence.set(-1);
                refreshDue.set(false);
                granted.set(Option.none());
                timer.cancel();
            }

            @Override
            public boolean isGovernor() {
                return started.get()
                       && eligible.getAsBoolean()
                       && authority(incarnation.get()).filter(value -> !value.dissolved() && value.governorId()
                                                                                                  .equals(self))
                                   .isPresent();
            }

            @Override
            public Option<NodeId> currentGovernor() {
                return governorUnder(incarnation.get());
            }

            private Option<NodeId> governorUnder(IncarnationTag tag) {
                return authority(tag).filter(value -> !value.dissolved())
                                .map(GovernorAnnouncementValue::governorId);
            }

            /// A grant counts only under the incarnation it was asked for in (#4334): after a restore it is the answer of another cluster.
            private Option<GovernorAnnouncementValue> authority(IncarnationTag tag) {
                var local = committed.get();
                var acknowledged = granted.get().filter(grant -> grant.incarnation()
                                                                      .equals(tag)).map(Grant::authority);

                return local.filter(value -> value.communityTerm() >= acknowledged.map(GovernorAnnouncementValue::communityTerm)
                                                                                  .or(-1L))
                            .orElse(acknowledged);
            }

            @Override
            @Contract
            public void onMembershipChange(List<SwimMember> alive) {
                members.set(List.copyOf(alive));
                nominate();
            }

            /// The flag outlives a tick that found a request in flight, so the next request (edge or tick) carries it
            /// until a grant answers it.
            @Override
            @Contract
            public void refresh() {
                refreshDue.set(true);
                nominate();
            }

            @Contract
            private void nominate() {
                if (!started.get() || !eligible.getAsBoolean() || pending.get()) {
                    return;
                }
                // Read before the term (#4334): content installed in between leaves an old tag on a new term, which a core refuses, never a
                // new tag on an old term.
                var tag = incarnation.get();
                var election = GovernorElection.evaluateReadyNomination(self, members.get(), governorUnder(tag));

                if (! (election instanceof GovernorState.Governor) || !pending.compareAndSet(false, true)) {
                    return;
                }

                var id = REQUEST_IDS.incrementAndGet();
                var refreshing = refreshDue.get();

                sequence.set(id);
                var proposal = new GovernorAuthorityMessage.Request(self,
                                                                    community.get(),
                                                                    id,
                                                                    authority(tag).map(GovernorAnnouncementValue::communityTerm)
                                                                             .or(0L),
                                                                    tag,
                                                                    address.get(),
                                                                    refreshing);

                request.apply(proposal)
                       .withSuccess(response -> accept(id, tag, refreshing, response))
                       .withFailure(cause -> org.slf4j.LoggerFactory.getLogger(GovernorAnnouncer.class)
                                                                    .debug("Governor nomination deferred: {}",
                                                                           cause.message()))
                       .withResult(_ -> pending.set(false));
            }

            @Contract
            private void accept(long id,
                                IncarnationTag tag,
                                boolean refreshed,
                                GovernorAuthorityMessage.Response response) {
                if (started.get() && sequence.get() == id && response.requestId() == id && response.communityId()
                                                                                                   .equals(community.get())) {
                    granted.set(response.authority().map(value -> Grant.grant(tag, value)));
                    if (refreshed && response.authority().isPresent()) {
                        refreshDue.set(false);
                    }
                }
            }
        }

        return new announcer(self,
                             community,
                             address,
                             committed,
                             incarnation,
                             eligible,
                             request,
                             reannounceInterval,
                             new AtomicBoolean(),
                             new AtomicBoolean(),
                             new AtomicBoolean(),
                             new AtomicLong(),
                             new AtomicReference<>(List.of()),
                             new AtomicReference<>(Option.none()),
                             CancellableTask.cancellableTask());
    }
}
