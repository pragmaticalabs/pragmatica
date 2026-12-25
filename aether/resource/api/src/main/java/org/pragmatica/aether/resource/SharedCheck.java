// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.resource;

import java.util.concurrent.atomic.AtomicReference;

import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Functions.Fn0;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.Causes;

import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;
import static org.pragmatica.lang.Unit.unit;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;


/// The health check of one resource, at most one running at a time: who asks while a check runs gets that check's answer.
/// The loads that require the check and [ResourceHealthMonitor] all ask through the same instance.
final class SharedCheck {
    /// How long one check may take. Longer than [org.pragmatica.aether.resource.db.ConnectionHealth#LIMIT], so that a
    /// factory with a limit of its own reports its own cause, and shorter than [ResourceHealthMonitor#CHECK_INTERVAL], so
    /// that a check that never ends is over at the next tick.
    static final TimeSpan LIMIT = timeSpan(8).seconds();
    /// One constant, because `compareAndExchange` compares identities.
    private static final Option<Promise<ResourceHealth>> IDLE = none();

    private final AtomicReference<Option<Promise<ResourceHealth>>> running = new AtomicReference<>(IDLE);

    private SharedCheck() {}

    static SharedCheck sharedCheck() {
        return new SharedCheck();
    }

    /// The answer of the running check, or of `check` when none runs.
    Promise<ResourceHealth> ask(Fn0<Promise<ResourceHealth>> check) {
        var answer = Promise.<ResourceHealth> promise();

        return running.compareAndExchange(IDLE,
                                          some(answer))
                      .or(() -> started(check, answer));
    }

    /// Design-out: a check that throws, fails or does not end within [#LIMIT] is an answer too, "unhealthy" with that cause,
    /// so the promise never fails and no caller can lose the cause.
    private Promise<ResourceHealth> started(Fn0<Promise<ResourceHealth>> check, Promise<ResourceHealth> answer) {
        Result.lift(Causes::fromThrowable, check::apply)
              .fold(Cause::<ResourceHealth> promise, health -> health)
              .timeout(LIMIT)
              .recover(ResourceHealth.Unhealthy::unhealthy)
              .withResult(health -> ended(health, answer));

        return answer;
    }

    /// Idle first: who sees the answer and asks again starts a new check.
    private Unit ended(Result<ResourceHealth> health, Promise<ResourceHealth> answer) {
        running.set(IDLE);
        answer.resolve(health);

        return unit();
    }
}
