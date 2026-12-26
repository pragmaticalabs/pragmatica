// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.http.forward;

import org.pragmatica.http.HttpError;
import org.pragmatica.http.HttpStatus;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Functions.Fn2;
import org.pragmatica.lang.utils.Causes;


/// Forward failures that decide the client's status and text themselves.
///
/// The statuses and wording follow the 2026-10-07 ruling (know 14a3606152, owner ruling bcfb04232): a forward that
/// may have reached a node answers 503 "outcome unknown, may have been applied; retry only an idempotent operation";
/// a forward that never left this node answers 503 "nothing was applied; safe to retry". A request no cluster frame
/// can carry answers 413.
///
/// The messages are client-facing (each overrides [HttpError#clientMessage()] with its own text): they carry the
/// method, a size or fixed wording, never the origin's text, which may name nodes or transport internals and stays in
/// the server log. [NotRetried] and [TooLargeToForward] are terminal: no further attempt, on any node, may follow.
/// The two exhaustion results are not, so an outer loop that may legitimately re-resolve its target (the task-group
/// path) keeps that freedom for an idempotent request.
public sealed interface ForwardError extends HttpError {
    String OUTCOME_UNKNOWN_TEXT = "outcome unknown, may have been applied; retry only an idempotent operation";
    String NOT_SENT_TEXT = "nothing was applied; safe to retry";

    @Override
    default String clientMessage() {
        return message();
    }

    /// A request whose forwarded attempt may already have reached the target and which is not re-sent for that reason:
    ///
    ///   - an application attempt timed out: no method is re-sent then, because the target is alive and may still run
    ///     it (#4766);
    ///   - the attempt may have been delivered (the target answered with a failure or departed mid-wait, an application
    ///     link ended, or a management attempt timed out) and the method forbids a re-send, which could execute it twice. On
    ///     application forwarding this covers non-idempotent methods (RFC 9110 §9.2.2); on management forwarding it
    ///     covers every method other than GET, HEAD, OPTIONS and TRACE, so PUT and DELETE too.
    @SuppressWarnings("JBCT-CAUSE-04")
    record NotRetried(String method, Cause origin, String message) implements ForwardError, Cause.Wrapped, Cause.Terminal {
        static final Fn2<NotRetried, String, Cause> FACTORY = Causes.forTwoValues("%s request was NOT retried on another node: " + OUTCOME_UNKNOWN_TEXT,
                                                                                  NotRetried::new);

        /// Fixed client-facing text (see [ForwardError#clientMessage()]): the wrapper's own message never mentions its origin, so
        /// the [Cause.Wrapped] default, which derives from the origin, would replace the declared text.
        @Override
        public String clientMessage() {
            return ForwardError.super.clientMessage();
        }

        @Override
        public HttpStatus status() {
            return HttpStatus.SERVICE_UNAVAILABLE;
        }

        /// Terminal wins over the origin's classification: a verdict is never also "worth retrying".
        @Override
        public boolean isTerminal() {
            return true;
        }

        @Override
        public boolean isTransient() {
            return false;
        }
    }

    /// Every attempt failed and at least one may have reached a node.
    @SuppressWarnings("JBCT-CAUSE-04")
    record OutcomeUnknown(Cause origin, String message) implements ForwardError, Cause.Wrapped {
        static final Fn1<OutcomeUnknown, Cause> FACTORY = Causes.forOneValue("Forwarded request " + OUTCOME_UNKNOWN_TEXT,
                                                                             OutcomeUnknown::new);

        /// Fixed client-facing text (see [ForwardError#clientMessage()]): the wrapper's own message never mentions its origin, so
        /// the [Cause.Wrapped] default, which derives from the origin, would replace the declared text.
        @Override
        public String clientMessage() {
            return ForwardError.super.clientMessage();
        }

        @Override
        public HttpStatus status() {
            return HttpStatus.SERVICE_UNAVAILABLE;
        }

        /// The outcome of the write is unknown, so this wrapper is neither terminal nor transient whatever its origin says: a
        /// timeout origin is transient, and a transient-only retry policy would re-drive the write. The caller retries with the
        /// same identity or not at all.
        @Override
        public boolean isTerminal() {
            return false;
        }

        @Override
        public boolean isTransient() {
            return false;
        }
    }

    /// No attempt left this node: no node to send to, the transport refused every write, or the request could not be
    /// encoded or admitted.
    @SuppressWarnings("JBCT-CAUSE-04")
    record NotSent(Cause origin, String message) implements ForwardError, Cause.Wrapped {
        static final Fn1<NotSent, Cause> FACTORY = Causes.forOneValue("Request was not forwarded: " + NOT_SENT_TEXT,
                                                                      NotSent::new);

        /// The same verdict for a slice-to-slice invocation whose write the transport refused (#2807): the invoker
        /// re-routes only a call that failed with this type, because only it proves nothing was applied.
        public static NotSent notSent(Cause origin) {
            return FACTORY.apply(origin);
        }

        /// Fixed client-facing text (see [ForwardError#clientMessage()]): the wrapper's own message never mentions its origin, so
        /// the [Cause.Wrapped] default, which derives from the origin, would replace the declared text.
        @Override
        public String clientMessage() {
            return ForwardError.super.clientMessage();
        }

        @Override
        public HttpStatus status() {
            return HttpStatus.SERVICE_UNAVAILABLE;
        }
    }

    /// The encoded request does not fit one cluster frame, so no node could receive it. Nothing was sent. `frameBytes`
    /// is the size of the refused frame, the quantity the limit bounds.
    record TooLargeToForward(int frameBytes, String message) implements ForwardError, Cause.Terminal {
        static final Fn1<TooLargeToForward, Integer> FACTORY = Causes.forOneValue("Request too large to forward to the node serving this route (it encodes to a %d-byte frame)",
                                                                                  TooLargeToForward::new);

        @Override
        public HttpStatus status() {
            return HttpStatus.REQUEST_ENTITY_TOO_LARGE;
        }
    }
}
