// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.http;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.DoubleSupplier;

import io.netty.buffer.ByteBuf;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.api.FakeOwnerSeam;
import org.pragmatica.aether.http.forward.HttpForwardMessage.HttpForwardRequest;
import org.pragmatica.aether.http.forward.HttpForwardMessage.HttpForwardResponse;
import org.pragmatica.aether.http.handler.HttpResponseData;
import org.pragmatica.aether.http.forward.HttpForwardMessage.Pipeline;
import org.pragmatica.aether.stream.forward.RefusalBackoff;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.ProtocolMessage;
import org.pragmatica.consensus.net.ClusterNetwork;
import org.pragmatica.consensus.net.NetworkServiceMessage;
import org.pragmatica.consensus.net.OutboundMessageLimit;
import org.pragmatica.consensus.net.WriteOutcome;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.OwnerLifetime;
import org.pragmatica.net.tcp.Server;
import org.pragmatica.serialization.Serializer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.consensus.NodeId.nodeId;
import static org.pragmatica.lang.Unit.unit;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// #2569 / #2583 P2 (know 89e17399a9 shape): a forward reply the transport proves it did not write is re-sent after a hold
/// of 250 ms doubling to 4 s (+-20% jitter, per reply: a burst does not escalate one shared backoff), until the requester's budget cannot cover the next hold.
/// A fake clock and scheduler drive the sequence; the unit random is fixed at 0.5 (no jitter) unless a test says otherwise.
class ForwardReplySenderTest {
    private static final NodeId ENTRY = nodeId("entry-1").unwrap();
    private static final NodeId OTHER = nodeId("other-1").unwrap();
    private static final HttpForwardResponse REPLY = reply("req-1");

    private final AtomicLong nowNanos = new AtomicLong();
    private final FakeOwnerSeam seam = new FakeOwnerSeam();
    private final List<WriteOutcome> script = new ArrayList<>();
    private final List<HttpForwardResponse> writes = new ArrayList<>();
    private final AtomicInteger jitterDraws = new AtomicInteger();
    private final List<HttpResponseData> encoded = new ArrayList<>();
    private Runnable duringSend = () -> {};
    private int maxPayloadBytes = Integer.MAX_VALUE;

    @Test
    void send_writtenFirstTime_isNeverResent() {
        script.add(sent());

        deliver(resender(() -> 0.5), REPLY, timeSpan(10).seconds());

        assertThat(writes).hasSize(1);
        assertThat(holds()).isEmpty();
    }

    @Test
    void send_refusedOnce_isResentAfterTheFirstHold_thenStops() {
        script.add(refused());
        script.add(sent());

        deliver(resender(() -> 0.5), REPLY, timeSpan(10).seconds());
        runScheduled();

        assertThat(holds()).extracting(TimeSpan::millis).containsExactly(250L);
        assertThat(writes).as("the same frame, twice").containsExactly(REPLY, REPLY);
        assertThat(seam.nextLive().isEmpty()).isTrue();
    }

    @Test
    void send_refusedConsecutively_holdsDoubleToTheCapAndStayThere() {
        for (var i = 0; i < 9; i++) {
            script.add(refused());
        }
        script.add(sent());

        deliver(resender(() -> 0.5), REPLY, timeSpan(1).hours());
        runScheduled();

        assertThat(holds()).extracting(TimeSpan::millis).containsExactly(250L, 500L, 1000L, 2000L, 4000L, 4000L, 4000L, 4000L, 4000L);
        assertThat(writes).hasSize(10);
    }

    @Test
    void send_holdJitterStaysWithinPlusMinusTwentyPercent() {
        script.add(refused());
        script.add(refused());
        script.add(sent());
        var draws = new double[]{0.0, Math.nextDown(1.0)};
        var next = new int[]{0};
        DoubleSupplier random = () -> draws[next[0]++];

        deliver(resender(random), REPLY, timeSpan(1).hours());
        runScheduled();

        assertThat(holds().get(0).millis()).as("first hold, low draw: 250 ms - 20%").isEqualTo(200L);
        assertThat(holds().get(1).millis()).as("second hold, high draw: 500 ms + 20%").isBetween(599L, 600L);
    }

    @Test
    void send_aLaterReply_startsAtTheFirstHold_whateverAnEarlierOneEscalatedTo() {
        script.add(refused());
        script.add(refused());
        script.add(sent());
        var resender = resender(() -> 0.5);

        deliver(resender, REPLY, timeSpan(1).hours());
        runScheduled();
        script.add(refused());
        script.add(sent());
        deliver(resender, reply("req-2"), timeSpan(1).hours());
        runScheduled();

        assertThat(holds()).extracting(TimeSpan::millis).as("250, 500 for the first reply; 250 again for the second").containsExactly(250L, 500L, 250L);
    }

