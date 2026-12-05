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

import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.socket.DatagramPacket;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;

/// #3899: the seam SWIM holds in front of whichever [QuicClusterServer] instance owns the bound channel. The channel is visible
/// only between a completed [SharedUdpPort#publish] and its [SharedUdpPort#release]; a late release by an old server never
/// clears a newer one's channel.
class SharedUdpPortTest {
    private static final InetSocketAddress TARGET = new InetSocketAddress("127.0.0.1", 42000);
    private static final byte[] FRAME = {5, 6, 7};

    @Test
    void send_beforeAnyPublish_failsNotBound() {
        SharedUdpPort.sharedUdpPort().send(TARGET, FRAME)
                     .onSuccess(_ -> fail("a send with no published channel must fail"))
                     .onFailure(cause -> assertThat(cause).isEqualTo(QuicTransportError.General.SHARED_PORT_NOT_BOUND));
    }

    @Test
    void send_afterPublish_writesTheFrameUnderTheSwimTag_toTheTarget() {
        var port = SharedUdpPort.sharedUdpPort();
        var channel = new EmbeddedChannel(port.demux());

        port.publish(channel);
        port.send(TARGET, FRAME).onFailure(cause -> fail("send must succeed once published: " + cause.message()));

        DatagramPacket written = channel.readOutbound();

        assertThat(written.recipient()).isEqualTo(TARGET);
        assertThat(written.content().readByte()).as("the outbound frame starts with the demux tag").isEqualTo((byte) UdpDemux.SWIM_TAG);
        assertThat(readRest(written)).isEqualTo(FRAME);
        written.release();
        channel.finishAndReleaseAll();
    }

    @Test
    void release_ofAnotherChannel_doesNotClearTheCurrentOne() {
        var port = SharedUdpPort.sharedUdpPort();
        var current = new EmbeddedChannel(port.demux());
        var stale = new EmbeddedChannel(port.demux());

        port.publish(current);
        port.release(stale);

        assertThat(port.send(TARGET, FRAME).isSuccess()).as("the old server's late release must not blind SWIM").isTrue();

        port.release(current);

        assertThat(port.send(TARGET, FRAME).isFailure()).as("control: releasing the current channel does clear it").isTrue();
        current.finishAndReleaseAll();
        stale.finishAndReleaseAll();
    }

    @Test
    void publish_ofAnAlreadyClosedChannel_isNotLeftVisible() {
        var port = SharedUdpPort.sharedUdpPort();
        var channel = new EmbeddedChannel(port.demux());

        channel.close();
        port.publish(channel);

        assertThat(port.send(TARGET, FRAME).isFailure()).as("a dead channel must never be visible to SWIM").isTrue();
        assertThat(port.eventLoop().isEmpty()).isTrue();
    }

    @Test
    void send_afterThePublishedChannelClosedWithoutARelease_failsNotBound() {
        var port = SharedUdpPort.sharedUdpPort();
        var channel = new EmbeddedChannel(port.demux());

        port.publish(channel);
        channel.close();

        assertThat(port.send(TARGET, FRAME).isFailure()).as("a channel closed behind the port's back is not a send path").isTrue();
        assertThat(port.boundPort().isEmpty()).isTrue();
    }

    @Test
    void detach_removesOnlyTheReceiverItNames() {
        var port = SharedUdpPort.sharedUdpPort();
        SharedUdpPort.Receiver first = (_, _) -> {};
        SharedUdpPort.Receiver second = (_, _) -> {};

        port.attach(first);
        port.attach(second);
        port.detach(first);

        assertThat(port.hasReceiver()).as("the newer registration survives the older one's detach").isTrue();

        port.detach(second);

        assertThat(port.hasReceiver()).isFalse();
    }

    private static byte[] readRest(DatagramPacket packet) {
        var rest = new byte[packet.content().readableBytes()];

        packet.content().readBytes(rest);

        return rest;
    }
}
