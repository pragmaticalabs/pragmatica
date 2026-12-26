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

import org.pragmatica.lang.Contract;

import io.netty.channel.Channel;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPromise;
import io.netty.util.ReferenceCountUtil;


/// Test-only: a cut cable for one UDP socket. Sits ahead of the QUIC codec and drops every datagram in both directions, so
/// QUIC handshakes and Hellos meet silence, never a refusal. In the pipeline only while the cut is on; see
/// [QuicClusterNetwork#sever(boolean)].
final class DatagramCut extends ChannelDuplexHandler {
    private DatagramCut() {}

    /// Puts the cut on or takes it off. Runs on the channel's event loop, so two calls for one channel apply in their order.
    @Contract
    static void apply(Channel channel, boolean severed) {
        if (channel.eventLoop().inEventLoop()) {
            applyInLoop(channel, severed);
        } else {
            channel.eventLoop().execute(() -> applyInLoop(channel, severed));
        }
    }

    @Contract
    private static void applyInLoop(Channel channel, boolean severed) {
        var pipeline = channel.pipeline();
        var installed = pipeline.names().contains(DatagramCut.class.getName());

        if (severed && !installed) {
            pipeline.addFirst(DatagramCut.class.getName(), new DatagramCut());
        }

        if (!severed && installed) {
            pipeline.remove(DatagramCut.class.getName());
        }
    }

    @Contract
    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) {
        ReferenceCountUtil.release(msg);
    }

    /// Reports success: a sender cannot tell a lost datagram from a delivered one.
    @Contract
    @Override
    public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
        ReferenceCountUtil.release(msg);
        promise.trySuccess();
    }
}