    @Test
    void send_holdsArePerReply_notPerPeerNorShared() {
        for (var i = 0; i < 4; i++) {
            script.add(refused());
        }
        script.add(sent());
        script.add(sent());
        var resender = resender(() -> 0.5);

        deliver(resender, REPLY, timeSpan(1).hours());
        deliver(resender, reply("req-2"), timeSpan(1).hours());
        runScheduled();

        assertThat(holds()).extracting(TimeSpan::millis)
                         .as("two replies to ONE peer: each is on its own schedule (250, 250 first holds; 500, 500 second)")
                         .containsExactly(250L, 250L, 500L, 500L);
    }

    /// The #2569 CI episode: 24 refusals in 6 ms. Five replies to one peer, each refused once, each requester waiting 2.5 s:
    /// a backoff shared by the burst gave them 250, 500, 1000, 2000, 4000 ms and dropped the fifth.
    @Test
    void send_aBurstOfRefusedReplies_allReachTheirRequestersWithinTheWindow() {
        for (var i = 0; i < 5; i++) {
            script.add(refused());
        }
        for (var i = 0; i < 5; i++) {
            script.add(sent());
        }
        var resender = resender(() -> 0.5);

        for (var i = 0; i < 5; i++) {
            deliver(resender, reply("req-" + i), timeSpan(2500).millis());
        }
        runScheduled();

        assertThat(holds()).extracting(TimeSpan::millis).containsExactly(250L, 250L, 250L, 250L, 250L);
        assertThat(writes).as("five first sends and five re-sends, none given up").hasSize(10);
        assertThat(nowNanos.get()).isLessThanOrEqualTo(timeSpan(2500).millis().nanos());
    }

    @Test
    void send_refusedUntilTheRequestersBudgetIsSpent_stopsAtTheBound() {
        for (var i = 0; i < 20; i++) {
            script.add(refused());
        }

        deliver(resender(() -> 0.5), REPLY, timeSpan(2).seconds());
        runScheduled();

        assertThat(holds()).extracting(TimeSpan::millis).as("250 + 500 + 1000 = 1750 ms spent; the next 2000 ms hold exceeds the 250 ms left").containsExactly(250L, 500L, 1000L);
        assertThat(writes).hasSize(4);
        assertThat(seam.nextLive().isEmpty()).isTrue();
        assertThat(nowNanos.get()).isLessThanOrEqualTo(timeSpan(2).seconds().nanos());
    }

    @Test
    void send_budgetShorterThanTheFirstHold_isNeverResent() {
        script.add(refused());

        deliver(resender(() -> 0.5), REPLY, timeSpan(100).millis());

        assertThat(holds()).isEmpty();
        assertThat(writes).hasSize(1);
    }

    @Test
    void send_encodeFailed_isNeverResent() {
        script.add(new WriteOutcome.EncodeFailed(ENTRY, "HttpForwardResponse"));

        deliver(resender(() -> 0.5), REPLY, timeSpan(10).seconds());

        assertThat(holds()).isEmpty();
        assertThat(writes).hasSize(1);
    }

    @Test
    void send_noPeerStateAndConnectionDead_areResent() {
        script.add(new WriteOutcome.NoPeerState(ENTRY));
        script.add(new WriteOutcome.ConnectionDead(ENTRY));
        script.add(sent());

        deliver(resender(() -> 0.5), REPLY, timeSpan(10).seconds());
        runScheduled();

        assertThat(writes).hasSize(3);
    }

    /// Production wiring pin: the production factory (real clock, real jittered backoff supplier; only the scheduler is captured) gives
    /// each reply its own backoff. One backoff shared by the replies would make the second reply's first hold the second hold (400-600 ms).
    @Test
    void productionResender_holdsASecondRefusedReplyForTheFirstHold_notAnEscalatedOne() {
        script.add(refused());
        script.add(refused());
        var resender = ForwardReplySender.forwardReplySender(() -> OTHER, OwnerLifetime.ownerLifetime(seam));

        deliver(resender, REPLY, timeSpan(1).hours());
        deliver(resender, reply("req-2"), timeSpan(1).hours());

        assertThat(holds()).extracting(TimeSpan::millis).hasSize(2).allSatisfy(hold -> assertThat(hold).isBetween(200L, 300L));
    }

    /// #3754 (a): a re-send armed before the stop never writes after it. The wrapper is fired by hand, past the cancel, so the
    /// verdict rests on the lifetime's own flag read and not only on the sweep.
    @Test
    void stop_endsAResendArmedBefore_soItNeverWritesAfterTheStop() {
        script.add(refused());
        script.add(sent());
        var resender = resender(() -> 0.5);

        deliver(resender, REPLY, timeSpan(10).seconds());
        assertThat(seam.nextLive().isPresent()).as("control: the refused reply armed a re-send").isTrue();
        resender.stop();
        seam.fire(0);

        assertThat(writes).as("the first send only; the re-send armed before the stop did not run").hasSize(1);
    }

    /// #3754 (b): a send in flight when the stop runs settles silently. The stop is called from inside the send, so the
    /// refusal outcome arrives on an ended lifetime; neither the backoff is consulted (no jitter draw, which a WARN or a re-arm
    /// would have needed) nor a re-send armed.
    @Test
    void stop_duringASend_settlesWithoutAWarnOrAReArm() {
        script.add(refused());
        var resender = resender(this::countedHalf);

        duringSend = resender::stop;
        deliver(resender, REPLY, timeSpan(10).seconds());

        assertThat(jitterDraws.get()).as("the outcome was not acted on").isZero();
        assertThat(seam.enqueued()).isZero();
    }

