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
 *
 */
package org.pragmatica.http;

import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse.BodyHandlers;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import com.sun.net.httpserver.HttpServer;
import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelPromise;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.nio.NioDatagramChannel;
import io.netty.handler.codec.http3.DefaultHttp3DataFrame;
import io.netty.handler.codec.http3.DefaultHttp3Headers;
import io.netty.handler.codec.http3.DefaultHttp3HeadersFrame;
import io.netty.handler.codec.http3.Http3;
import io.netty.handler.codec.http3.Http3DataFrame;
import io.netty.handler.codec.http3.Http3HeadersFrame;
import io.netty.handler.codec.http3.Http3RequestStreamInboundHandler;
import io.netty.handler.codec.http3.Http3ServerConnectionHandler;
import io.netty.handler.codec.quic.InsecureQuicTokenHandler;
import io.netty.handler.codec.quic.QuicChannel;
import io.netty.handler.codec.quic.QuicSslContext;
import io.netty.handler.codec.quic.QuicSslContextBuilder;
import io.netty.handler.codec.quic.QuicStreamChannel;
import io.netty.handler.ssl.util.InsecureTrustManagerFactory;
import io.netty.util.ReferenceCountUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.pragmatica.lang.Result;
import org.pragmatica.net.tcp.QuicSslContextFactory;
import org.pragmatica.testing.PollUntil;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// Follow-up of #4043 / #2022: every channel the client opens for a request is closed when the request's promise
/// completes, on every path: the bound datagram channel, the QUIC connection and the request stream (HTTP/3), the
/// connection channel (HTTP/1). Before this, a finished HTTP/3 request closed only the stream: the per-request UDP socket
/// and the connection stayed open until the event loop group was shut down.
///
/// Observation, with no production hook: the client's event loop group is a subclass that records every channel
/// registered with it (the datagram channel of each HTTP/3 request, the socket channel of each HTTP/1 request), and the
/// scripted server records every QUIC connection it accepts. A request is finished when its promise settles, so the
/// recorded client channels must then all be closed (within [#CLOSE_MS], closing is asynchronous on the event loop) and,
/// for HTTP/3, the server must see its connections end (the client's `CONNECTION_CLOSE`) well before the client's 5 s
/// QUIC idle timeout could end them.
class NettyHttpOperationsChannelCloseTest {
    private static final int REQUESTS = 5;
    private static final long IDLE_MS = 1000;
    private static final long CLOSE_MS = 2500;
    private static final long SETTLE_MS = 15_000;

    /// Records every channel registered through it: the observation point for "opened by the client".
    private static final class RecordingGroup extends MultiThreadIoEventLoopGroup {
        private final List<Channel> registered = new CopyOnWriteArrayList<>();

        RecordingGroup() {
            super(2, NioIoHandler.newFactory());
        }

        @Override
        public ChannelFuture register(Channel channel) {
            registered.add(channel);
            return super.register(channel);
        }

        @Override
        public ChannelFuture register(ChannelPromise promise) {
            registered.add(promise.channel());
            return super.register(promise);
        }

        List<Channel> datagramChannels() {
            return registered.stream().filter(NioDatagramChannel.class::isInstance).distinct().toList();
        }

        List<Channel> all() {
            return registered.stream().distinct().toList();
        }
    }

    private final RecordingGroup clientGroup = new RecordingGroup();
    private final MultiThreadIoEventLoopGroup serverGroup = new MultiThreadIoEventLoopGroup(2, NioIoHandler.newFactory());
    private final List<QuicChannel> serverConnections = new CopyOnWriteArrayList<>();
    private final ConcurrentHashMap<String, Boolean> silent = new ConcurrentHashMap<>();
    private HttpServer http1;
    private int port;
    private NettyHttpOperations client;

    @AfterEach
    void stop() {
        if (http1 != null) {
            http1.stop(0);
        }

        clientGroup.shutdownGracefully(0, 1, TimeUnit.SECONDS).syncUninterruptibly();
        serverGroup.shutdownGracefully(0, 1, TimeUnit.SECONDS).syncUninterruptibly();
    }

