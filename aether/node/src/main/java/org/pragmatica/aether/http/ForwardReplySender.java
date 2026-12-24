// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.http;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

import org.pragmatica.aether.http.forward.HttpForwardMessage;
import org.pragmatica.aether.http.forward.HttpForwardMessage.HttpForwardNotApplied;
import org.pragmatica.aether.http.forward.HttpForwardMessage.HttpForwardRequest;
import org.pragmatica.aether.http.forward.HttpForwardMessage.HttpForwardResponse;
import org.pragmatica.aether.http.forward.HttpForwardMessage.NotAppliedReason;
import org.pragmatica.aether.http.handler.HttpResponseData;
import org.pragmatica.aether.stream.forward.RefusalBackoff;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.ClusterNetwork;
import org.pragmatica.consensus.net.WriteOutcome;
import org.pragmatica.http.HttpError;
import org.pragmatica.http.HttpStatus;
import org.pragmatica.http.ProblemDetail;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.Deadline;
import org.pragmatica.lang.utils.OwnerLifetime;
import org.pragmatica.serialization.Serializer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


/// #4063 (part of #2583): the one way a reply to a forwarded HTTP request leaves this node, for the application and the
/// management server alike. Nothing else constructs a forward reply or hands one to the transport, so the size check and
/// the re-send below hold for every reply.
///
/// Size (#2249 F5): a response that does not fit one cluster frame is never sent. The receiver's frame decoder would reject
/// it and close the whole FORWARD lane from this node, failing every other forward on it. The request was already served, so
/// it is answered, not refused: the requester gets a small 502 ProblemDetail as an ordinary answer, which it neither retries
/// nor re-sends.
///
/// Re-send (#2569): the reply rides the FORWARD lane, whose backpressure refusal drops a frame at once. A refusal that is
/// ignored loses the only reply: the requester waits out its hop timeout and answers 503 "outcome unknown" for a request this
/// node had served.
///
/// Guarantee per reply:
/// - written on the first send ([WriteOutcome.Sent]): sent once, nothing more (the transport reports a local outcome, so a frame
///   lost after that is still the requester's to time out);
/// - refused ([WriteOutcome.BackpressureRefused], [WriteOutcome.NoPeerState], [WriteOutcome.ConnectionDead]): the same frame
///   is sent again after a hold of 250 ms doubling to a 4 s cap, +-20% jitter -- the shape ruled for #2574
///   (know 89e17399a9), the [RefusalBackoff] itself. The schedule is PER REPLY: each reply owns its backoff, which starts at
///   the first hold and is dropped with the reply (that is its reset on a `Sent`). A burst of replies refused in one episode
///   therefore all re-send after the first hold, instead of escalating one shared backoff past the requesters' windows;
/// - [WriteOutcome.EncodeFailed]: never re-sent (it cannot succeed), one WARN;
/// - the re-send window, min(remaining budget, 10 s) (10 s when the request carries no budget), cannot cover the next hold:
///   not re-sent, one WARN. A requester still waiting past the window times out on its own.
///
/// A re-send can reach a requester that already holds an earlier copy (a `ConnectionDead` frame may have sat in the offline
/// buffer). The requester ignores a reply for a correlation it no longer waits on (`HttpForwarder#onHttpForwardResponse`
/// removes the pending entry on the first reply), so a duplicate or late reply is harmless.
///
/// Stop (#3754): every re-send is scheduled on an [OwnerLifetime] that [#stop()] ends, so a re-send armed before the stop
/// never runs after it. A send already in flight at the stop settles silently: `settle` re-reads the lifetime before it
/// WARNs or re-arms (the second check, class N: the effect is a re-send of an idempotent reply frame or a WARN, and this node is
/// the only sender of the reply, so a late one is harmless).
public final class ForwardReplySender {
    private static final Logger log = LoggerFactory.getLogger(ForwardReplySender.class);
    static final String RESPONSE_TOO_LARGE_DETAIL = "Response too large to forward from the node that served it";
    /// Upper bound of the re-send window, which is min(remaining budget, 10 s), and the window itself when the request carried
    /// no budget (`Deadline.NO_BUDGET`): the request budget a client's management call gets by default.
    private static final TimeSpan UNBUDGETED_REPLY_WINDOW = TimeSpan.timeSpan(10).seconds();