    /// Control for the test above: the same refusal without a stop draws the jitter once and arms a re-send, so the zero there
    /// is the stop's doing.
    @Test
    void send_refusedWithoutAStop_drawsTheJitterAndArmsAResend() {
        script.add(refused());

        deliver(resender(this::countedHalf), REPLY, timeSpan(10).seconds());

        assertThat(jitterDraws.get()).isEqualTo(1);
        assertThat(seam.enqueued()).isEqualTo(1);
    }

    /// #4063: a failure answer is size-checked like any other: an oversized one is replaced by the 502 problem, sent as an
    /// ordinary answer, and the oversized frame never reaches the transport.
    @Test
    void sendFailure_overTheFrameLimit_answers502Instead() {
        maxPayloadBytes = 64;
        script.add(sent());
        var request = new HttpForwardRequest(ENTRY, "corr-big", "req-big", new byte[0], Pipeline.MANAGEMENT, 10_000);

        resender(() -> 0.5).sendFailure(network, request, problemSerializer(), "x".repeat(4096));

        assertThat(writes).hasSize(1);
        assertThat(writes.getFirst().success()).isTrue();
        assertThat(writes.getFirst().correlationId()).isEqualTo("corr-big");
        assertThat(encoded).extracting(HttpResponseData::statusCode).containsExactly(502);
    }

    /// Encodes every problem answer to one byte and remembers it.
    private Serializer problemSerializer() {
        return new Serializer() {
            @Override public <T> void write(ByteBuf byteBuf, T object) {}

            @Override public <T> byte[] encode(T value) {
                encoded.add((HttpResponseData) value);

                return new byte[] {1};
            }
        };
    }

    private double countedHalf() {
        jitterDraws.incrementAndGet();

        return 0.5;
    }

    private void deliver(ForwardReplySender sender, HttpForwardResponse reply, TimeSpan budget) {
        sender.deliver(network, ENTRY, reply.requestId(), reply, budget);
    }

    private ForwardReplySender resender(DoubleSupplier random) {
        return ForwardReplySender.forwardReplySender(() -> OTHER, OwnerLifetime.ownerLifetime(seam),
                                                         nowNanos::get,
                                                         () -> RefusalBackoff.refusalBackoff(random));
    }

    private List<TimeSpan> holds() {
        return seam.delays();
    }

    /// Records every reply and answers each send with the next scripted outcome.
    private final ClusterNetwork network = new ClusterNetwork() {
        @Override
        public Result<Unit> validateOutboundMessage(ProtocolMessage message) {
            return message instanceof HttpForwardResponse response && response.payload().length > maxPayloadBytes
                   ? OutboundMessageLimit.TooLarge.FACTORY.apply(response.payload().length).result()
                   : Result.unitResult();
        }

        @Override
        public <M extends ProtocolMessage> Promise<WriteOutcome> send(NodeId nodeId, M message) {
            writes.add((HttpForwardResponse) message);
            duringSend.run();

            return Promise.success(script.removeFirst());
        }

        @Override
        public <M extends ProtocolMessage> Promise<WriteOutcome> send(NodeId nodeId, M message, TimeSpan offlineTtl) {
            throw new AssertionError("a reply goes through the plain send");
        }

        @Override public <M extends ProtocolMessage> Unit broadcast(M message) {return unit();}
        @Override public void connect(NetworkServiceMessage.ConnectNode connectNode) {}
        @Override public void disconnect(NetworkServiceMessage.DisconnectNode disconnectNode) {}
        @Override public void listNodes(NetworkServiceMessage.ListConnectedNodes listConnectedNodes) {}
        @Override public void handleSend(NetworkServiceMessage.Send send) {}
        @Override public void handleBroadcast(NetworkServiceMessage.Broadcast broadcast) {}
        @Override public Promise<Unit> start() {return Promise.unitPromise();}
        @Override public Promise<Unit> stop() {return Promise.unitPromise();}
        @Override public int connectedNodeCount() {return 0;}
        @Override public Set<NodeId> connectedPeers() {return Set.of();}
        @Override public Option<Server> server() {return Option.none();}
    };

    private void runScheduled() {
        while (seam.nextLive().isPresent()) {
            var task = seam.nextLive().unwrap();

            nowNanos.addAndGet(task.delay().nanos());
            task.runWrapper();
        }
    }

    private static WriteOutcome sent() {
        return new WriteOutcome.Sent(ENTRY);
    }

    private static WriteOutcome refused() {
        return new WriteOutcome.BackpressureRefused(ENTRY);
    }

    private static HttpForwardResponse reply(String requestId) {
        return new HttpForwardResponse(OTHER, "corr-" + requestId, requestId, true, new byte[0], Pipeline.MANAGEMENT);
    }
}