    /// Success: the answer is complete (headers, body, FIN); afterwards no client datagram channel stays open and the
    /// server sees every connection end without waiting for an idle timeout.
    @Test
    void http3Success_closesEveryChannel() throws Exception {
        startServer(false);
        client = http3Client(timeSpan(IDLE_MS).millis());

        var results = sendAll(REQUESTS);

        assertThat(results).allSatisfy(result -> assertThat(result.isSuccess()).as("answered").isTrue());
        assertThat(clientGroup.datagramChannels()).as("control: the client opened a datagram channel per request")
                                                  .hasSize(REQUESTS);
        assertClientChannelsClosed();
        assertServerConnectionsEnded();
    }

    /// Failure at connect: nothing answers on the target port, the connect fails; the datagram channel bound for it
    /// is closed all the same.
    @Test
    void http3ConnectFailure_closesTheDatagramChannel() throws Exception {
        port = unusedUdpPort();
        client = http3Client(timeSpan(IDLE_MS).millis());

        var results = sendAll(2);

        assertThat(results).allSatisfy(result -> assertThat(result.isFailure()).as("refused or unreachable").isTrue());
        assertThat(clientGroup.datagramChannels()).as("control: the client opened a datagram channel per request")
                                                  .hasSize(2);
        assertClientChannelsClosed();
    }

    /// Idle: the server answers headers and never ends the stream; the idle guard fails the request and the datagram
    /// channel is closed with it (the stream and connection were already closed by the guard).
    @Test
    void http3IdleExpiry_closesEveryChannel() throws Exception {
        startServer(true);
        client = http3Client(timeSpan(IDLE_MS).millis());

        var results = sendAll(REQUESTS);

        assertThat(results).allSatisfy(result -> assertThat(result.isFailure()).as("idle expiry").isTrue());
        assertClientChannelsClosed();
        assertServerConnectionsEnded();
    }