    private final Supplier<NodeId> self;
    private final OwnerLifetime lifetime;
    private final LongSupplier nanoClock;
    private final Supplier<RefusalBackoff<Unit>> backoffs;

    private ForwardReplySender(Supplier<NodeId> self,
                               OwnerLifetime lifetime,
                               LongSupplier nanoClock,
                               Supplier<RefusalBackoff<Unit>> backoffs) {
        this.self = self;
        this.lifetime = lifetime;
        this.nanoClock = nanoClock;
        this.backoffs = backoffs;
    }

    /// The production sender: shared scheduler, system nano clock, jittered backoff.
    public static ForwardReplySender forwardReplySender(Supplier<NodeId> self) {
        return forwardReplySender(self, OwnerLifetime.ownerLifetime());
    }

    /// The production sender with only the lifetime replaced: the clock and the per-reply jittered backoff stay production.
    static ForwardReplySender forwardReplySender(Supplier<NodeId> self, OwnerLifetime lifetime) {
        return forwardReplySender(self, lifetime, System::nanoTime, RefusalBackoff::refusalBackoff);
    }

    static ForwardReplySender forwardReplySender(Supplier<NodeId> self,
                                                 OwnerLifetime lifetime,
                                                 LongSupplier nanoClock,
                                                 Supplier<RefusalBackoff<Unit>> backoffs) {
        return new ForwardReplySender(self, lifetime, nanoClock, backoffs);
    }

    /// Ends the lifetime: no re-send scheduled before this runs after it, and a send in flight settles silently. Idempotent.
    public Unit stop() {
        return lifetime.end();
    }

    /// @return `true` once [#stop()] has run; for tests
    public boolean isStopped() {
        return lifetime.isEnded();
    }

    /// Answers `request` with the response this node produced for it.
    @Contract
    public void sendAnswer(ClusterNetwork network,
                           HttpForwardRequest request,
                           Serializer serializer,
                           HttpResponseData answer) {
        Result.lift1(serializer::encode, answer)
              .onSuccess(payload -> sendWithinFrame(network,
                                                    request,
                                                    serializer,
                                                    response(request, true, payload)))
              .onFailure(cause -> sendEncodingFailure(network, request, serializer, cause));
    }

    /// Answers `request` with a failure the requester treats as "may have been applied".
    @Contract
    public void sendFailure(ClusterNetwork network, HttpForwardRequest request, Serializer serializer, String message) {
        sendWithinFrame(network, request, serializer, response(request, false, message.getBytes(StandardCharsets.UTF_8)));
    }

    /// #2244 F1: answers `request` with the proof that it was not applied here. Only for a refusal made BEFORE any router or
    /// slice code runs (request undecodable, wire budget exhausted on arrival, no local route): the requester may re-send it to
    /// another node whatever the method. Everything after dispatch is a [#sendAnswer] or a [#sendFailure]. Not size-checked: it
    /// carries a reason and the ids of the request, which itself fitted a frame.
    @Contract
    void sendNotApplied(ClusterNetwork network, HttpForwardRequest request, NotAppliedReason reason) {
        deliver(network,
                request,
                new HttpForwardNotApplied(self.get(),
                                          request.correlationId(),
                                          request.requestId(),
                                          reason,
                                          request.pipeline()));
    }

    private HttpForwardResponse response(HttpForwardRequest request, boolean success, byte[] payload) {
        return new HttpForwardResponse(self.get(),
                                       request.correlationId(),
                                       request.requestId(),
                                       success,
                                       payload,
                                       request.pipeline());
    }

    @Contract
    private void sendEncodingFailure(ClusterNetwork network,
                                     HttpForwardRequest request,
                                     Serializer serializer,
                                     Cause cause) {
        log.error("Response serialization failed [{}] (cause chain: {})",
                  request.requestId(),
                  HttpError.causeChain(cause));
        sendFailure(network, request, serializer, "Response serialization failed: " + HttpError.clientMessage(cause));
    }

    @Contract
    private void sendWithinFrame(ClusterNetwork network,
                                 HttpForwardRequest request,
                                 Serializer serializer,
                                 HttpForwardResponse reply) {
        network.validateOutboundMessage(reply)
               .onSuccess(_ -> deliver(network, request, reply))
               .onFailure(cause -> sendTooLarge(network, request, serializer, cause));
    }

