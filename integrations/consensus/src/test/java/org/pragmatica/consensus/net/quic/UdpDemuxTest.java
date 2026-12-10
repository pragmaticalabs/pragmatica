/*
 *  Copyright (c) 2020-2025 Sergiy Yevtushenko.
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
package org.pragmatica.consensus.net.quic;

import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicReference;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.socket.DatagramPacket;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// #3899 invariant 1: a datagram reaches exactly one protocol, whatever its first byte. The enforcer is one demux on the shared
/// channel whose rule is total over 0x00-0xFF; these tests drive the REAL handler ([SharedUdpPort#demux]) in a pipeline, so the
/// claim is about where bytes go, not about what a helper function returns.
///
/// The expected side is written from RFC 9000 section 17 (a QUIC packet always has the fixed bit 0x40 set), not from
/// `UdpDemux`'s own constants, so a rule that drifts from the RFC goes red here instead of agreeing with itself.
class UdpDemuxTest {
    private static final int RFC_9000_FIXED_BIT = 0x40;
    private static final int TAILS_PER_FIRST_BYTE = 8;
    private static final int MAX_TAIL_BYTES = 1200;
    private static final long SEED = 3899L;
    private static final InetSocketAddress SENDER = new InetSocketAddress("127.0.0.1", 41000);
    private static final InetSocketAddress LOCAL = new InetSocketAddress("127.0.0.1", 41001);

    /// What one datagram did: the receiver's frames, the QUIC side's reads, and the demux's drop count.
    private record Outcome(List<byte[]> swim, List<byte[]> quic, long dropped) {}

    @Test
    void classify_swimTagHasTheQuicFixedBitClear() {
        assertThat(UdpDemux.SWIM_TAG & RFC_9000_FIXED_BIT)
            .as("a SWIM frame must never look like a QUIC packet: the tag may not carry the fixed bit")
            .isZero();
        assertThat(UdpDemux.QUIC_FIXED_BIT).as("the rule keys on the RFC 9000 fixed bit").isEqualTo(RFC_9000_FIXED_BIT);
    }

    /// The fuzz: every first byte x random tails; each datagram lands in exactly one of {QUIC codec, SWIM receiver, drop counter}.
    @Test
    void everyFirstByte_withRandomTails_isRoutedExactlyOnce_andByTheRule() {
        var random = new Random(SEED);
        var swimFirstBytes = new ArrayList<Integer>();

        for (var first = 0; first <= 0xFF; first++) {
            for (var attempt = 0; attempt < TAILS_PER_FIRST_BYTE; attempt++) {
                var tail = randomTail(random, attempt);
                var outcome = route(datagram(first, tail));
                var routes = outcome.swim().size() + outcome.quic().size() + (int) outcome.dropped();

                assertThat(routes).as("first byte 0x%02X (tail %d bytes) must be routed exactly once", first, tail.length)
                                  .isEqualTo(1);
                if ((first & RFC_9000_FIXED_BIT) != 0) {
                    assertThat(outcome.quic()).as("0x%02X has the fixed bit: QUIC's", first).hasSize(1);
                    assertThat(outcome.quic().getFirst()).as("QUIC gets the datagram untouched").isEqualTo(datagram(first, tail));
                } else if (!outcome.swim().isEmpty()) {
                    swimFirstBytes.add(first);
                    assertThat(outcome.swim().getFirst()).as("SWIM gets the tail, tag removed").isEqualTo(tail);
                } else {
                    assertThat(outcome.dropped()).as("0x%02X has the fixed bit clear and is not SWIM's: dropped", first).isEqualTo(1);
                }
            }
        }
        assertThat(swimFirstBytes.stream().distinct().toList()).as("exactly one first byte means SWIM").containsExactly(UdpDemux.SWIM_TAG);
    }

    @Test
    void emptyDatagram_isDroppedAndReachesNeitherProtocol() {
        var outcome = route(new byte[0]);

        assertThat(outcome.quic()).isEmpty();
        assertThat(outcome.swim()).isEmpty();
        assertThat(outcome.dropped()).isEqualTo(1);
    }

    /// The same bytes SWIM gets under the tag must NOT reach SWIM when the tag is missing: a QUIC-looking first byte is QUIC's.
    @Test
    void quicLookingDatagram_neverReachesTheSwimReceiver_evenWhenItsTailIsASwimFrame() {
        var swimFrame = new byte[]{1, 2, 3, 4};
        var quicLooking = datagram(0xC0, swimFrame);
        var outcome = route(quicLooking);

        assertThat(outcome.swim()).as("SWIM must not see a QUIC packet").isEmpty();
        assertThat(outcome.quic()).hasSize(1);
    }

    @Test
    void swimFrame_withNoReceiverAttached_isCountedAndNeverReachesQuic() {
        var port = SharedUdpPort.sharedUdpPort();
        var channel = new EmbeddedChannel(port.demux());

        channel.writeInbound(packet(datagram(UdpDemux.SWIM_TAG, new byte[]{9})));

        assertThat(port.unattachedCount()).isEqualTo(1);
        assertThat((Object) channel.readInbound()).as("QUIC's decoder must not see a SWIM frame").isNull();
        channel.finishAndReleaseAll();
    }

    @Test
    void swimFrame_isDeliveredWithItsSender() {
        var port = SharedUdpPort.sharedUdpPort();
        var sender = new AtomicReference<InetSocketAddress>();
        var channel = new EmbeddedChannel(port.demux());

        port.attach((from, frame) -> sender.set(from));
        channel.writeInbound(packet(datagram(UdpDemux.SWIM_TAG, new byte[]{7})));

        assertThat(sender.get()).isEqualTo(SENDER);
        channel.finishAndReleaseAll();
    }

    private static Outcome route(byte[] datagram) {
        var port = SharedUdpPort.sharedUdpPort();
        var swim = new ArrayList<byte[]>();
        var quic = new ArrayList<byte[]>();
        var channel = new EmbeddedChannel(port.demux());

        port.attach((_, frame) -> swim.add(frame));
        channel.writeInbound(packet(datagram));
        drainQuic(channel, quic);
        channel.finishAndReleaseAll();

        return new Outcome(swim, quic, port.unroutableCount());
    }

    private static void drainQuic(EmbeddedChannel channel, List<byte[]> quic) {
        Object read;

        while ((read = channel.readInbound()) != null) {
            var forwarded = (DatagramPacket) read;

            quic.add(bytesOf(forwarded.content()));
            forwarded.release();
        }
    }

    private static byte[] bytesOf(ByteBuf content) {
        var bytes = new byte[content.readableBytes()];

        content.getBytes(content.readerIndex(), bytes);

        return bytes;
    }

    private static DatagramPacket packet(byte[] datagram) {
        return new DatagramPacket(Unpooled.wrappedBuffer(datagram), LOCAL, SENDER);
    }

    private static byte[] datagram(int first, byte[] tail) {
        var bytes = new byte[tail.length + 1];

        bytes[0] = (byte) first;
        System.arraycopy(tail, 0, bytes, 1, tail.length);

        return bytes;
    }

    /// Attempt 0 is the empty tail, attempt 1 a one-byte tail, the rest random lengths up to a datagram's size.
    private static byte[] randomTail(Random random, int attempt) {
        var length = attempt < 2
                     ? attempt
                     : random.nextInt(MAX_TAIL_BYTES + 1);
        var tail = new byte[length];

        random.nextBytes(tail);

        return tail;
    }
}
