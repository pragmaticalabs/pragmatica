// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.http.forward;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.stream.IntStream;

import org.pragmatica.aether.http.HttpRouteRegistry;
import org.pragmatica.aether.http.HttpRouteRegistry.RouteInfo;
import org.pragmatica.aether.http.forward.HttpForwardMessage.HttpForwardNotApplied;
import org.pragmatica.aether.http.forward.HttpForwardMessage.HttpForwardRequest;
import org.pragmatica.aether.http.forward.HttpForwardMessage.HttpForwardResponse;
import org.pragmatica.aether.http.forward.HttpForwardMessage.NotAppliedReason;
import org.pragmatica.aether.http.handler.HttpRequestContext;
import org.pragmatica.aether.http.handler.HttpResponseData;
import org.pragmatica.aether.management.route.ManagementRoute;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.ProtocolMessage;
import org.pragmatica.consensus.net.ClusterNetwork;
import org.pragmatica.consensus.net.NetworkServiceMessage;
import org.pragmatica.consensus.net.WriteOutcome;
import org.pragmatica.http.HttpError;
import org.pragmatica.http.HttpStatus;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.PendingTimeouts;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.Deadline;
import org.pragmatica.net.tcp.Server;
import org.pragmatica.serialization.Deserializer;
import org.pragmatica.serialization.Serializer;
import org.pragmatica.testing.PollUntil;

import org.junit.jupiter.api.Test;

import static org.pragmatica.consensus.NodeId.nodeId;
import static org.pragmatica.lang.Unit.unit;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;


/// What a forward may safely re-send, beyond [HttpForwarderIdempotencyTest]:
///
///   - F1: a target's [HttpForwardNotApplied] proves the request was not applied there, so even a POST is re-sent,
///     and a hunt that ends on such answers says "nothing was applied; safe to retry";
///   - F3: `ConnectionDead` is NOT proof (the frame may sit in the offline buffer, know 14a3606152), PUT and DELETE
///     are idempotent (RFC 9110 §9.2.2) and keep retrying on the application forwarder, and the task-group outer loop stops on a terminal failure;
///   - F8: the task-group loop answers its budget exhaustion with the ruling's 503, and remembers an earlier attempt
///     that may have been applied.
///   - #4353: the management forwarder resends a write only after proof that it was not applied, in both loops; the
///     application forwarder keeps resending idempotent methods.
class HttpForwarderRetrySafetyTest {
    private static final NodeId SELF = nodeId("node-self").unwrap();
    private static final NodeId A = nodeId("node-a").unwrap();
    private static final NodeId B = nodeId("node-b").unwrap();
    private static final NodeId C = nodeId("node-c").unwrap();
    private static final NodeId D = nodeId("node-d").unwrap();
    /// Far beyond every await below: a result that needs the hop to run out fails the test.
    private static final TimeSpan LONG_HOP = timeSpan(20).seconds();
    /// HttpForwarder's MAX_PENDING_FORWARDS.
    private static final int PENDING_LIMIT = 10_000;
    private static final int TIMED_FORWARDS = 50;
    private static final String PREFIX = "/api/uploads";
    private static final String PATH = "/api/uploads/1";
    private static final HttpResponseData OK = HttpResponseData.httpResponseData(200, "stored");

    // --- F1 ---
    @Test
    void forward_postWhoseFirstTargetAnswersRouteNotFound_isRetried_andSucceedsOnTheSecond() {
        var network = new ScriptedClusterNetwork(Set.of(A, B), _ -> WriteOutcome.Sent::new);
        var forwarder = appForwarder(network, "POST");

        network.onSend = sent -> answer(forwarder, network, sent);
        var result = forwarder.forward(context("POST", PATH),
                                       "POST",
                                       PREFIX,
                                       "post-not-applied")
                              .await(timeSpan(5).seconds());

        assertThat(network.requests()).as("re-sent once after the not-applied answer").hasSize(2);
        assertThat(result.isSuccess()).as("the second target served it: " + failureOf(result)).isTrue();
    }

