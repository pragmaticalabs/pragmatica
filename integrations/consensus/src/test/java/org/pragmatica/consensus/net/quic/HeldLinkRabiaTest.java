/*
 *  Copyright (c) 2020-2025 Sergiy Yevtushenko.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 */
package org.pragmatica.consensus.net.quic;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.mockito.invocation.InvocationOnMock;
import org.pragmatica.consensus.Command;
import org.pragmatica.consensus.ConsensusCodecs;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.StateMachine;
import org.pragmatica.consensus.net.BootTokens;
import org.pragmatica.consensus.net.ClusterNetwork;
import org.pragmatica.consensus.net.NetCodecs;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.consensus.net.WriteOutcome;
import org.pragmatica.consensus.net.quic.TransportTripwireFixtures.TripwireTopology;
import org.pragmatica.consensus.rabia.ProtocolConfig;
import org.pragmatica.consensus.rabia.RabiaCodecs;
import org.pragmatica.consensus.rabia.RabiaEngine;
import org.pragmatica.consensus.rabia.RabiaPersistence.SavedState;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Asynchronous.BatchCommitted;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Asynchronous.NewBatch;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Synchronous.Decision;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Synchronous.Propose;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Synchronous.SyncResponse;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Synchronous.VoteRound1;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Synchronous.VoteRound2;
import org.pragmatica.consensus.rabia.ResponderState;
import org.pragmatica.consensus.rabia.TestSerializers;
import org.pragmatica.consensus.topology.ClusterStateNotification;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.serialization.Serializer;
import org.pragmatica.serialization.SliceCodec;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.Mockito.mock;
import static org.pragmatica.consensus.net.quic.TransportTripwireFixtures.AWAIT;
import static org.pragmatica.consensus.net.quic.TransportTripwireFixtures.addressOf;
import static org.pragmatica.consensus.net.quic.TransportTripwireFixtures.awaitTrue;
import static org.pragmatica.consensus.net.quic.TransportTripwireFixtures.clientSsl;
import static org.pragmatica.consensus.net.quic.TransportTripwireFixtures.connected;
import static org.pragmatica.consensus.net.quic.TransportTripwireFixtures.infoOf;
import static org.pragmatica.consensus.net.quic.TransportTripwireFixtures.serverSsl;

/// #4801 with the real consumer of "not sent": two Rabia engines (a quorum of three voters, the third is absent) over real QUIC.
/// The acceptor proposes while the dialer has not taken the link yet: the batch announcement is never buffered, so it is reported
/// as not sent and lost; the proposal carries the same batch and waits in the buffer, as every repeat of it does.
@Timeout(120)
class HeldLinkRabiaTest {
    private static final NodeId LOW = new NodeId("aaa-held");
    private static final NodeId HIGH = new NodeId("zzz-held");
    private static final NodeId ABSENT = new NodeId("mmm-held");
    private static final TimeSpan PING = TimeSpan.timeSpan(30).seconds();
    private static final SliceCodec CODEC =
        SliceCodec.sliceCodec(TestSerializers.stringCommandSerializer(Write.class, Write::value, Write::new),
                              Stream.of(ConsensusCodecs.CODECS, NetCodecs.CODECS, RabiaCodecs.CODECS)
                                    .<SliceCodec.TypeCodec<?>> flatMap(List::stream)
                                    .toList());

    private final List<QuicClusterNetwork> networks = new ArrayList<>();
    private final List<RabiaEngine<Write>> engines = new ArrayList<>();
    private final List<WriteOutcome> batchOutcomes = new CopyOnWriteArrayList<>();
    private final List<WriteOutcome> proposalOutcomes = new CopyOnWriteArrayList<>();

    @AfterEach
    void tearDown() {
        engines.forEach(engine -> engine.stop().await(AWAIT));
        networks.forEach(network -> network.stop().await(AWAIT));
    }

