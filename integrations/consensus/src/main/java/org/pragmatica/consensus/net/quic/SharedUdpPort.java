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
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;

import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.EventLoop;
import io.netty.channel.socket.DatagramPacket;
import io.netty.util.concurrent.Future;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.pragmatica.lang.Option.option;
import static org.pragmatica.lang.Unit.unit;


/// The cluster's one UDP socket as SWIM sees it (#3899): a stable seam the transport owns, in front of whichever
/// [QuicClusterServer] instance currently holds the bound channel.
///
/// A server's channel exists only from its bind to its stop, so SWIM cannot hold it. It holds this port, and a certificate
/// rotation keeps the channel (the server replaces only its QUIC codec, behind [#demux]): the
/// server [#publish]es the channel it bound and [#release]s it when it stops, the SWIM transport [#attach]es a
/// [Receiver] once and [#send]s through whatever channel is current. A datagram is split by [UdpDemux] in a handler
/// ahead of the QUIC codec ([#demux]): QUIC packets continue to the codec untouched, SWIM frames end here.
///
/// GUARANTEE: a send or a receive never touches a channel that was not published by a completed bind, and never one that
/// was released. MECHANISM: the only writer of the channel reference is [#publish] (called after the server's bind
/// settled and its own stop slot accepted the channel, #1456) and the compare-and-clear [#release]; a publish of a channel
/// that already closed clears itself, so a stop racing the publish cannot leave a dead channel visible.
///
/// SWIM frames are NOT routed through the QUIC codec in either direction: a send writes from the demux handler's own
/// context, which is ahead of the codec, so the detector depends on no QUIC connection.
public final class SharedUdpPort {
    private static final Logger log = LoggerFactory.getLogger(SharedUdpPort.class);

    /// Takes the SWIM frames of the shared socket. Called on the socket's event loop with a copy of the frame (tag removed),
    /// so an implementation must hand the work to its own thread: decrypting there would delay QUIC.
    @FunctionalInterface
    public interface Receiver {
        @Contract
        void onDatagram(InetSocketAddress sender, byte[] frame);
    }

    private final AtomicReference<Channel> bound = new AtomicReference<>();
    private final AtomicReference<Receiver> receiver = new AtomicReference<>();
    private final AtomicLong unroutable = new AtomicLong();
    private final AtomicLong unattached = new AtomicLong();

    private SharedUdpPort() {}

    public static SharedUdpPort sharedUdpPort() {
        return new SharedUdpPort();
    }

    /// The handler a pipeline puts FIRST, ahead of the QUIC codec (or alone, for a SWIM-only socket).
    public ChannelHandler demux() {
        return new UdpDemuxHandler(this);
    }

    /// Called by the owner of the socket once its bind has settled. A channel that is already closed is not left visible.
    @Contract
    public void publish(Channel channel) {
        bound.set(channel);
        if (!channel.isOpen()) {
            release(channel);
        }
    }

    /// Called by the owner of the socket before it closes the channel. Clears only `channel`: a later server that has
    /// already published its own channel is not cleared by the old server's late stop.
    @Contract
    public void release(Channel channel) {
        bound.compareAndSet(channel, null);
    }

    /// Registers the SWIM receiver; the latest registration wins.
    @Contract
    public void attach(Receiver newReceiver) {
        receiver.set(newReceiver);
    }

    /// True while a receiver is attached; a transport that stopped (or never started) leaves none.
    public boolean hasReceiver() {
        return receiver.get() != null;
    }

    /// Removes `current` if it is still the registered receiver; a newer registration is left in place.
    @Contract
    public void detach(Receiver current) {
        receiver.compareAndSet(current, null);
    }

    /// The UDP port of the published channel; empty before the bind settled and after the channel was released or closed.
    public Option<Integer> boundPort() {
        return activeChannel().map(Channel::localAddress)
                            .map(address -> ((InetSocketAddress) address).getPort());
    }

