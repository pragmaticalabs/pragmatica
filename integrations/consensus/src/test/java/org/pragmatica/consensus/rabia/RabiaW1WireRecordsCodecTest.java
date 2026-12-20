/*
 *  Copyright (c) 2025 Sergiy Yevtushenko.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */
package org.pragmatica.consensus.rabia;

import io.netty.buffer.Unpooled;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;
import org.pragmatica.consensus.ConsensusCodecs;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Asynchronous.SnapshotReq;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Asynchronous.SnapshotResp;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Asynchronous.SyncMetaReq;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Asynchronous.SyncMetaResp;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Asynchronous.VoterHeartbeat;
import org.pragmatica.consensus.rabia.engine.EngineIncarnationId;
import org.pragmatica.consensus.rabia.engine.Roster;
import org.pragmatica.consensus.rabia.engine.VoterId;
import org.pragmatica.serialization.FrameworkCodecs;
import org.pragmatica.serialization.SliceCodec;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// Rabia Wave 1 RG: each new wire record survives encode and decode through the real generated codec, and a 5-seat roster
/// carried as primitive columns is rebuilt equal through `VoterId.voterId` and `Roster.roster`.
class RabiaW1WireRecordsCodecTest {
    private static final SliceCodec CODEC = SliceCodec.sliceCodec(FrameworkCodecs.frameworkCodecs(), allCodecs());
    private static final EngineIncarnationId INCARNATION = EngineIncarnationId.engineIncarnationId(0x1122334455667788L,
                                                                                                    0x99AABBCCDDEEFF00L);
    private static final EngineIncarnationId CONFIG_INCARNATION = EngineIncarnationId.engineIncarnationId(-7L, 42L);
    private static final VoterId SELF = voter("node-3", 9_001L);
    private static final Roster FIVE_SEATS = fiveSeats();
    private static final byte[] DIGEST = digest();
    private static final byte[] SNAPSHOT = "snapshot-bytes".getBytes(StandardCharsets.UTF_8);

    private static List<SliceCodec.TypeCodec<?>> allCodecs() {
        var all = new ArrayList<SliceCodec.TypeCodec<?>>();

        all.addAll(ConsensusCodecs.CODECS);
        all.addAll(RabiaCodecs.CODECS);

        return all;
    }

    private static VoterId voter(String node, long bootToken) {
        return NodeId.nodeId(node)
                     .flatMap(nodeId -> VoterId.voterId(nodeId, bootToken))
                     .unwrap();
    }

    private static Roster fiveSeats() {
        return Roster.roster(List.of(voter("node-5", 55L),
                                     voter("node-1", 11L),
                                     voter("node-4", 44L),
                                     voter("node-2", 22L),
                                     SELF))
                     .unwrap();
    }

    private static byte[] digest() {
        var bytes = new byte[32];

        IntStream.range(0, bytes.length)
                 .forEach(index -> bytes[index] = (byte) (index * 7 + 1));

        return bytes;
    }

    private static <T> T roundTrip(T original) {
        var buf = Unpooled.buffer();

        CODEC.write(buf, original);

        return CODEC.read(buf);
    }

    @Test
    void voterHeartbeat_roundTrips_withItsVoterAndIncarnation() {
        var original = VoterHeartbeat.voterHeartbeat(INCARNATION, 3L, SELF, 17L);
        VoterHeartbeat decoded = roundTrip(original);

        assertEquals(original, decoded);
        assertEquals(INCARNATION, decoded.incarnation());
        assertEquals(SELF, decoded.voter().unwrap());
        assertEquals(17L, decoded.beat());
    }

    @Test
    void syncMetaReq_roundTrips_withItsRequester() {
        var original = SyncMetaReq.syncMetaReq(1L, INCARNATION, 3L, 0L, SELF);
        SyncMetaReq decoded = roundTrip(original);

        assertEquals(original, decoded);
        assertEquals(INCARNATION, decoded.incarnation());
        assertEquals(SELF, decoded.requester().unwrap());
    }

    @Test
    void syncMetaResp_roundTrips_andRebuildsTheFiveSeatRosterEqual() {
        var original = SyncMetaResp.syncMetaResp(4L, INCARNATION, SELF, CONFIG_INCARNATION, 6L, FIVE_SEATS, 1_234L, DIGEST);
        SyncMetaResp decoded = roundTrip(original);

        assertEquals(original, decoded);
        assertEquals(5, decoded.rosterNodeIds().size());
        assertEquals(FIVE_SEATS, decoded.roster().unwrap());
        assertEquals(CONFIG_INCARNATION, decoded.configIncarnation());
        assertEquals(6L, decoded.configEpoch());
        assertEquals(SELF, decoded.responder().unwrap());
        assertEquals(1_234L, decoded.currentPhase());
        assertArrayEquals(DIGEST, decoded.snapshotDigest());
    }

    @Test
    void snapshotReq_roundTrips_withItsRequester() {
        var original = SnapshotReq.snapshotReq(4L, INCARNATION, SELF);
        SnapshotReq decoded = roundTrip(original);

        assertEquals(original, decoded);
        assertEquals(SELF, decoded.requester().unwrap());
    }

    @Test
    void snapshotResp_roundTrips_andRebuildsTheFiveSeatRosterEqual() {
        var original = SnapshotResp.snapshotResp(4L, SELF, 1_234L, CONFIG_INCARNATION, 6L, FIVE_SEATS, DIGEST, SNAPSHOT);
        SnapshotResp decoded = roundTrip(original);

        assertEquals(original, decoded);
        assertEquals(FIVE_SEATS, decoded.roster().unwrap());
        assertEquals(SELF, decoded.donor().unwrap());
        assertArrayEquals(SNAPSHOT, decoded.snapshot());
        assertArrayEquals(DIGEST, decoded.snapshotDigest());
    }

    @Test
    void roster_columnsOfDifferentLength_failInsteadOfTruncating() {
        var original = SyncMetaResp.syncMetaResp(4L, INCARNATION, SELF, CONFIG_INCARNATION, 6L, FIVE_SEATS, 1_234L, DIGEST);
        var oneTokenShort = new SyncMetaResp(original.roundId(),
                                             original.incarnationMsb(),
                                             original.incarnationLsb(),
                                             original.sender(),
                                             original.senderBootToken(),
                                             original.configIncarnationMsb(),
                                             original.configIncarnationLsb(),
                                             original.configEpoch(),
                                             original.rosterNodeIds(),
                                             original.rosterBootTokens().subList(0, 4),
                                             original.currentPhase(),
                                             original.snapshotDigest());

        assertTrue(oneTokenShort.roster().isFailure());
    }
}