    /// The substitute answer is not size-checked again: its only variable parts are the ids of a request that fitted a frame.
    @Contract
    private void sendTooLarge(ClusterNetwork network, HttpForwardRequest request, Serializer serializer, Cause cause) {
        log.warn("[{}] Forwarded response cannot be sent as one cluster frame ({}); answering 502 instead",
                 request.requestId(),
                 cause.message());
        deliver(network, request, tooLarge(request, serializer));
    }

    private HttpForwardResponse tooLarge(HttpForwardRequest request, Serializer serializer) {
        return Result.lift1(serializer::encode,
                            tooLargeProblem(request.requestId()))
                     .fold(_ -> response(request,
                                         false,
                                         RESPONSE_TOO_LARGE_DETAIL.getBytes(StandardCharsets.UTF_8)),
                           payload -> response(request, true, payload));
    }

    private static HttpResponseData tooLargeProblem(String requestId) {
        return AppHttpServerAdapter.problemResponseData(ProblemDetail.problemDetail(HttpStatus.BAD_GATEWAY,
                                                                                    RESPONSE_TOO_LARGE_DETAIL,
                                                                                    "",
                                                                                    requestId),
                                                        Map.of("Content-Type", "application/problem+json"));
    }

    /// The window is min(remaining budget, 10 s), the budget being the one the request arrived with, measured from this first
    /// reply send: it can only overstate what is left, and a reply that outlives its requester is ignored there.
    @Contract
    private void deliver(ClusterNetwork network, HttpForwardRequest request, HttpForwardMessage reply) {
        deliver(network,
                request.sender(),
                request.requestId(),
                reply,
                Deadline.fromWireMillis(request.remainingMillis()).bounded(UNBUDGETED_REPLY_WINDOW));
    }

    /// Sends `reply` to `target` through `network`; `budget` is the re-send window, which bounds every re-send.
    /// The reply gets its own backoff.
    @Contract
    void deliver(ClusterNetwork network, NodeId target, String requestId, HttpForwardMessage reply, TimeSpan budget) {
        write(Delivery.delivery(network,
                                target,
                                requestId,
                                reply,
                                backoffs.get(),
                                nanoClock.getAsLong() + budget.nanos()));
    }

    @Contract
    private void write(Delivery delivery) {
        delivery.network().send(delivery.target(), delivery.reply()).onSuccess(outcome -> settle(delivery, outcome));
    }

    @Contract
    private void settle(Delivery delivery, WriteOutcome outcome) {
        if (lifetime.isEnded()) {
            return;
        }

        switch (outcome) {
            case WriteOutcome.Sent _ -> log.trace("Forward reply [{}] written to {}",
                                                  delivery.requestId(),
                                                  delivery.target());
            case WriteOutcome.EncodeFailed _ -> giveUp(delivery, outcome, "cannot be encoded");
            case WriteOutcome.BackpressureRefused _, WriteOutcome.NoPeerState _, WriteOutcome.ConnectionDead _ -> holdThenResend(delivery,
                                                                                                                                 outcome);
        }
    }

    @Contract
    private void holdThenResend(Delivery delivery, WriteOutcome outcome) {
        var hold = delivery.holds().refused(Unit.unit());

        if (hold.nanos() >= delivery.deadlineNanos() - nanoClock.getAsLong()) {
            giveUp(delivery, outcome, "the requester's budget cannot cover the next hold of " + hold.millis() + " ms");

            return;
        }

        lifetime.schedule(_ -> write(delivery), hold);
    }

    @Contract
    private static void giveUp(Delivery delivery, WriteOutcome outcome, String reason) {
        log.warn("Forward reply [{}] to {} not written, last outcome {}; giving up re-sending: {}",
                 delivery.requestId(),
                 delivery.target(),
                 outcome,
                 reason);
    }

    /// One reply on its way: where it goes, its own backoff, and when its requester stops waiting.
    private record Delivery(ClusterNetwork network,
                            NodeId target,
                            String requestId,
                            HttpForwardMessage reply,
                            RefusalBackoff<Unit> holds,
                            long deadlineNanos) {
        static Delivery delivery(ClusterNetwork network,
                                 NodeId target,
                                 String requestId,
                                 HttpForwardMessage reply,
                                 RefusalBackoff<Unit> holds,
                                 long deadlineNanos) {
            return new Delivery(network, target, requestId, reply, holds, deadlineNanos);
        }
    }
}