    /// HTTP/1 control: the connection channel of a finished request is closed.
    @Test
    void http1Success_closesTheConnectionChannel() throws Exception {
        http1 = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        http1.createContext("/", exchange -> {
            var body = "ok".getBytes();
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        http1.start();
        port = http1.getAddress().getPort();
        client = NettyHttpOperations.nettyHttpOperations(clientGroup);

        var done = new CompletableFuture<Result<HttpResult<String>>>();
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/")).GET().build();

        client.send(request, BodyHandlers.ofString()).onResult(done::complete);

        assertThat(done.get(SETTLE_MS, TimeUnit.MILLISECONDS).isSuccess()).isTrue();
        assertThat(clientGroup.all()).as("control: the client opened a channel").isNotEmpty();
        assertClientChannelsClosed();
    }

    // --- harness ---
    private NettyHttpOperations http3Client(org.pragmatica.lang.io.TimeSpan idle) throws Exception {
        var ssl = QuicSslContextBuilder.forClient()
                                       .trustManager(InsecureTrustManagerFactory.INSTANCE)
                                       .applicationProtocols(Http3.supportedApplicationProtocols())
                                       .build();

        return NettyHttpOperations.nettyHttpOperations(ssl, clientGroup, idle);
    }

    private List<Result<HttpResult<String>>> sendAll(int count) {
        var futures = IntStream.range(0, count).mapToObj(_ -> send()).toList();

        return futures.stream().map(CompletableFuture::join).toList();
    }

    private CompletableFuture<Result<HttpResult<String>>> send() {
        var done = new CompletableFuture<Result<HttpResult<String>>>();
        var request = HttpRequest.newBuilder(URI.create("https://127.0.0.1:" + port + "/")).GET().build();

        client.send(request, BodyHandlers.ofString()).onResult(done::complete);

        return done.orTimeout(SETTLE_MS, TimeUnit.MILLISECONDS);
    }

    private void assertClientChannelsClosed() {
        var report = PollUntil.pollUntil(() -> clientGroup.all().stream().filter(Channel::isOpen).count(),
                                         open -> open == 0,
                                         Duration.ofMillis(CLOSE_MS));

        assertThat(report.finalValue()).as("client channels still open after every request settled").isZero();
    }

    private void assertServerConnectionsEnded() {
        var report = PollUntil.pollUntil(() -> serverConnections.stream().filter(Channel::isActive).count(),
                                         open -> open == 0,
                                         Duration.ofMillis(CLOSE_MS));

        assertThat(serverConnections).as("control: the server accepted the connections").isNotEmpty();
        assertThat(report.finalValue()).as("server connections still active: the client never closed its end").isZero();
    }

    private static int unusedUdpPort() throws Exception {
        try (var socket = new DatagramSocket(0, InetAddress.getLoopbackAddress())) {
            return socket.getLocalPort();
        }
    }

    private void startServer(boolean neverFinish) throws Exception {
        var ssl = QuicSslContextFactory.createSelfSignedServer(Http3.supportedApplicationProtocols()).unwrap();
        var codec = Http3.newQuicServerCodecBuilder()
                         .sslContext(ssl)
                         .maxIdleTimeout(30, TimeUnit.SECONDS)
                         .initialMaxData(10_000_000)
                         .initialMaxStreamDataBidirectionalLocal(1_000_000)
                         .initialMaxStreamDataBidirectionalRemote(1_000_000)
                         .initialMaxStreamsBidirectional(100)
                         .tokenHandler(InsecureQuicTokenHandler.INSTANCE)
                         .handler(new ConnectionInitializer(neverFinish))
                         .build();
        var udp = new Bootstrap().group(serverGroup)
                                 .channel(NioDatagramChannel.class)
                                 .handler(codec)
                                 .bind(new InetSocketAddress("127.0.0.1", 0))
                                 .sync()
                                 .channel();

        port = ((InetSocketAddress) udp.localAddress()).getPort();
    }

    private final class ConnectionInitializer extends ChannelInitializer<QuicChannel> {
        private final boolean neverFinish;

        ConnectionInitializer(boolean neverFinish) {
            this.neverFinish = neverFinish;
        }

        @Override
        protected void initChannel(QuicChannel ch) {
            serverConnections.add(ch);
            ch.pipeline().addLast(new Http3ServerConnectionHandler(new StreamInitializer(neverFinish)));
        }
    }

    private static final class StreamInitializer extends ChannelInitializer<QuicStreamChannel> {
        private final boolean neverFinish;

        StreamInitializer(boolean neverFinish) {
            this.neverFinish = neverFinish;
        }

        @Override
        protected void initChannel(QuicStreamChannel ch) {
            ch.pipeline().addLast(new Answer(neverFinish));
        }
    }

    /// Answers the request's HEADERS frame with 200, one DATA frame, and a FIN unless told never to finish.
    private static final class Answer extends Http3RequestStreamInboundHandler {
        private final boolean neverFinish;

        Answer(boolean neverFinish) {
            this.neverFinish = neverFinish;
        }

        @Override
        protected void channelRead(ChannelHandlerContext ctx, Http3HeadersFrame frame) {
            var headers = new DefaultHttp3Headers();

            headers.status("200");
            ctx.write(new DefaultHttp3HeadersFrame(headers));

            var written = ctx.writeAndFlush(new DefaultHttp3DataFrame(Unpooled.wrappedBuffer(new byte[1024])));

            if (!neverFinish) {
                written.addListener(_ -> ((QuicStreamChannel) ctx.channel()).shutdownOutput());
            }
        }

        @Override
        protected void channelRead(ChannelHandlerContext ctx, Http3DataFrame frame) {
            ReferenceCountUtil.release(frame);
        }

        @Override
        protected void channelInputClosed(ChannelHandlerContext ctx) {}

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            ctx.close();
        }
    }
}
