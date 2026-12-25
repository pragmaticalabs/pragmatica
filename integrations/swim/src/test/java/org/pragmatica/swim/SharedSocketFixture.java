// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// See LICENSE in the repository root for full terms.
package org.pragmatica.swim;

import java.net.InetSocketAddress;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;

import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.DatagramChannel;
import io.netty.channel.socket.DatagramPacket;
import io.netty.channel.socket.nio.NioDatagramChannel;
import io.netty.bootstrap.Bootstrap;

import org.pragmatica.consensus.net.quic.SharedUdpPort;

/// A stand-in for the QUIC server's socket (#3899): one UDP channel with the demux first and a recorder after it, standing where
/// the QUIC codec stands. What the recorder sees is exactly what QUIC's decoder would see. The channel binds port 0 and is held
/// until [#close]; it is never closed and re-bound, so there is no pick-then-rebind window.
final class SharedSocketFixture implements AutoCloseable {
    /// One datagram as the QUIC side received it: its first byte and the thread that ran the read.
    record QuicRead(int firstByte, Thread thread) {}

    private final SharedUdpPort port;
    private final NioEventLoopGroup group = new NioEventLoopGroup(1);
    private final BlockingQueue<QuicRead> quicReads = new LinkedBlockingQueue<>();
    private final Channel channel;

    private SharedSocketFixture(SharedUdpPort port) throws InterruptedException {
        this.port = port;
        this.channel = new Bootstrap().group(group)
                                      .channel(NioDatagramChannel.class)
                                      .handler(new ChannelInitializer<DatagramChannel>() {
                                                   @Override
                                                   protected void initChannel(DatagramChannel ch) {
                                                       ch.pipeline().addLast(port.demux(), new QuicSide(quicReads));
                                                   }
                                               })
                                      .bind(new InetSocketAddress("127.0.0.1", 0))
                                      .sync()
                                      .channel();
    }

    /// Binds the socket AND publishes it to `port`, as a started QUIC server does.
    static SharedSocketFixture boundAndPublished(SharedUdpPort port) throws InterruptedException {
        var fixture = new SharedSocketFixture(port);

        port.publish(fixture.channel);

        return fixture;
    }

    int udpPort() {
        return ((InetSocketAddress) channel.localAddress()).getPort();
    }

    BlockingQueue<QuicRead> quicReads() {
        return quicReads;
    }

    @Override
    public void close() {
        port.release(channel);
        channel.close().syncUninterruptibly();
        group.shutdownGracefully(0, 5, java.util.concurrent.TimeUnit.SECONDS).syncUninterruptibly();
    }

    private static final class QuicSide extends SimpleChannelInboundHandler<DatagramPacket> {
        private final BlockingQueue<QuicRead> reads;

        QuicSide(BlockingQueue<QuicRead> reads) {
            this.reads = reads;
        }

        @Override
        protected void channelRead0(ChannelHandlerContext context, DatagramPacket packet) {
            var content = packet.content();

            reads.add(new QuicRead(content.getUnsignedByte(content.readerIndex()), Thread.currentThread()));
        }
    }
}