    @Test
    void writeProposedDuringTheHold_isAnnouncedAsNotSent_isRepeated_andIsDecidedOnBothNodes() {
        var parked = new AtomicBoolean();
        var release = Promise.<Unit>promise();
        var acceptorRouter = MessageRouter.mutable();
        var dialerRouter = MessageRouter.mutable();
        var acceptor = startedNetwork(HIGH, acceptorRouter, BootTokens.bootTokens(0x0055L));
        var dialer = startedNetwork(LOW, dialerRouter, AcceptorVerdictTripwireTest.parkingFirstHello(parked, release));
        var acceptorWrites = new AppliedWrites();
        var dialerWrites = new AppliedWrites();
        var proposer = activeEngine(HIGH, LOW, recording(acceptor), acceptorWrites, acceptorRouter);

        activeEngine(LOW, HIGH, dialer, dialerWrites, dialerRouter);
        dialer.dialForTests(infoOf(HIGH, acceptor), false);
        awaitTrue(parked::get, AWAIT, "the acceptor's Hello is parked at the dialer");
        assertThat(connected(acceptor, LOW)).as("control: the acceptor bound the link").isTrue();

        proposer.apply(List.of(new Write("held")));
        awaitTrue(() -> proposalOutcomes.size() >= 2, AWAIT, "the engine repeated its proposal during the hold");
        assertThat(batchOutcomes).as("the batch announcement during the hold")
                  .isNotEmpty()
                  .allMatch(WriteOutcome.ConnectionDead.class::isInstance);
        assertThat(acceptor.offlineBufferSizeForTests(LOW)).as("the proposal and its repeat wait in the buffer")
                  .isGreaterThanOrEqualTo(2);
        assertThat(acceptorWrites.applied).as("control: nothing is decided without the dialer").isEmpty();

        release.succeed(Unit.unit());
        awaitTrue(() -> !acceptorWrites.applied.isEmpty() && !dialerWrites.applied.isEmpty(), AWAIT, "both nodes applied the write");

        assertThat(acceptorWrites.applied).as("applied at the acceptor").containsExactly(new Write("held"));
        assertThat(dialerWrites.applied).as("applied at the dialer").containsExactly(new Write("held"));
    }

    private QuicClusterNetwork startedNetwork(NodeId self, MessageRouter router, BootTokens tokens) {
        var network = new QuicClusterNetwork(new TripwireTopology(self, false, PING),
                                             CODEC,
                                             CODEC,
                                             router,
                                             serverSsl("tripwire-server"),
                                             clientSsl("tripwire-client"));

        networks.add(network);
        network.setBootTokens(tokens);
        network.startOnPort(0).await(AWAIT).onFailure(cause -> fail("start failed: " + cause.message()));

        return network;
    }

    private RabiaEngine<Write> activeEngine(NodeId self,
                                            NodeId peer,
                                            ClusterNetwork network,
                                            AppliedWrites writes,
                                            MessageRouter.MutableRouter router) {
        var voters = new TripwireTopology(self, false, PING).addPeer(voter(peer)).addPeer(voter(ABSENT));
        var engine = new RabiaEngine<>(voters, network, writes, ProtocolConfig.testConfig());

        engines.add(engine);
        router.addRoute(Propose.class, engine::processPropose);
        router.addRoute(VoteRound1.class, engine::processVoteRound1);
        router.addRoute(VoteRound2.class, engine::processVoteRound2);
        router.addRoute(Decision.class, engine::processDecision);
        router.addRoute(NewBatch.class, engine::handleNewBatch);
        router.addRoute(BatchCommitted.class, engine::handleBatchCommitted);
        engine.clusterState(ClusterStateNotification.active());
        Stream.of(peer, ABSENT)
              .forEach(id -> engine.processSyncResponse(new SyncResponse<>(id, SavedState.empty(), ResponderState.COLD)));
        awaitTrue(engine::isActive, AWAIT, "control: the engine of " + self + " is active");

        return engine;
    }

    private static NodeInfo voter(NodeId id) {
        return NodeInfo.nodeInfo(id, addressOf("127.0.0.1", 19994));
    }

    /// The real network, with the outcome of every batch announcement and proposal sent to the dialer written down.
    private ClusterNetwork recording(QuicClusterNetwork network) {
        return mock(ClusterNetwork.class, invocation -> recorded(invocation, network));
    }

    @SuppressWarnings("unchecked")
    private Object recorded(InvocationOnMock call, QuicClusterNetwork network) throws Throwable {
        var answer = call.getMethod().invoke(network, call.getArguments());

        if (call.getMethod().getName().equals("send") && call.getArgument(0).equals(LOW)) {
            switch (call.<Object>getArgument(1)) {
                case NewBatch<?> _ -> ((Promise<WriteOutcome>) answer).onSuccess(batchOutcomes::add);
                case Propose<?> _ -> ((Promise<WriteOutcome>) answer).onSuccess(proposalOutcomes::add);
                default -> {}
            }
        }

        return answer;
    }

    record Write(String value) implements Command {}

    static final class AppliedWrites implements StateMachine<Write> {
        final List<Write> applied = new CopyOnWriteArrayList<>();

        @Override
        @SuppressWarnings("unchecked")
        public <R> List<R> process(Batch<Write> batch) {
            applied.addAll(batch.commands());

            return batch.commands().stream().map(write -> (R) write.value()).toList();
        }

        @Override public Serializer serializer() {return CODEC;}
        @Override public Result<byte[]> makeSnapshot() {return Result.success(new byte[0]);}
        @Override public Result<Unit> restoreSnapshot(byte[] snapshot) {return Result.unitResult();}
        @Override public Unit reset() {return Unit.unit();}
    }
}
