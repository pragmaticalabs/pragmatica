// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.net.InetSocketAddress;
import java.util.concurrent.TimeUnit;

import org.pragmatica.consensus.net.quic.SharedUdpPort;
import org.pragmatica.lang.Contract;

import io.netty.bootstrap.Bootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.nio.NioDatagramChannel;

/// A bound, published [SharedUdpPort] for node tests that need a SWIM transport to attach to (#3899): the cluster's one UDP socket,
/// with the production demux in its pipeline and nothing behind it, as if the QUIC server had bound it. `close` frees the socket.
public final class SharedPortFixture implements AutoCloseable {
    private final NioEventLoopGroup group = new NioEventLoopGroup(1);
    private final SharedUdpPort port = SharedUdpPort.sharedUdpPort();
    private final Channel channel;

    private SharedPortFixture(int clusterPort) throws InterruptedException {
        var sharedPort = port;

        channel = new Bootstrap().group(group)
                                 .channel(NioDatagramChannel.class)
                                 .handler(new ChannelInitializer<NioDatagramChannel>() {
                                              @Override
                                              @Contract
                                              protected void initChannel(NioDatagramChannel ch) {
                                                  ch.pipeline().addLast(sharedPort.demux());
                                              }
                                          })
                                 .bind(new InetSocketAddress(clusterPort))
                                 .sync()
                                 .channel();
        port.publish(channel);
    }

    /// Binds the cluster's UDP port on the wildcard address, as the QUIC server does.
    public static SharedPortFixture boundOn(int clusterPort) throws InterruptedException {
        return new SharedPortFixture(clusterPort);
    }

    public SharedUdpPort port() {
        return port;
    }

    @Override
    @Contract
    public void close() {
        port.release(channel);
        channel.close().awaitUninterruptibly(5, TimeUnit.SECONDS);
        group.shutdownGracefully(0, 5, TimeUnit.SECONDS).awaitUninterruptibly(5, TimeUnit.SECONDS);
    }
}
