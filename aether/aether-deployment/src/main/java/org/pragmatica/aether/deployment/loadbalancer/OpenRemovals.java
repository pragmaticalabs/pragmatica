// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.loadbalancer;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.OwnerLifetime;
import org.pragmatica.utility.react.ReactExecutor;
import org.pragmatica.utility.warning.OperatorWarningCode;
import org.pragmatica.utility.warning.OperatorWarningSink;
import org.pragmatica.utility.warning.OperatorWarnings;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.pragmatica.lang.Unit.unit;


/// The removals of routes and nodes one leadership still owes the load balancer (#4548).
///
/// FER: a removal the provider refused stays open and is tried again with the next change that touches the balancer, and on a timer
/// for the first [#TIMED_RETRIES] failures, because no periodic pass exists and a next change may never come. After those it waits for
/// a change or for the next activation, whose reconcile sends the whole state. The second failure raises
/// `load-balancer-removal-failed`; the end of the open removal raises its recovery.
///
/// An attempt runs only while it is the current entry of its subject, and [#served] takes the entry away when the route or node is
/// added again: a retry that has not yet called the provider never removes what is served again. A call already at the provider
/// is not recalled; its order against the later add is the provider's.
final class OpenRemovals {
    static final int TIMED_RETRIES = 8;
    private static final Logger log = LoggerFactory.getLogger(OpenRemovals.class);
    private static final int WARN_AT = 2;
    private static final long RETRY_BASE_SECONDS = 10L;
    private static final long RETRY_CAP_SECONDS = 300L;

    private final ReactExecutor react;
    private final OwnerLifetime lifetime;
    private final Supplier<OperatorWarningSink> warnings;
    private final Map<String, Attempt> open = new ConcurrentHashMap<>();

    private OpenRemovals(ReactExecutor react, OwnerLifetime lifetime, Supplier<OperatorWarningSink> warnings) {
        this.react = react;
        this.lifetime = lifetime;
        this.warnings = warnings;
    }

    static OpenRemovals openRemovals(ReactExecutor react,
                                     OwnerLifetime lifetime,
                                     Supplier<OperatorWarningSink> warnings) {
        return new OpenRemovals(react, lifetime, warnings);
    }

    /// Records the removal as the current one of `subject` and returns its first attempt, for the caller to run. Call it where the
    /// change is absorbed, not in the reaction: a later [#served] must find it.
    Runnable begin(String subject, Supplier<Promise<Unit>> removal) {
        var attempt = open.compute(subject, (_, prior) -> Attempt.attempt(removal, failuresOf(prior)));

        return () -> run(subject, attempt);
    }

    /// The route or node is in service again, so nothing is left to remove.
    Unit served(String subject) {
        Option.option(open.remove(subject))
              .filter(Attempt::warned)
              .onPresent(_ -> raiseSettled(subject, "it is in service again"));

        return unit();
    }

    /// Tries every open removal that has no attempt running.
    Unit retryAll() {
        open.keySet().forEach(this::retry);

        return unit();
    }

    /// The end of the leadership: no retry runs after it, and the open warnings are closed because the next leader sends the whole state.
    Unit close() {
        lifetime.end();
        open.forEach((subject, _) -> closeOne(subject));

        return unit();
    }

    @Contract
    private void closeOne(String subject) {
        Option.option(open.remove(subject))
              .filter(Attempt::warned)
              .onPresent(_ -> raiseSettled(subject,
                                           "this node no longer manages the balancer, the next leader reconciles it"));
    }

    @Contract
    private void retry(String subject) {
        Option.option(open.get(subject)).filter(Attempt::waiting).onPresent(waiting -> restart(subject, waiting));
    }

    @Contract
    private void restart(String subject, Attempt waiting) {
        var attempt = Attempt.attempt(waiting.removal(), waiting.failures());

        if (open.replace(subject, waiting, attempt)) {
            react.react("load balancer removal retry", () -> run(subject, attempt));
        }
    }

    @Contract
    private void run(String subject, Attempt attempt) {
        if (open.get(subject) == attempt) {
            attempt.removal()
                   .get()
                   .onSuccess(_ -> removed(subject, attempt))
                   .onFailure(cause -> failed(subject, attempt, cause));
        }
    }

    @Contract
    private void removed(String subject, Attempt attempt) {
        if (open.remove(subject, attempt) && attempt.warned()) {
            raiseSettled(subject, "the provider removed it");
        }
    }

    @Contract
    private void failed(String subject, Attempt attempt, Cause cause) {
        var waiting = attempt.failed();

        log.error("Failed to remove {} from the load balancer (failure {}): {}",
                  subject,
                  waiting.failures(),
                  cause.message());
        if (open.replace(subject, attempt, waiting)) {
            raiseAtSecondFailure(subject, waiting, cause);
            scheduleRetry(subject, waiting);
        }
    }

    @Contract
    private void raiseAtSecondFailure(String subject, Attempt waiting, Cause cause) {
        if (waiting.failures() == WARN_AT) {
            OperatorWarnings.raise(log,
                                   warnings.get(),
                                   OperatorWarningCode.LOAD_BALANCER_REMOVAL_FAILED,
                                   subject,
                                   "The load balancer still holds {}, its removal failed twice and is retried: {}",
                                   subject,
                                   cause);
        }
    }

    @Contract
    private void scheduleRetry(String subject, Attempt waiting) {
        if (waiting.failures() <= TIMED_RETRIES) {
            lifetime.schedule(_ -> retry(subject), retryDelay(waiting.failures()));
        }
    }

    private static TimeSpan retryDelay(int failures) {
        return TimeSpan.timeSpan(Math.min(RETRY_BASE_SECONDS << (failures - 1), RETRY_CAP_SECONDS)).seconds();
    }

    @Contract
    private void raiseSettled(String subject, String reason) {
        OperatorWarnings.raise(log,
                               warnings.get(),
                               OperatorWarningCode.LOAD_BALANCER_REMOVAL_SETTLED,
                               subject,
                               "The open load balancer removal of {} ended: {}",
                               subject,
                               reason);
    }

    private static int failuresOf(Attempt prior) {
        return Option.option(prior)
                     .map(Attempt::failures)
                     .or(0);
    }

    /// One attempt at one removal; `identity` tells a new attempt from an earlier one of the same subject.
    private record Attempt(Supplier<Promise<Unit>> removal, Object identity, boolean waiting, int failures) {
        static Attempt attempt(Supplier<Promise<Unit>> removal, int failures) {
            return new Attempt(removal, new Object(), false, failures);
        }

        Attempt failed() {
            return new Attempt(removal, identity, true, failures + 1);
        }

        boolean warned() {
            return failures >= WARN_AT;
        }
    }
}