    @Test
    void forward_postAnsweredNotAppliedByEveryTarget_failsNothingWasApplied() {
        var network = new ScriptedClusterNetwork(Set.of(A, B), _ -> WriteOutcome.Sent::new);
        var forwarder = appForwarder(network, "POST");

        network.onSend = sent -> forwarder.onHttpForwardNotApplied(notApplied(sent, NotAppliedReason.ROUTE_NOT_FOUND));
        var result = forwarder.forward(context("POST", PATH),
                                       "POST",
                                       PREFIX,
                                       "post-all-not-applied")
                              .await(timeSpan(5).seconds());

        assertThat(network.requests()).hasSize(2);
        var failure = failureOf(result);

        assertThat(failure).isInstanceOf(ForwardError.NotSent.class);
        assertThat(((ForwardError) failure).status()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(HttpError.clientMessage((Cause) failure)).contains("nothing was applied; safe to retry")
                  .doesNotContain("may have been applied");
    }

    // --- F3 ---
    @Test
    void forward_postWhoseWriteReportsConnectionDead_isNotResent() {
        var network = new ScriptedClusterNetwork(Set.of(A, B), _ -> WriteOutcome.ConnectionDead::new);

        network.onSend = _ -> network.linkReturns();
        var result = appForwarder(network, "POST").forward(context("POST", PATH),
                                                           "POST",
                                                           PREFIX,
                                                           "post-dead")
                                 .await(timeSpan(5).seconds());

        assertThat(network.requests()).as("the link came back and took the frame, so it may have been delivered")
                  .hasSize(1);
        assertThat(failureOf(result)).isInstanceOf(ForwardError.NotRetried.class);
    }

    /// A departed target may already hold the request: departure is not `Undelivered`.
    @Test
    void forward_postWhoseTargetDepartsAfterSend_isNotResent() {
        var targets = new CopyOnWriteArrayList<NodeId>();
        var network = new ScriptedClusterNetwork(Set.of(A, B), node -> sentRecordingTarget(targets, node));
        var forwarder = appForwarder(network, "POST", LONG_HOP);
        var pending = forwarder.forward(context("POST", PATH), "POST", PREFIX, "post-departed");

        network.disconnect(targets.getFirst());
        forwarder.onNodeDeparture(targets.getFirst());
        var failure = failureOf(pending.await(timeSpan(5).seconds()));

        assertThat(network.requests()).as("the departed target may have received it").hasSize(1);
        assertThat(failure).isInstanceOf(ForwardError.NotRetried.class);
        assertThat(((ForwardError.NotRetried) failure).origin().message()).as("departure ended the hop, not the timeout")
                  .contains("departed");
    }

    /// #4766: silence alone never causes a second send, whatever the method: the receiver may still be at work.
    @Test
    void forward_putWhoseFirstHopTimesOut_isSentOnce() {
        assertSentOnceOnTimeout("PUT");
    }

    @Test
    void forward_putWhoseReceiverDeparts_isAnsweredByTheNextNode() {
        assertNextNodeAnswersAfterDeparture("PUT");
    }

    @Test
    void forward_deleteWhoseFirstHopTimesOut_isSentOnce() {
        assertSentOnceOnTimeout("DELETE");
    }

    @Test
    void forward_deleteWhoseReceiverDeparts_isAnsweredByTheNextNode() {
        assertNextNodeAnswersAfterDeparture("DELETE");
    }

    @Test
    void forward_getWhoseReceiverDeparts_isAnsweredByTheNextNode() {
        assertNextNodeAnswersAfterDeparture("GET");
    }

    @Test
    void forward_getWhoseLinkEnds_isAnsweredByTheNextNodeAtOnce() {
        var network = linkEndsOnFirstSend(Set.of(A, B));
        var forwarder = appForwarder(network, "GET", LONG_HOP);

        network.onSend = sent -> replyToSecond(forwarder, network, sent);
        var result = forwarder.forward(context("GET", PATH), "GET", PREFIX, "get-dead").await(timeSpan(5).seconds());

        assertThat(result.isSuccess()).as("the next node answered: " + failureOf(result)).isTrue();
        assertThat(network.targets()).containsExactlyInAnyOrder(A, B);
        assertThat(network.linkReturns()).as("the abandoned frame never goes out").isEmpty();
    }

    /// An unsent frame waits five seconds for its link, then is taken back: nothing was delivered, so a PUT moves too,
    /// and the old write cannot arrive after a newer one.
    @Test
    void forward_putWhoseLinkStaysAway_movesAfterTheUnsentWindow_andTheOldFrameNeverGoesOut() {
        var network = new ScriptedClusterNetwork(Set.of(A, B), _ -> WriteOutcome.Sent::new);
        var forwarder = appForwarder(network, "PUT", LONG_HOP);

        network.onSend = sent -> holdFirstReplyToSecond(forwarder, network, sent);
        var started = System.nanoTime();
        var result = forwarder.forward(context("PUT", PATH), "PUT", PREFIX, "put-away").await(timeSpan(10).seconds());

        assertThat(result.isSuccess()).as("the next node answered: " + failureOf(result)).isTrue();
        assertThat(Duration.ofNanos(System.nanoTime() - started)).as("the frame had its five seconds")
                  .isGreaterThanOrEqualTo(Duration.ofMillis(4_900));
        assertThat(network.requests()).hasSize(2);
        forwarder.forward(context("PUT", PATH), "PUT", PREFIX, "put-newer");
        assertThat(network.linkReturns()).extracting(HttpForwardRequest::requestId).doesNotContain("put-away");
    }

    @Test
    void forward_postWhoseLinkReturnsInsideTheUnsentWindow_staysOnItsNode() {
        var network = linkEndsOnFirstSend(Set.of(A, B));
        var forwarder = appForwarder(network, "POST", LONG_HOP);

        network.onSend = sent -> Promise.<Unit> promise()
                                        .timeout(timeSpan(500).millis())
                                        .onResult(_ -> network.linkReturns()
                                                              .forEach(frame -> replyLater(forwarder,
                                                                                           frame,
                                                                                           timeSpan(5).seconds())));
        var result = forwarder.forward(context("POST", PATH),
                                       "POST",
                                       PREFIX,
                                       "post-back")
                              .await(timeSpan(10).seconds());

        assertThat(result.isSuccess()).as("the first node answered: " + failureOf(result)).isTrue();
        assertThat(network.requests()).hasSize(1);
    }

    /// A write that fails after `Sent` puts the frame back into the offline buffer: the window covers it as well.
    @Test
    void forward_postReportedSentButStillHeld_movesAfterTheUnsentWindow() {
        var network = new ScriptedClusterNetwork(Set.of(A, B), _ -> WriteOutcome.Sent::new);
        var forwarder = appForwarder(network, "POST", LONG_HOP);

        network.onSend = sent -> holdFirstReplyToSecond(forwarder, network, sent);
        var result = forwarder.forward(context("POST", PATH),
                                       "POST",
                                       PREFIX,
                                       "post-held")
                              .await(timeSpan(10).seconds());

        assertThat(result.isSuccess()).as("the next node answered: " + failureOf(result)).isTrue();
        assertThat(network.linkReturns()).isEmpty();
    }

    /// The frame is held and the wait ends before the unsent window does: the timeout itself takes the frame back.
    @Test
    void forward_putStillHeld_whenTheBudgetEnds_nothingGoesOutAfterTheNodeReturns() {
        var network = new ScriptedClusterNetwork(Set.of(A), _ -> WriteOutcome.Sent::new);
        var forwarder = appForwarder(network, "PUT", LONG_HOP, Set.of(A));

        network.onSend = network::hold;
        var result = Deadline.runWith(Deadline.startingNow(timeSpan(300).millis()),
                                      () -> forwarder.forward(context("PUT", PATH), "PUT", PREFIX, "put-held"))
                             .await(timeSpan(10).seconds());

        assertThat(result.isFailure()).isTrue();
        assertThat(network.requests()).as("the frame was handed to the transport").hasSize(1);
        assertThat(network.linkReturns()).as("no late write").isEmpty();
    }

    /// An armed timer holds the encoded request, so an answered forward must not leave one behind.
    @Test
    void forward_onceAnswered_leavesNoArmedTimer() {
        var network = new ScriptedClusterNetwork(Set.of(A), _ -> WriteOutcome.Sent::new);
        var forwarder = appForwarder(network, "GET", LONG_HOP, Set.of(A));
        var armedBefore = PendingTimeouts.count();
        var forwards = IntStream.range(0, TIMED_FORWARDS)
                                .mapToObj(i -> forwarder.forward(context("GET", PATH), "GET", PREFIX, "timer-" + i))
                                .toList();

        assertThat(PendingTimeouts.count()).as("every waiting forward has its timers")
                                           .isGreaterThanOrEqualTo(TIMED_FORWARDS);
        network.requests().forEach(sent -> forwarder.onHttpForwardResponse(replyTo(sent)));
        forwards.forEach(forward -> assertThat(forward.await(timeSpan(10).seconds()).isSuccess()).isTrue());

        // Sooner than the 5 s timer ends by itself.
        PollUntil.pollUntil(PendingTimeouts::count, armed -> armed <= armedBefore, Duration.ofSeconds(3))
                 .assertMet("no timer outlives its forward");
    }

    /// The link is reported dead at the write: the hop ends at once, and the frame with it.
    @Test
    void forward_putWhoseLinkIsReportedDead_nothingGoesOutAfterTheNodeReturns() {
        var network = linkEndsOnFirstSend(Set.of(A));
        var forwarder = appForwarder(network, "PUT", LONG_HOP, Set.of(A));
        var result = Deadline.runWith(Deadline.startingNow(timeSpan(300).millis()),
                                      () -> forwarder.forward(context("PUT", PATH), "PUT", PREFIX, "put-dead"))
                             .await(timeSpan(10).seconds());

        assertThat(result.isFailure()).isTrue();
        assertThat(network.linkReturns()).as("no late write").isEmpty();
    }

    @Test
    void management_putWhoseLinkIsDead_whenTheHopEnds_nothingGoesOutAfterTheNodeReturns() {
        var network = linkEndsOnFirstSend(Set.of(A, B));

        assertSentOnceWithUnknownOutcome(network, managementForwarder(network), "PUT", PATH);
        assertThat(network.linkReturns()).as("no late write").isEmpty();
    }

    @Test
    void forward_whoseCallerIsGone_takesTheHeldFrameBack_andTriesNoOtherNode() {
        List.of("PUT", "GET").forEach(HttpForwarderRetrySafetyTest::assertCallerGoneEndsTheForward);
    }

    @Test
    void taskGroupForward_whoseCallerIsGone_takesTheHeldFrameBack_andStopsTheOuterLoop() {
        var network = new ScriptedClusterNetwork(Set.of(A), _ -> WriteOutcome.Sent::new);

        network.onSend = network::hold;
        var forward = taskGroupForwarder(network, LONG_HOP, 3).forwardManagement(context("GET", taskGroupGetPath()),
                                                                                "tg-gone");

        assertNothingGoesOutOnceCancelled(network, forward);
    }

    private static void assertCallerGoneEndsTheForward(String method) {
        var network = new ScriptedClusterNetwork(Set.of(A, B), _ -> WriteOutcome.Sent::new);

        network.onSend = network::hold;
        var forward = appForwarder(network, method, LONG_HOP).forward(context(method, PATH), method, PREFIX, "gone");

        assertNothingGoesOutOnceCancelled(network, forward);
    }

    private static void assertNothingGoesOutOnceCancelled(ScriptedClusterNetwork network,
                                                          Promise<HttpResponseData> forward) {
        assertThat(network.requests()).as("the frame is held").hasSize(1);
        forward.cancel();
        // Below the 5 s unsent limit, which would take the frame back as well.
        assertThat(network.withdrawn.await(timeSpan(3).seconds()).isSuccess()).as("the cancel takes the frame back").isTrue();
        Promise.<Unit> promise().timeout(timeSpan(500).millis()).await();
        assertThat(network.linkReturns()).as("the frame ended with its caller").isEmpty();
        assertThat(network.requests()).as("nobody waits for another attempt").hasSize(1);
    }

    /// Management keeps the earlier path (#4766): an ended link does not end the hop.
    @Test
    void management_getWhoseLinkEnds_doesNotMoveOnAtOnce() {
        var network = linkEndsOnFirstSend(Set.of(A, B));

        appForwarder(network, "GET", LONG_HOP).forwardManagement(context("GET", PATH), "get-link");
        Promise.<Unit> promise().timeout(timeSpan(500).millis()).await();
        assertThat(network.requests()).hasSize(1);
    }

    private static void holdFirstReplyToSecond(HttpForwarder forwarder,
                                               ScriptedClusterNetwork network,
                                               HttpForwardRequest sent) {
        if (network.requests().size() == 1) {
            network.hold(sent);
        } else {
            replyToSecond(forwarder, network, sent);
        }
    }

    /// The wait is the whole remaining budget, not a share per candidate: with four candidates a share would end at a
    /// quarter of it, before this answer.
    @Test
    void forward_getWithFourCandidates_answeredLateInTheBudget_isSentOnce_andSucceeds() {
        var network = new ScriptedClusterNetwork(Set.of(A, B, C, D), _ -> WriteOutcome.Sent::new);
        var forwarder = appForwarder(network, "GET", LONG_HOP, Set.of(A, B, C, D));

        network.onSend = sent -> replyLater(forwarder, sent, timeSpan(1500).millis());
        var result = Deadline.runWith(Deadline.fromWireMillis(4_000),
                                      () -> forwarder.forward(context("GET", PATH),
                                                              "GET",
                                                              PREFIX,
                                                              "get-late"))
                             .await(timeSpan(10).seconds());

        assertThat(result.isSuccess()).as("answered within the budget: " + failureOf(result)).isTrue();
        assertThat(network.requests()).hasSize(1);
    }

    /// The bound on waiting forwards refuses the next one at once; it does not queue it behind the others' wait.
    @Test
    void forward_beyondThePendingLimit_isRefusedAtOnce_with503() {
        var network = new ScriptedClusterNetwork(Set.of(A, B), _ -> WriteOutcome.Sent::new);
        var forwarder = appForwarder(network, "POST", timeSpan(60).seconds());

        for (var i = 0; i < PENDING_LIMIT; i++) {
            forwarder.forward(context("POST", PATH), "POST", PREFIX, "waiting-" + i);
        }

        var refused = forwarder.forward(context("POST", PATH),
                                        "POST",
                                        PREFIX,
                                        "one-too-many")
                               .await(timeSpan(5).seconds());

        assertThat(network.requests()).as("the refused request was not sent").hasSize(PENDING_LIMIT);
        assertThat(failureOf(refused)).isInstanceOf(ForwardError.NotSent.class);
        assertThat(((ForwardError) failureOf(refused)).status()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        forwarder.onNodeDeparture(A);
        forwarder.onNodeDeparture(B);
    }

    @Test
    void taskGroupForward_postNotRetried_stopsTheOuterLoop() {
        var network = new ScriptedClusterNetwork(Set.of(A), _ -> WriteOutcome.Sent::new);
        var result = taskGroupForwarder(network,
                                        timeSpan(100).millis(),
                                        3).forwardManagement(context("POST",
                                                                     taskGroupPath()),
                                                             "tg-post")
                                       .await(timeSpan(10).seconds());

        assertThat(failureOf(result)).isInstanceOf(ForwardError.NotRetried.class);
        assertThat(network.requests()).as("a terminal NotRetried must not be re-sent by the outer loop").hasSize(1);
    }

    // --- F8 ---
    @Test
    void taskGroupForward_budgetExhausted_answersTheRuling503() {
        var network = new ScriptedClusterNetwork(Set.of(A), _ -> WriteOutcome.Sent::new);
        var result = Deadline.runWith(Deadline.fromWireMillis(600),
                                      () -> taskGroupForwarder(network,
                                                               timeSpan(100).millis(),
                                                               50).forwardManagement(context("GET",
                                                                                             taskGroupGetPath()),
                                                                                     "tg-budget"))
                             .await(timeSpan(10).seconds());
        var failure = failureOf(result);

        assertThat(failure).as("never a bare budget cause, which maps to 504")
                  .isInstanceOf(ForwardError.OutcomeUnknown.class);
        assertThat(((ForwardError) failure).status()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
    }

    @Test
    void taskGroupForward_earlierAttemptMayHaveApplied_exhaustsOutcomeUnknown() {
        var network = new ScriptedClusterNetwork(Set.of(A), _ -> WriteOutcome.Sent::new);

        network.onSend = _ -> network.disconnect(A);
        var result = taskGroupForwarder(network,
                                        timeSpan(100).millis(),
                                        3).forwardManagement(context("GET",
                                                                     taskGroupGetPath()),
                                                             "tg-mixed")
                                       .await(timeSpan(10).seconds());

        assertThat(network.requests()).as("one attempt reached the owner, the later ones found it disconnected")
                  .hasSize(1);
        assertThat(failureOf(result)).isInstanceOf(ForwardError.OutcomeUnknown.class);
    }

    /// The outer loop's memory, not just the last attempt's: the first attempt timed out (may have applied), the
    /// second was refused before write. The answer stays "outcome unknown", never "nothing was applied".
    @Test
    void taskGroupForward_timeoutThenRefusal_exhaustsOutcomeUnknown() {
        var calls = new AtomicInteger();
        var network = new ScriptedClusterNetwork(Set.of(A),
                                                 _ -> calls.incrementAndGet() == 1
                                                      ? WriteOutcome.Sent::new
                                                      : WriteOutcome.BackpressureRefused::new);
        var result = taskGroupForwarder(network,
                                        timeSpan(100).millis(),
                                        1).forwardManagement(context("GET",
                                                                     taskGroupGetPath()),
                                                             "tg-timeout-refused")
                                       .await(timeSpan(10).seconds());

        assertThat(network.requests()).hasSize(2);
        assertThat(failureOf(result)).isInstanceOf(ForwardError.OutcomeUnknown.class);
    }

    @Test
    void managementTaskGroup_getWhoseOwnerDeparts_isAnsweredByTheNextAttempt() {
        var network = new ScriptedClusterNetwork(Set.of(A), _ -> WriteOutcome.Sent::new);
        var forwarder = taskGroupForwarder(network, LONG_HOP, 3);

        network.onSend = sent -> departThenReply(forwarder, network, sent);
        assertResent(network, forwarder, "GET", taskGroupGetPath(), 2);
    }

    // --- late and duplicate replies (#2569: the receiver re-sends a reply the transport refused) ---
    @Test
    void forward_duplicateReplyAfterTheFirst_isIgnored() {
        var network = new ScriptedClusterNetwork(Set.of(A, B), _ -> WriteOutcome.Sent::new);
        var forwarder = appForwarder(network, "POST");
        var decodesBefore = FixedDeserializer.DECODES.get();

        network.onSend = sent -> {
            forwarder.onHttpForwardResponse(replyTo(sent));
            forwarder.onHttpForwardResponse(replyTo(sent));
        };
        var result = forwarder.forward(context("POST", PATH), "POST", PREFIX, "dup-reply").await(timeSpan(5).seconds());

        assertThat(result.isSuccess()).as("the first reply completes it: " + failureOf(result)).isTrue();
        assertThat(network.requests()).as("a duplicate reply triggers no re-send").hasSize(1);
        assertThat(FixedDeserializer.DECODES.get() - decodesBefore).as("the first reply removed the pending entry; the duplicate finds none and is not processed")
                  .isEqualTo(1);
        assertThatCode(() -> forwarder.onHttpForwardResponse(replyTo(network.requests().getFirst()))).doesNotThrowAnyException();
    }

    @Test
    void forward_replyAfterTheHopTimedOut_isIgnored_andLaterForwardsAreUnaffected() {
        var network = new ScriptedClusterNetwork(Set.of(A, B), _ -> WriteOutcome.Sent::new);
        var forwarder = appForwarder(network, "POST");
        var timedOut = forwarder.forward(context("POST", PATH),
                                         "POST",
                                         PREFIX,
                                         "late-reply")
                                .await(timeSpan(5).seconds());

        assertThat(timedOut.isFailure()).as("no reply within the hop: " + failureOf(timedOut)).isTrue();
        assertThatCode(() -> forwarder.onHttpForwardResponse(replyTo(network.requests().getFirst()))).doesNotThrowAnyException();
        network.onSend = sent -> forwarder.onHttpForwardResponse(replyTo(sent));
        var later = forwarder.forward(context("POST", PATH),
                                      "POST",
                                      PREFIX,
                                      "after-late-reply")
                             .await(timeSpan(5).seconds());

        assertThat(later.isSuccess()).as("a stale reply leaves no state behind: " + failureOf(later)).isTrue();
    }

    // --- helpers ---
    // --- #4353: the management forwarder resends a write only after proof that it was not applied ---
    @Test
    void management_putWhoseReplyIsLost_isSentOnce_andAnswersOutcomeUnknown() {
        var network = new ScriptedClusterNetwork(Set.of(A, B), _ -> WriteOutcome.Sent::new);

        assertSentOnceWithUnknownOutcome(network, managementForwarder(network), "PUT", PATH);
    }

    @Test
    void management_deleteWhoseReplyIsLost_isSentOnce_andAnswersOutcomeUnknown() {
        var network = new ScriptedClusterNetwork(Set.of(A, B), _ -> WriteOutcome.Sent::new);

        assertSentOnceWithUnknownOutcome(network, managementForwarder(network), "DELETE", PATH);
    }

    @Test
    void managementTaskGroup_putWhoseReplyIsLost_isSentOnce_andAnswersOutcomeUnknown() {
        var network = new ScriptedClusterNetwork(Set.of(A), _ -> WriteOutcome.Sent::new);

        assertSentOnceWithUnknownOutcome(network,
                                         taskGroupForwarder(network, timeSpan(100).millis(), 3),
                                         "PUT",
                                         taskGroupPutPath());
    }

    @Test
    void managementTaskGroup_deleteWhoseReplyIsLost_isSentOnce_andAnswersOutcomeUnknown() {
        var network = new ScriptedClusterNetwork(Set.of(A), _ -> WriteOutcome.Sent::new);

        assertSentOnceWithUnknownOutcome(network,
                                         taskGroupForwarder(network, timeSpan(100).millis(), 3),
                                         "DELETE",
                                         taskGroupDeletePath());
    }

    @Test
    void management_getWhoseReplyIsLost_isStillResent() {
        var network = new ScriptedClusterNetwork(Set.of(A, B), _ -> WriteOutcome.Sent::new);

        managementForwarder(network).forwardManagement(context("GET", PATH), "get-lost").await(timeSpan(5).seconds());
        assertThat(network.requests()).hasSize(2);
    }

    /// #4353: GET is still resent once its receiver is gone.
    @Test
    void management_getWhoseReceiverDeparts_isStillResent() {
        var network = new ScriptedClusterNetwork(Set.of(A, B), _ -> WriteOutcome.Sent::new);
        var forwarder = appForwarder(network, "GET", LONG_HOP);

        network.onSend = sent -> departThenReply(forwarder, network, sent);
        assertResent(network, forwarder, "GET", PATH, 2);
    }

    /// #4353: a write may have been applied before its receiver went, so it is not resent.
    @Test
    void management_writeWhoseReceiverDepartsOrLinkEnds_isSentOnce() {
        for (var method : List.of("PUT", "DELETE")) {
            var departing = new ScriptedClusterNetwork(Set.of(A, B), _ -> WriteOutcome.Sent::new);
            var forwarder = appForwarder(departing, method, LONG_HOP);

            departing.onSend = sent -> departThenReply(forwarder, departing, sent);
            assertSentOnceWithUnknownOutcome(departing, forwarder, method, PATH);
            var linkEnds = linkEndsOnFirstSend(Set.of(A, B));

            assertSentOnceWithUnknownOutcome(linkEnds, appForwarder(linkEnds, method), method, PATH);
        }
    }

    /// Undelivered.SEND_REFUSED.
    @Test
    void management_writeRefusedBeforeWrite_isResent() {
        for (var method : List.of("PUT", "DELETE")) {
            var network = refusingFirstSend(Set.of(A, B));
            var forwarder = managementForwarder(network);

            network.onSend = sent -> replyToSecond(forwarder, network, sent);
            assertResent(network, forwarder, method, PATH, 2);
        }
    }

    /// Undelivered.TARGET_DID_NOT_APPLY.
    @Test
    void management_writeTheTargetRefused_isResent() {
        for (var method : List.of("PUT", "DELETE")) {
            var network = new ScriptedClusterNetwork(Set.of(A, B), _ -> WriteOutcome.Sent::new);
            var forwarder = managementForwarder(network);

            network.onSend = sent -> answer(forwarder, network, sent);
            assertResent(network, forwarder, method, PATH, 2);
        }
    }

    /// Undelivered.TARGET_NOT_CONNECTED: the node is connected when chosen and gone when the frame would be written,
    /// so only the second choice is ever sent.
    @Test
    void management_writeWhoseTargetDisconnectedBeforeSend_isResent() {
        for (var method : List.of("PUT", "DELETE")) {
            var network = new ScriptedClusterNetwork(Set.of(A, B), _ -> WriteOutcome.Sent::new);
            var forwarder = managementForwarder(network);

            network.hiddenPeerQuery = 2;
            network.onSend = sent -> forwarder.onHttpForwardResponse(replyTo(sent));
            assertResent(network, forwarder, method, PATH, 1);
            assertThat(network.peerQueries.get()).as("the hidden query was reached").isGreaterThan(2);
        }
    }

    @Test
    void managementTaskGroup_writeRefusedBeforeWrite_isResentByTheOuterLoop() {
        for (var path : Map.of("PUT", taskGroupPutPath(), "DELETE", taskGroupDeletePath()).entrySet()) {
            var network = refusingFirstSend(Set.of(A));
            var forwarder = taskGroupForwarder(network, timeSpan(100).millis(), 3);

            network.onSend = sent -> replyToSecond(forwarder, network, sent);
            assertResent(network, forwarder, path.getKey(), path.getValue(), 2);
        }
    }

    @Test
    void appFallbackForward_deleteWhoseReplyIsLost_isSentOnce() {
        var network = new ScriptedClusterNetwork(Set.of(A, B), _ -> WriteOutcome.Sent::new);
        var result = appForwarder(network, "DELETE").forwardToAnyNode(context("DELETE", PATH),
                                                                      "app-delete")
                                 .await(timeSpan(5).seconds());

        assertThat(network.requests()).hasSize(1);
        assertThat(failureOf(result)).isInstanceOf(ForwardError.NotRetried.class);
    }

    /// The application forwarder is unchanged by #4353: its fallback entry still resends an idempotent write.
    @Test
    void appFallbackForward_deleteWhoseReceiverDeparts_isStillResent() {
        var network = new ScriptedClusterNetwork(Set.of(A, B), _ -> WriteOutcome.Sent::new);
        var forwarder = appForwarder(network, "DELETE", LONG_HOP);

        network.onSend = sent -> departThenReply(forwarder, network, sent);
        var result = forwarder.forwardToAnyNode(context("DELETE", PATH), "app-delete").await(timeSpan(5).seconds());

        assertThat(result.isSuccess()).as("the next node answered: " + failureOf(result)).isTrue();
        assertThat(network.requests()).hasSize(2);
    }

    private static void assertSentOnceOnTimeout(String method) {
        var network = new ScriptedClusterNetwork(Set.of(A, B), _ -> WriteOutcome.Sent::new);
        var result = appForwarder(network, method).forward(context(method, PATH),
                                                           method,
                                                           PREFIX,
                                                           method + "-silent")
                                 .await(timeSpan(5).seconds());

        assertThat(network.requests()).as("the silent receiver may still run " + method).hasSize(1);
        assertThat(failureOf(result)).isInstanceOf(ForwardError.NotRetried.class);
    }

    private static void assertNextNodeAnswersAfterDeparture(String method) {
        var network = new ScriptedClusterNetwork(Set.of(A, B), _ -> WriteOutcome.Sent::new);
        var forwarder = appForwarder(network, method, LONG_HOP);

        network.onSend = sent -> departThenReply(forwarder, network, sent);
        var result = forwarder.forward(context(method, PATH),
                                       method,
                                       PREFIX,
                                       method + "-departed")
                              .await(timeSpan(5).seconds());

        assertThat(result.isSuccess()).as("the next node answered " + method + ": " + failureOf(result)).isTrue();
        assertThat(network.targets()).containsExactlyInAnyOrder(A, B);
    }

    /// The first receiver departs while it holds the request; whoever gets it next answers.
    private static void departThenReply(HttpForwarder forwarder,
                                        ScriptedClusterNetwork network,
                                        HttpForwardRequest sent) {
        if (network.requests().size() == 1) {
            forwarder.onNodeDeparture(network.targets().getFirst());
        } else {
            forwarder.onHttpForwardResponse(replyTo(sent));
        }
    }

    private static void replyLater(HttpForwarder forwarder, HttpForwardRequest sent, TimeSpan delay) {
        Promise.<Unit> promise().timeout(delay).onResult(_ -> forwarder.onHttpForwardResponse(replyTo(sent)));
    }

    private static ScriptedClusterNetwork linkEndsOnFirstSend(Set<NodeId> connected) {
        var calls = new AtomicInteger();

        return new ScriptedClusterNetwork(connected,
                                          _ -> calls.incrementAndGet() == 1
                                               ? WriteOutcome.ConnectionDead::new
                                               : WriteOutcome.Sent::new);
    }

    private static void assertSentOnceWithUnknownOutcome(ScriptedClusterNetwork network,
                                                         HttpForwarder forwarder,
                                                         String method,
                                                         String path) {
        var result = forwarder.forwardManagement(context(method, path), method + "-lost").await(timeSpan(10).seconds());

        assertThat(network.requests()).as(method + " may have been applied, so it is not sent again").hasSize(1);
        var failure = failureOf(result);

        assertThat(failure).isInstanceOf(ForwardError.NotRetried.class);
        assertThat(((ForwardError) failure).status()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(HttpError.clientMessage((Cause) failure)).contains("outcome unknown, may have been applied");
    }

    private static void assertResent(ScriptedClusterNetwork network,
                                     HttpForwarder forwarder,
                                     String method,
                                     String path,
                                     int sends) {
        var result = forwarder.forwardManagement(context(method, path),
                                                 method + "-resent")
                              .await(timeSpan(10).seconds());

        assertThat(result.isSuccess()).as(method + " was served by a later attempt: " + failureOf(result)).isTrue();
        assertThat(network.requests()).hasSize(sends);
    }

    private static Fn1<WriteOutcome, NodeId> sentRecordingTarget(List<NodeId> targets, NodeId node) {
        targets.add(node);

        return WriteOutcome.Sent::new;
    }

    private static ScriptedClusterNetwork refusingFirstSend(Set<NodeId> connected) {
        var calls = new AtomicInteger();

        return new ScriptedClusterNetwork(connected,
                                          _ -> calls.incrementAndGet() == 1
                                               ? WriteOutcome.BackpressureRefused::new
                                               : WriteOutcome.Sent::new);
    }

    private static void replyToSecond(HttpForwarder forwarder,
                                      ScriptedClusterNetwork network,
                                      HttpForwardRequest sent) {
        if (network.requests().size() == 2) {
            forwarder.onHttpForwardResponse(replyTo(sent));
        }
    }

    private static HttpForwardResponse replyTo(HttpForwardRequest sent) {
        return new HttpForwardResponse(B, sent.correlationId(), sent.requestId(), true, new byte[0], sent.pipeline());
    }

    private static void answer(HttpForwarder forwarder, ScriptedClusterNetwork network, HttpForwardRequest sent) {
        if (network.requests().size() == 1) {
            forwarder.onHttpForwardNotApplied(notApplied(sent, NotAppliedReason.ROUTE_NOT_FOUND));
        } else {
            forwarder.onHttpForwardResponse(new HttpForwardResponse(B,
                                                                    sent.correlationId(),
                                                                    sent.requestId(),
                                                                    true,
                                                                    new byte[0],
                                                                    sent.pipeline()));
        }
    }

    private static HttpForwardNotApplied notApplied(HttpForwardRequest sent, NotAppliedReason reason) {
        return new HttpForwardNotApplied(A, sent.correlationId(), sent.requestId(), reason, sent.pipeline());
    }

    private static String taskGroupPath() {
        return ManagementRoute.CLUSTER_CONFIG_APPLY.assemble(List.of()).unwrap();
    }

    private static String taskGroupGetPath() {
        return ManagementRoute.CLUSTER_CONFIG_GET.assemble(List.of()).unwrap();
    }

    private static HttpForwarder appForwarder(ClusterNetwork network, String method) {
        return appForwarder(network, method, timeSpan(150).millis());
    }

    private static HttpForwarder appForwarder(ClusterNetwork network, String method, TimeSpan hopTimeout) {
        return appForwarder(network, method, hopTimeout, Set.of(A, B));
    }

    private static HttpForwarder appForwarder(ClusterNetwork network,
                                              String method,
                                              TimeSpan hopTimeout,
                                              Set<NodeId> owners) {
        return HttpForwarder.httpForwarder(SELF,
                                           fixedRouteRegistry(method, owners),
                                           network,
                                           new NoopSerializer(),
                                           new FixedDeserializer(),
                                           hopTimeout,
                                           10L,
                                           3,
                                           () -> Set.of(SELF, A, B),
                                           HttpForwarder.UNASSIGNED_RESOLVER,
                                           HttpForwarder.NO_LEADER_RESOLVER,
                                           AccessibilityFilter.IDENTITY);
    }

    private static HttpForwarder taskGroupForwarder(ClusterNetwork network, TimeSpan hopTimeout, int retries) {
        return HttpForwarder.httpForwarder(SELF,
                                           fixedRouteRegistry("GET", Set.of(A)),
                                           network,
                                           new NoopSerializer(),
                                           new FixedDeserializer(),
                                           hopTimeout,
                                           10L,
                                           retries,
                                           () -> Set.of(SELF, A),
                                           _ -> Result.success(A),
                                           HttpForwarder.NO_LEADER_RESOLVER,
                                           AccessibilityFilter.IDENTITY);
    }

    private static String taskGroupPutPath() {
        return ManagementRoute.ARTIFACT_PUT.assemble(List.of("org.example", "demo", "1.0.0", "demo.jar")).unwrap();
    }

    private static String taskGroupDeletePath() {
        return ManagementRoute.CONFIG_DELETE.assemble(List.of("feature.flag")).unwrap();
    }

    /// Any core node can serve a path no management route matches; the forwarder is the same type the node builds for
    /// its management surface, entered through `forwardManagement`.
    private static HttpForwarder managementForwarder(ClusterNetwork network) {
        return appForwarder(network, "GET");
    }

    private static Object failureOf(Result<?> result) {
        return result.fold(cause -> cause,
                           value -> "succeeded: " + value);
    }

    private static HttpRequestContext context(String method, String path) {
        return HttpRequestContext.httpRequestContext(path, method, Map.of(), Map.of(), "retry-safety");
    }

    private static HttpRouteRegistry fixedRouteRegistry(String method, Set<NodeId> owners) {
        return new HttpRouteRegistry() {
            @Override
            public Option<RouteInfo> findRoute(String httpMethod, String path) {
                return Option.some(RouteInfo.routeInfo(method, PREFIX, owners));
            }

            @Override
            public List<RouteInfo> allRoutes() {
                return List.of(RouteInfo.routeInfo(method, PREFIX, owners));
            }

            @Override
            public void onNodeRoutesPut(org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValuePut<org.pragmatica.aether.slice.kvstore.AetherKey.NodeRoutesKey, org.pragmatica.aether.slice.kvstore.AetherValue.NodeRoutesValue> valuePut) {}

            @Override
            public void onNodeRoutesRemove(org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValueRemove<org.pragmatica.aether.slice.kvstore.AetherKey.NodeRoutesKey, org.pragmatica.aether.slice.kvstore.AetherValue.NodeRoutesValue> valueRemove) {}

            @Override
            public void evictNode(NodeId nodeId) {}
        };
    }

    /// Records every forward; the per-node outcome and an optional reaction to each send are scripted.
    private static final class ScriptedClusterNetwork implements ClusterNetwork {
        private final Set<NodeId> connected = ConcurrentHashMap.newKeySet();
        private final Fn1<Fn1<WriteOutcome, NodeId>, NodeId> outcomes;
        private final List<HttpForwardRequest> requests = new CopyOnWriteArrayList<>();
        private final List<NodeId> targets = new CopyOnWriteArrayList<>();

        private volatile Consumer<HttpForwardRequest> onSend = _ -> {};

        private final java.util.concurrent.atomic.AtomicInteger peerQueries = new AtomicInteger();
        /// The n-th `connectedPeers()` call answers empty; 0 hides nothing.
        private volatile int hiddenPeerQuery;
        /// Frames the transport still holds unsent, as its offline buffer does for an ended link.
        private final List<HttpForwardRequest> unsent = new CopyOnWriteArrayList<>();
        /// Resolved by the first frame taken back.
        private final Promise<Unit> withdrawn = Promise.promise();

        void hold(HttpForwardRequest request) {
            unsent.add(request);
        }

        /// The link is back: what is still held goes out now.
        List<HttpForwardRequest> linkReturns() {
            var flushed = List.copyOf(unsent);

            unsent.clear();

            return flushed;
        }

        @Override
        public <M extends ProtocolMessage> boolean withdraw(NodeId nodeId, M message) {
            var held = unsent.remove(message);

            if (held) {
                withdrawn.succeed(unit());
            }

            return held;
        }

        ScriptedClusterNetwork(Set<NodeId> connected, Fn1<Fn1<WriteOutcome, NodeId>, NodeId> outcomes) {
            this.connected.addAll(connected);
            this.outcomes = outcomes;
        }

        List<NodeId> targets() {
            return List.copyOf(targets);
        }

        List<HttpForwardRequest> requests() {
            return List.copyOf(requests);
        }

        void disconnect(NodeId node) {
            connected.remove(node);
        }

        @Override
        public <M extends ProtocolMessage> Promise<WriteOutcome> send(NodeId nodeId, M message, TimeSpan offlineTtl) {
            var request = (HttpForwardRequest) message;

            targets.add(nodeId);
            requests.add(request);
            var outcome = outcomes.apply(nodeId).apply(nodeId);

            if (outcome instanceof WriteOutcome.ConnectionDead) {
                hold(request);
            }

            onSend.accept(request);

            return Promise.success(outcome);
        }

        @Override
        public <M extends ProtocolMessage> Promise<WriteOutcome> send(NodeId nodeId, M message) {
            throw new AssertionError("a forward must go through the TTL-bounded send");
        }

        @Override
        public <M extends ProtocolMessage> Unit broadcast(M message) {
            return unit();
        }

        @Override
        public void connect(NetworkServiceMessage.ConnectNode connectNode) {}

        @Override
        public void disconnect(NetworkServiceMessage.DisconnectNode disconnectNode) {}

        @Override
        public void listNodes(NetworkServiceMessage.ListConnectedNodes listConnectedNodes) {}

        @Override
        public void handleSend(NetworkServiceMessage.Send send) {}

        @Override
        public void handleBroadcast(NetworkServiceMessage.Broadcast broadcast) {}

        @Override
        public Promise<Unit> start() {
            return Promise.unitPromise();
        }

        @Override
        public Promise<Unit> stop() {
            return Promise.unitPromise();
        }

        @Override
        public int connectedNodeCount() {
            return connected.size();
        }

        @Override
        public Set<NodeId> connectedPeers() {
            return peerQueries.incrementAndGet() == hiddenPeerQuery
                   ? Set.of()
                   : Set.copyOf(connected);
        }

        @Override
        public Option<Server> server() {
            return Option.none();
        }
    }

    private static final class NoopSerializer implements Serializer {
        @Override
        public <T> void write(io.netty.buffer.ByteBuf byteBuf, T object) {}

        @Override
        public <T> byte[] encode(T value) {
            return new byte[0];
        }
    }

    /// Every success payload decodes to the same 200 response.
    private static final class FixedDeserializer implements Deserializer {
        static final AtomicInteger DECODES = new AtomicInteger();

        @Override
        public <T> T read(io.netty.buffer.ByteBuf byteBuf) {
            return null;
        }

        @Override
        @SuppressWarnings("unchecked")
        public <T> T decode(byte[] bytes) {
            DECODES.incrementAndGet();

            return (T) OK;
        }
    }
}
