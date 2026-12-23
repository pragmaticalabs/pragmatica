// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.node.machine;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceObservedState;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.consensus.rabia.CorrelationId;
import org.pragmatica.lang.Option;

import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;


/// The one observed write in flight for a key (spec R-3.4.9 (2)). `commands` is resubmitted unchanged on a retry, so a
/// retry is the same version-fenced Put (R-3.4.4); `cycle` counts FAILED-write cycles (N19). `probing` is the write probe's
/// state for the current attempt (spec O1, R-3.4.4).
///
/// `submissionId` is the id the current attempt submitted `commands` under (#4333). Across all attempts and probes of one write,
/// two consecutive submissions share an id if and only if their lists are equal: a retry keeps the id unless a probe sent another
/// list last, and then it takes a new one. Under the old id consensus could answer the retry from the attempt before that list.
/// The one exception is a refused submission (#4334): its id is refused every time, so the next submission takes a new id for any list.
/// `refused`: the state machine refused a submission of this write. From then on `commands` is not sent again: later attempts send
/// nothing themselves, and only their probes submit, each a batch built from the current mirror.
/// `correlation` names one attempt, for its settlement and its timers.
public record InFlight(long correlation,
                       CorrelationId submissionId,
                       long version,
                       SliceObservedState state,
                       List<KVCommand<AetherKey>> commands,
                       int attempt,
                       Purpose purpose,
                       int cycle,
                       boolean refused,
                       Probing probing) {
    /// The write probe's state for one attempt (spec R-3.4.4, O1).
    ///
    /// - `builders`: the local steps that built this batch's other commands (BUILD_LEGS, DESCRIBE_ACTIVE, PREPARE_TEARDOWN), in
    ///   order. A probe runs the same steps again, so its batch is built afresh from the current mirror and the batch built at
    ///   first submission is never replayed. Empty: the batch is the observed command alone.
    /// - `submittedAtMs`: when the attempt was submitted, for the sensor's elapsed time.
    /// - `fired`: how many probes of this attempt have fired.
    /// - `resubmissions`: the correlations of this attempt's probe resubmissions. Their settlements are metric-only: they never
    ///   advance the attempt counter and never start a retry.
    /// - `rebuild`: the rebuild a probe has under way, if any.
    /// - `last`: the list submitted last for this write, by its attempt or by a probe, with its id (#4333). It starts as the
    ///   attempt's own; the next submission repeats the id only for an equal list. None once the state machine refused it (#4334).
    public record Probing(List<LocalStep> builders,
                          long submittedAtMs,
                          int fired,
                          List<Long> resubmissions,
                          Option<Rebuild> rebuild,
                          Option<Submission> last) {
        public Probing {
            builders = List.copyOf(builders);
            resubmissions = List.copyOf(resubmissions);
        }

        public static Probing probing(List<LocalStep> builders, Submission first) {
            return new Probing(builders, 0L, 0, List.of(), none(), some(first));
        }

        public Probing submittedAt(long now) {
            return new Probing(builders, now, fired, resubmissions, rebuild, last);
        }

        public Probing probed() {
            return new Probing(builders, submittedAtMs, fired + 1, resubmissions, rebuild, last);
        }

        public Probing rebuilding(Rebuild next) {
            return new Probing(builders, submittedAtMs, fired, resubmissions, some(next), last);
        }

        public Probing notRebuilding() {
            return new Probing(builders, submittedAtMs, fired, resubmissions, none(), last);
        }

        public Probing resubmitted(long correlation, Submission submission) {
            var all = new ArrayList<>(resubmissions);

            all.add(correlation);

            return new Probing(builders, submittedAtMs, fired, all, none(), some(submission));
        }

        public Probing restarted(Option<Submission> next) {
            return new Probing(builders, 0L, 0, List.of(), none(), next);
        }

        /// The submission to send `commands` under: see [Submission#followedBy]; a new one when the last was refused.
        public Submission next(List<KVCommand<AetherKey>> commands, Supplier<CorrelationId> newId) {
            return last.map(submission -> submission.followedBy(commands, newId))
                       .or(() -> Submission.submission(newId.get(),
                                                       commands));
        }

        /// Submission `refused` never applies (#4334): forgotten if it is the last one, so it is not repeated.
        private Probing withoutRefused(CorrelationId refused) {
            return new Probing(builders,
                               submittedAtMs,
                               fired,
                               resubmissions,
                               rebuild,
                               last.filter(submission -> !submission.submissionId()
                                                                    .equals(refused)));
        }

        /// The last submission, when `correlation` names the probe that sent it.
        private Option<Submission> lastSentBy(long correlation) {
            return last.filter(_ -> !resubmissions.isEmpty() && resubmissions.indexOf(correlation) == resubmissions.size() - 1);
        }
    }

    /// A list handed to consensus, and the id it was submitted under.
    public record Submission(CorrelationId submissionId, List<KVCommand<AetherKey>> commands) {
        public Submission {
            commands = List.copyOf(commands);
        }

        public static Submission submission(CorrelationId submissionId, List<KVCommand<AetherKey>> commands) {
            return new Submission(submissionId, commands);
        }

        /// The submission that follows this one: the same if `next` is the same list, otherwise a new decision with a new id. Only the
        /// last list counts, so a list that returns after another one is a new decision too.
        public Submission followedBy(List<KVCommand<AetherKey>> next, Supplier<CorrelationId> newId) {
            return next.equals(commands)
                   ? this
                   : submission(newId.get(), next);
        }
    }

    /// A probe's rebuild under way, started by probe number `probe` (its resubmission carries that index, not a later tick's): `token` is the running local step's token, `remaining` the steps after it, `collected` what the
    /// finished steps produced.
    public record Rebuild(long token, List<LocalStep> remaining, List<LegCommand> collected, int probe) {
        public Rebuild {
            remaining = List.copyOf(remaining);
            collected = List.copyOf(collected);
        }

        public static Rebuild rebuild(List<LocalStep> steps, int probe) {
            return new Rebuild(0L, steps, List.of(), probe);
        }

        public Rebuild collecting(List<LegCommand> commands) {
            var all = new ArrayList<>(collected);

            all.addAll(commands);

            return new Rebuild(token, remaining, all, probe);
        }

        public Rebuild next(long newToken) {
            return new Rebuild(newToken,
                               remaining.subList(1, remaining.size()),
                               collected,
                               probe);
        }
    }

    /// Why the write was made. Decides what its confirmation or its exhaustion leads to.
    public enum Purpose {
        /// A step of the live chain.
        CHAIN,
        /// A FAILED row (N3, N5, N6, N14, N19).
        FAILED,
        /// The witnessed Remove of the node's own tombstone (R-1.6.3).
        TOMBSTONE_REMOVE
    }

    public InFlight {
        commands = List.copyOf(commands);
    }

    public static InFlight inFlight(long correlation,
                                    CorrelationId submissionId,
                                    long version,
                                    SliceObservedState state,
                                    List<KVCommand<AetherKey>> commands,
                                    Purpose purpose,
                                    int cycle) {
        return inFlight(correlation, submissionId, version, state, commands, purpose, cycle, List.of());
    }

    public static InFlight inFlight(long correlation,
                                    CorrelationId submissionId,
                                    long version,
                                    SliceObservedState state,
                                    List<KVCommand<AetherKey>> commands,
                                    Purpose purpose,
                                    int cycle,
                                    List<LocalStep> builders) {
        return new InFlight(correlation,
                            submissionId,
                            version,
                            state,
                            commands,
                            1,
                            purpose,
                            cycle,
                            false,
                            Probing.probing(builders, Submission.submission(submissionId, commands)));
    }

    /// The next attempt: the same `commands`, under the same id only if they were also submitted last. After a refusal (#4334) it
    /// submits nothing, so the id and the last submission stay as they are.
    public InFlight retried(long newCorrelation, Supplier<CorrelationId> newId) {
        return refused
               ? nextAttempt(newCorrelation, submissionId, probing.last())
               : resending(newCorrelation, probing.next(commands, newId));
    }

    private InFlight resending(long newCorrelation, Submission submission) {
        return nextAttempt(newCorrelation, submission.submissionId(), some(submission));
    }

    private InFlight nextAttempt(long newCorrelation, CorrelationId id, Option<Submission> last) {
        return new InFlight(newCorrelation,
                            id,
                            version,
                            state,
                            commands,
                            attempt + 1,
                            purpose,
                            cycle,
                            refused,
                            probing.restarted(last));
    }

    /// The submission that `settled` names, an attempt's or a probe's, was refused by the state machine (#4334).
    public InFlight withRefused(long settled) {
        return settled == correlation || probing.resubmissions()
                                                .contains(settled)
               ? new InFlight(correlation,
                              submissionId,
                              version,
                              state,
                              commands,
                              attempt,
                              purpose,
                              cycle,
                              true,
                              withoutRefused(settled))
               : this;
    }

    private Probing withoutRefused(long settled) {
        var refusedId = settled == correlation
                        ? some(submissionId)
                        : probing.lastSentBy(settled).map(Submission::submissionId);

        return refusedId.map(probing::withoutRefused)
                        .or(probing);
    }

    public InFlight withProbing(Probing next) {
        return new InFlight(correlation, submissionId, version, state, commands, attempt, purpose, cycle, refused, next);
    }

    /// The observed command of the batch: the fenced Put, or the witnessed Remove of a tombstone. It is always first.
    public KVCommand<AetherKey> observedCommand() {
        return commands.getFirst();
    }
}
