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

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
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

import static org.assertj.core.api.Assertions.assertThat;

/// #2022 (same file, same "the request never settles / the answer is wrong" class as the idle guard): two defects of
/// the HTTP/3 client's response stream found while enumerating its receive side.
///
/// L7: a failed stream creation was only logged, the request promise stayed pending for ever. The failure is provoked
/// for real: the server grants no bidirectional streams, so the client's `newRequestStream` is refused by quiche.
///
/// L8: a HEADERS frame after the body (response trailers) replaced the stored response headers; the answer must keep
/// the headers of the response, not the trailers.
class NettyHttpOperationsResponseStreamTest {
    private static final String TRAILER = "x-trailer";
    private static final String HEADER = "x-answer";

    private final MultiThreadIoEventLoopGroup group = new MultiThreadIoEventLoopGroup(2, NioIoHandler.newFactory());
    private int port;
    private NettyHttpOperations client;

    @AfterEach
    void stop() {
        group.shutdownGracefully(0, 1, TimeUnit.SECONDS).syncUninterruptibly();
    }

    /// L7: the server allows no bidirectional stream, so the client cannot open its request stream: the request fails
    /// instead of hanging.
    @Test
    void streamCreationFailure_failsTheRequest() throws Exception {
        startServer(0);
        client = NettyHttpOperations.nettyHttpOperations(clientSsl(), group);

        var done = send();

        assertThat(settledWithin(done, 3000)).as("the request settles when the request stream cannot be created (no hang)")
                                             .isTrue();
        assertThat(done.join().isFailure()).as("the request failed").isTrue();
    }

    /// L8: response HEADERS, DATA, then a trailers HEADERS frame and FIN: status, headers and body are those of the
    /// response, the trailers do not replace the headers.
    @Test
    void trailersAfterTheBody_doNotReplaceTheResponseHeaders() throws Exception {
        startServer(100);
        client = NettyHttpOperations.nettyHttpOperations(clientSsl(), group);

        var done = send();

        assertThat(settledWithin(done, 5000)).as("the request settles").isTrue();

        var result = done.join();

        assertThat(result.isSuccess()).as("the request succeeded").isTrue();
        result.onSuccess(answer -> assertThat(answer.statusCode()).isEqualTo(200));
        result.onSuccess(answer -> assertThat(answer.body()).isEqualTo("hello"));
        result.onSuccess(answer -> assertThat(answer.headers().firstValue(HEADER)).as("the response header survives the trailers")
                                                                              .hasValue("yes"));
        result.onSuccess(answer -> assertThat(answer.headers().firstValue(TRAILER)).as("the trailer is not a response header")
                                                                               .isEmpty());
    }

    // --- harness ---
    private static QuicSslContext clientSsl() throws Exception {
        return QuicSslContextBuilder.forClient()
                                    .trustManager(InsecureTrustManagerFactory.INSTANCE)
                                    .applicationProtocols(Http3.supportedApplicationProtocols())
                                    .build();
    }

    private CompletableFuture<Result<HttpResult<String>>> send() {
        var done = new CompletableFuture<Result<HttpResult<String>>>();
        var request = HttpRequest.newBuilder(URI.create("https://127.0.0.1:" + port + "/")).GET().build();

        client.send(request, BodyHandlers.ofString()).onResult(done::complete);

        return done;
    }

    private static boolean settledWithin(CompletableFuture<?> done, long millis) throws Exception {
        try {
            done.get(millis, TimeUnit.MILLISECONDS);

            return true;
        } catch (TimeoutException e) {
            return false;
        }
    }

    private void startServer(int bidirectionalStreams) throws Exception {
        var ssl = QuicSslContextFactory.createSelfSignedServer(Http3.supportedApplicationProtocols()).unwrap();
        var codec = Http3.newQuicServerCodecBuilder()
                         .sslContext(ssl)
                         .maxIdleTimeout(30, TimeUnit.SECONDS)
                         .initialMaxData(10_000_000)
                         .initialMaxStreamDataBidirectionalLocal(1_000_000)
                         .initialMaxStreamDataBidirectionalRemote(1_000_000)
                         .initialMaxStreamsBidirectional(bidirectionalStreams)
                         .tokenHandler(InsecureQuicTokenHandler.INSTANCE)
                         .handler(new ConnectionInitializer())
                         .build();
        var udp = new Bootstrap().group(group)
                                 .channel(NioDatagramChannel.class)
                                 .handler(codec)
                                 .bind(new InetSocketAddress("127.0.0.1", 0))
                                 .sync()
                                 .channel();

        port = ((InetSocketAddress) udp.localAddress()).getPort();
    }

    private static final class ConnectionInitializer extends ChannelInitializer<QuicChannel> {
        @Override
        protected void initChannel(QuicChannel ch) {
            ch.pipeline().addLast(new Http3ServerConnectionHandler(new StreamInitializer()));
        }
    }

    private static final class StreamInitializer extends ChannelInitializer<QuicStreamChannel> {
        @Override
        protected void initChannel(QuicStreamChannel ch) {
            ch.pipeline().addLast(new TrailersAnswer());
        }
    }

    /// Answers the request with HEADERS (200, [#HEADER]), DATA "hello", a trailers HEADERS frame ([#TRAILER]) and FIN.
    private static final class TrailersAnswer extends Http3RequestStreamInboundHandler {
        @Override
        protected void channelRead(ChannelHandlerContext ctx, Http3HeadersFrame frame) {
            var headers = new DefaultHttp3Headers();
            var trailers = new DefaultHttp3Headers();

            headers.status("200");
            headers.add(HEADER, "yes");
            trailers.add(TRAILER, "t");

            ctx.write(new DefaultHttp3HeadersFrame(headers));
            ctx.write(new DefaultHttp3DataFrame(Unpooled.copiedBuffer("hello", StandardCharsets.UTF_8)));
            ctx.writeAndFlush(new DefaultHttp3HeadersFrame(trailers));
            ((QuicStreamChannel) ctx.channel()).shutdownOutput();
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