    /// The event loop of the published channel (the DNS resolver of the SWIM transport runs on it).
    public Option<EventLoop> eventLoop() {
        return activeChannel().map(Channel::eventLoop);
    }

    /// Sends one SWIM frame, tagged, from the shared socket. Fails when no bound channel is published. Success means the datagram
    /// was handed to the channel; UDP delivers nothing further, and a failed write is logged.
    public Result<Unit> send(InetSocketAddress target, byte[] frame) {
        return activeChannel().flatMap(UdpDemuxHandler::contextOf)
                            .map(context -> write(context, target, frame))
                            .toResult(QuicTransportError.General.SHARED_PORT_NOT_BOUND);
    }

    /// Datagrams the demux discarded because neither protocol owns them.
    public long unroutableCount() {
        return unroutable.get();
    }

    /// SWIM frames that arrived while no receiver was attached.
    public long unattachedCount() {
        return unattached.get();
    }

    @Contract
    void deliver(InetSocketAddress sender, byte[] frame) {
        option(receiver.get()).onPresent(current -> current.onDatagram(sender, frame))
              .onEmpty(unattached::incrementAndGet);
    }

    @Contract
    void countUnroutable() {
        unroutable.incrementAndGet();
    }

    private Option<Channel> activeChannel() {
        return option(bound.get()).filter(Channel::isActive);
    }

    private static Unit write(ChannelHandlerContext context, InetSocketAddress target, byte[] frame) {
        context.writeAndFlush(new DatagramPacket(tagged(context, frame),
                                                 target))
               .addListener(future -> logSendFailure(future, target));

        return unit();
    }

    private static ByteBuf tagged(ChannelHandlerContext context, byte[] frame) {
        return context.alloc()
                      .buffer(frame.length + 1)
                      .writeByte(UdpDemux.SWIM_TAG)
                      .writeBytes(frame);
    }

    @Contract
    private static void logSendFailure(Future<? super Void> future, InetSocketAddress target) {
        if (!future.isSuccess()) {
            log.warn("UDP send failed to {}: {}",
                     target,
                     future.cause().getMessage());
        }
    }

    /// Splits the shared socket's inbound datagrams by [UdpDemux]. Package-private: one instance per pipeline, built by [#demux].
    static final class UdpDemuxHandler extends ChannelInboundHandlerAdapter {
        private final SharedUdpPort port;

        UdpDemuxHandler(SharedUdpPort port) {
            this.port = port;
        }

        static Option<ChannelHandlerContext> contextOf(Channel channel) {
            return option(channel.pipeline().context(UdpDemuxHandler.class));
        }

        @Override
        @Contract
        public void channelRead(ChannelHandlerContext context, Object message) {
            if (message instanceof DatagramPacket packet) {
                route(context, packet);
            } else {
                context.fireChannelRead(message);
            }
        }

        @Contract
        private void route(ChannelHandlerContext context, DatagramPacket packet) {
            switch (UdpDemux.classify(firstByte(packet))) {
                case QUIC -> context.fireChannelRead(packet);
                case SWIM -> deliverAndRelease(packet);
                case DROP -> dropAndRelease(packet);
            }
        }

        /// An empty datagram has no first byte; the rule reads it as a byte that is neither protocol's.
        private static byte firstByte(DatagramPacket packet) {
            var content = packet.content();

            return content.isReadable()
                   ? content.getByte(content.readerIndex())
                   : 0;
        }

        @Contract
        private void deliverAndRelease(DatagramPacket packet) {
            var content = packet.content();
            var sender = packet.sender();
            var frame = new byte[content.readableBytes() - 1];

            content.skipBytes(1).readBytes(frame);
            packet.release();
            port.deliver(sender, frame);
        }

        @Contract
        private void dropAndRelease(DatagramPacket packet) {
            packet.release();
            port.countUnroutable();
        }
    }
}
