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
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.Unpooled;
import io.netty.buffer.UnpooledByteBufAllocator;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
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
import io.netty.util.concurrent.Future;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Result;
import org.pragmatica.net.tcp.QuicSslContextFactory;
import org.pragmatica.testing.PollUntil;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// #2022 (ruling C-2022-2): the HTTP/3 client's response stream is bounded by an IDLE guard, the time between received
/// frames re-armed on every frame, not a total deadline. Before the guard a response whose `FIN` never arrives (or is
/// lost) holds the request, and every buffered `bodyData`, until the QUIC connection idles out (hardcoded 5 s) and then
/// releases nothing, or forever when the peer keeps the connection alive.
///
/// The server is a scripted Netty HTTP/3 server: it answers the first request with a status, an optional
/// `content-length`, DATA frames at a chosen pace, and a chosen ending ([Ending]). A lost `FIN` is simulated by
/// withholding it: the client sees the same thing (every DATA frame, no end), and the real loss (a FIN-only frame lost
/// together with data, which quiche never retransmits) happens only 1 run in ~190 under load, see the tripwire in
/// `Http3FinLossTest`.
///
/// The idle bound is [#IDLE_MS], set through the stream-idle factory parameter, and is below the client's 5 s QUIC
/// connection idle: the guard, not the transport, must end the exchange. The buffer check is the unpooled heap counter
/// (the body buffer is `Unpooled.buffer`), as in the server's `Http3BodyBufferReleaseTest`: it returns to its baseline
/// within [#SLACK] only if the buffered body was released; a held buffer keeps the counter up for good.
class NettyHttpOperationsStreamIdleTest {
    private static final long IDLE_MS = 1000;
    private static final long MARGIN_MS = 2500;
    private static final int BODY = 512 * 1024;
    private static final int SMALL_BODY = 32 * 1024;
    private static final int CHUNK = 16 * 1024;
    private static final long SLACK = 128 * 1024;
    private static final long FIN_DELAY_MS = 500;
    private static final long PROBE_DELAY_MS = IDLE_MS + 500;
    private static final String OK = "200";

    /// How the server ends its answer after the last DATA frame.
    private enum Ending {
        /// Nothing: the stream stays open and silent (no FIN, ever).
        SILENT,
        /// `FIN` (shutdownOutput) after the last frame: a complete answer.
        FIN,
        /// `FIN` [#FIN_DELAY_MS] after the last frame: a complete answer whose body sits buffered, the stream still open,
        /// for long enough for a poller to see it.
        LATE_FIN,
        /// Silent like [#SILENT], but one tiny DATA frame is written past the idle bound: the write fails if the client
        /// stopped the stream (STOP_SENDING), and a failed write is the only way a QUIC server learns of it.
        PROBED,
        /// 300 ms after the last frame the whole QUIC connection is closed (connection lost mid-answer).
        CLOSE_CONNECTION
    }

    /// The server's answer: `declaredLength` below zero means no `content-length`; `gapMs` is the pause between DATA frames.
    private record Script(String status, int declaredLength, int bodyBytes, int frameBytes, long gapMs, Ending ending) {}

    private final MultiThreadIoEventLoopGroup group = new MultiThreadIoEventLoopGroup(2, NioIoHandler.newFactory());
    private final CountDownLatch served = new CountDownLatch(1);
    private final CountDownLatch streamEnded = new CountDownLatch(1);
    private int port;
    private NettyHttpOperations client;

    @AfterEach
    void stop() {
        group.shutdownGracefully(0, 1, TimeUnit.SECONDS).syncUninterruptibly();
    }

    /// (a) Headers and DATA, no FIN, no content-length: the request fails within the idle bound with the NAMED timeout.
    @Test
    void noFin_failsWithNamedTimeout() throws Exception {
        startServer(new Script(OK, -1, SMALL_BODY, CHUNK, 0, Ending.SILENT));
        client = clientWithIdle();

        var done = send();

        assertServed();
        assertSettlesWithinBound(done);

        var result = done.join();

        assertThat(result.isFailure()).as("the request failed (a timeout, not a response)").isTrue();
        assertThat(failureOf(result)).as("the failure is the named timeout cause").isInstanceOf(HttpClientError.Timeout.class);
    }

    /// (a) The buffered body is released when the guard expires: the heap counter returns to its baseline.
    @Test
    void noFin_releasesTheBufferedBody() throws Exception {
        startServer(new Script(OK, -1, BODY, CHUNK, 0, Ending.SILENT));
        client = clientWithIdle();

        var before = usedHeap();
        var done = send();

        assertThat(awaitHeld(before, BODY, 3000)).as("control: the counter sees the buffered body").isTrue();
        settledWithin(done, IDLE_MS + MARGIN_MS);
        assertThat(awaitReleased(before, 1000)).as("bodyData released at the idle expiry (heap counter back within SLACK of baseline); no FIN ever arrives")
                                               .isLessThan(SLACK);
    }

    /// (a) The stream is closed on the wire when the guard expires (STOP_SENDING): the server's write past the bound fails,
    /// within the bound plus margin. Closing the stream channel alone sends nothing while the server's FIN is missing.
    @Test
    void noFin_closesTheStream() throws Exception {
        startServer(new Script(OK, -1, SMALL_BODY, CHUNK, 0, Ending.PROBED));
        client = clientWithIdle();
        send();
        assertServed();

        assertThat(streamEnded.await(IDLE_MS + MARGIN_MS, TimeUnit.MILLISECONDS)).as("the server's write past the idle bound failed (the client stopped the stream); no FIN ever arrives")
                                                                                 .isTrue();
    }

    /// (c) Every declared byte arrived, the FIN did not: the same bound applies (completion is not by content-length).
    @Test
    void declaredBodyCompleteButNoFin_failsWithNamedTimeout() throws Exception {
        startServer(new Script(OK, SMALL_BODY, SMALL_BODY, CHUNK, 0, Ending.SILENT));
        client = clientWithIdle();

        var done = send();

        assertServed();
        assertSettlesWithinBound(done);

        var result = done.join();

        assertThat(result.isFailure()).as("the request failed (a timeout, not a response)").isTrue();
        assertThat(failureOf(result)).as("the failure is the named timeout cause").isInstanceOf(HttpClientError.Timeout.class);
    }

    /// (b) The control for idle-vs-total: a slow but steady server (a frame every 400 ms, under the 1 s bound; 3.6 s and
    /// more in total, over it) is NOT timed out and the whole body arrives.
    @Test
    void slowButSteadyServer_isNotTimedOut_andReturnsTheFullBody() throws Exception {
        var frames = 10;
        var frameBytes = 1024;

        startServer(new Script(OK, -1, frames * frameBytes, frameBytes, 400, Ending.FIN));
        client = clientWithIdle();

        var started = System.nanoTime();
        var done = send();

        assertThat(settledWithin(done, 15_000)).as("the request settles").isTrue();

        var elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        var result = done.join();

        assertThat(elapsedMs).as("premise: the total time is over the idle bound").isGreaterThan(IDLE_MS);
        assertThat(result.isSuccess()).as("not timed out: " + describe(result)).isTrue();
        result.onSuccess(answer -> assertThat(answer.statusCode()).isEqualTo(200));
        result.onSuccess(answer -> assertThat(answer.body()).hasSize(frames * frameBytes));
    }

    /// (d) The connection is lost mid-body: the buffered body is released (no guard involved: the default client).
    @Test
    void connectionLostMidBody_releasesTheBufferedBody() throws Exception {
        startServer(new Script(OK, -1, BODY, CHUNK, 0, Ending.CLOSE_CONNECTION));
        client = defaultClient();

        var before = usedHeap();
        var done = send();

        assertThat(awaitHeld(before, BODY / 2, 3000)).as("control: the counter sees the buffered body").isTrue();
        settledWithin(done, 3000);
        assertThat(awaitReleased(before, 1500)).as("bodyData released when the connection is lost mid-body (heap counter back within SLACK of baseline)")
                                               .isLessThan(SLACK);
    }

    /// (d) The connection is lost mid-body: the request does not hang, it fails.
    @Test
    void connectionLostMidBody_failsTheRequest() throws Exception {
        startServer(new Script(OK, -1, BODY, CHUNK, 0, Ending.CLOSE_CONNECTION));
        client = defaultClient();

        var done = send();

        assertThat(settledWithin(done, 3000)).as("the request settles when the connection is lost mid-body (no hang)").isTrue();
        assertThat(done.join().isFailure()).as("the request failed").isTrue();
    }

    /// (d) exceptionCaught path: a response whose status cannot be parsed fails in the handler AFTER the FIN, before the
    /// body is extracted; the buffered body must still be released.
    @Test
    void failureInCompletion_releasesTheBufferedBody() throws Exception {
        startServer(new Script("abc", -1, BODY, CHUNK, 0, Ending.LATE_FIN));
        client = defaultClient();

        var before = usedHeap();
        var done = send();

        assertThat(awaitHeld(before, BODY, 3000)).as("control: the counter sees the buffered body").isTrue();
        settledWithin(done, 3000);
        assertThat(awaitReleased(before, 1500)).as("bodyData released when completion fails in the handler (heap counter back within SLACK of baseline)")
                                               .isLessThan(SLACK);
    }

    // --- harness ---
    private NettyHttpOperations clientWithIdle() throws Exception {
        return NettyHttpOperations.nettyHttpOperations(clientSsl(), group, timeSpan(IDLE_MS).millis());
    }

    private NettyHttpOperations defaultClient() throws Exception {
        return NettyHttpOperations.nettyHttpOperations(clientSsl(), group);
    }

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

    private void assertServed() throws Exception {
        assertThat(served.await(5, TimeUnit.SECONDS)).as("the server sent its answer").isTrue();
    }

    /// Measured from the moment the server finished writing (the last frame the client can receive).
    private static void assertSettlesWithinBound(CompletableFuture<?> done) throws Exception {
        assertThat(settledWithin(done, IDLE_MS + MARGIN_MS)).as("the request settles within the idle bound ("
                                                                + IDLE_MS + " ms + " + MARGIN_MS
                                                                + " ms margin) of the last frame; no FIN ever arrives (the QUIC connection idle is 5 s)")
                                                            .isTrue();
    }

    private static boolean settledWithin(CompletableFuture<?> done, long millis) throws Exception {
        try {
            done.get(millis, TimeUnit.MILLISECONDS);

            return true;
        } catch (TimeoutException e) {
            return false;
        }
    }

    private static Cause failureOf(Result<HttpResult<String>> result) {
        var cause = new AtomicReference<Cause>();

        result.onFailure(cause::set);

        return cause.get();
    }

    private static String describe(Result<HttpResult<String>> result) {
        return failureOf(result) == null
               ? "success"
               : failureOf(result).message();
    }

    private static long usedHeap() {
        return UnpooledByteBufAllocator.DEFAULT.metric().usedHeapMemory();
    }

    /// True once the counter is at least `bytes` above `before`: the client holds the body it received.
    private static boolean awaitHeld(long before, long bytes, long millis) {
        return PollUntil.pollUntil(() -> usedHeap() - before, excess -> excess >= bytes, Duration.ofMillis(millis))
                        .met();
    }

    /// The counter's excess over `before` once it is below [#SLACK] or `millis` have passed.
    private static long awaitReleased(long before, long millis) {
        return PollUntil.pollUntil(() -> usedHeap() - before, excess -> excess < SLACK, Duration.ofMillis(millis))
                        .finalValue();
    }

    private void startServer(Script script) throws Exception {
        var ssl = QuicSslContextFactory.createSelfSignedServer(Http3.supportedApplicationProtocols()).unwrap();
        var codec = Http3.newQuicServerCodecBuilder()
                         .sslContext(ssl)
                         .maxIdleTimeout(30, TimeUnit.SECONDS)
                         .initialMaxData(10_000_000)
                         .initialMaxStreamDataBidirectionalLocal(1_000_000)
                         .initialMaxStreamDataBidirectionalRemote(1_000_000)
                         .initialMaxStreamsBidirectional(100)
                         .tokenHandler(InsecureQuicTokenHandler.INSTANCE)
                         .handler(new ConnectionInitializer(script))
                         .build();
        var udp = new Bootstrap().group(group)
                                 .channel(NioDatagramChannel.class)
                                 .handler(codec)
                                 .bind(new InetSocketAddress("127.0.0.1", 0))
                                 .sync()
                                 .channel();

        port = ((InetSocketAddress) udp.localAddress()).getPort();
    }

    private final class ConnectionInitializer extends ChannelInitializer<QuicChannel> {
        private final Script script;

        ConnectionInitializer(Script script) {
            this.script = script;
        }

        @Override
        protected void initChannel(QuicChannel ch) {
            ch.pipeline().addLast(new Http3ServerConnectionHandler(new StreamInitializer(script)));
        }
    }

    private final class StreamInitializer extends ChannelInitializer<QuicStreamChannel> {
        private final Script script;

        StreamInitializer(Script script) {
            this.script = script;
        }

        @Override
        protected void initChannel(QuicStreamChannel ch) {
            ch.pipeline().addLast(new Watcher()).addLast(new ScriptedStream(script));
        }
    }

    /// Ahead of the HTTP/3 handler: records that the peer ended the stream (an error from its RESET_STREAM, or the channel
    /// going inactive) and passes everything on. A STOP_SENDING is not seen here: Netty QUIC fires no event for it, it
    /// fails the server's next write ([ScriptedStream#probeLater]).
    private final class Watcher extends ChannelInboundHandlerAdapter {
        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) throws Exception {
            streamEnded.countDown();
            super.exceptionCaught(ctx, cause);
        }

        @Override
        public void channelInactive(ChannelHandlerContext ctx) throws Exception {
            streamEnded.countDown();
            super.channelInactive(ctx);
        }
    }

    /// Answers the request's HEADERS frame with the script; never ends the stream unless the script says so.
    private final class ScriptedStream extends Http3RequestStreamInboundHandler {
        private final Script script;
        private boolean answered;

        ScriptedStream(Script script) {
            this.script = script;
        }

        @Override
        protected void channelRead(ChannelHandlerContext ctx, Http3HeadersFrame frame) {
            if (answered) {
                return;
            }

            answered = true;

            var headers = new DefaultHttp3Headers();

            headers.status(script.status());

            if (script.declaredLength() >= 0) {
                headers.add("content-length", String.valueOf(script.declaredLength()));
            }

            ctx.write(new DefaultHttp3HeadersFrame(headers));
            sendNext(ctx, script.bodyBytes());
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

        private void sendNext(ChannelHandlerContext ctx, int remaining) {
            if (remaining <= 0) {
                finish(ctx);

                return;
            }

            var size = Math.min(remaining, script.frameBytes());
            var frame = new DefaultHttp3DataFrame(Unpooled.wrappedBuffer(new byte[size]));

            ctx.writeAndFlush(frame).addListener(_ -> afterFrame(ctx, remaining - size));
        }

        private void afterFrame(ChannelHandlerContext ctx, int remaining) {
            if (script.gapMs() > 0 && remaining > 0) {
                ctx.executor().schedule(() -> sendNext(ctx, remaining), script.gapMs(), TimeUnit.MILLISECONDS);
            } else {
                sendNext(ctx, remaining);
            }
        }

        private void finish(ChannelHandlerContext ctx) {
            served.countDown();

            switch (script.ending()) {
                case SILENT -> {}
                case FIN -> ((QuicStreamChannel) ctx.channel()).shutdownOutput();
                case LATE_FIN -> finLater(ctx.channel());
                case PROBED -> probeLater(ctx.channel());
                case CLOSE_CONNECTION -> closeConnectionLater(ctx.channel());
            }
        }

        private void finLater(Channel stream) {
            stream.eventLoop().schedule(() -> ((QuicStreamChannel) stream).shutdownOutput(), FIN_DELAY_MS, TimeUnit.MILLISECONDS);
        }

        private void probeLater(Channel stream) {
            stream.eventLoop().schedule(() -> countDownIfFailed(stream.writeAndFlush(new DefaultHttp3DataFrame(Unpooled.wrappedBuffer(new byte[1])))),
                                        PROBE_DELAY_MS,
                                        TimeUnit.MILLISECONDS);
        }

        private void countDownIfFailed(ChannelFuture write) {
            write.addListener(this::countDownOnFailure);
        }

        private void countDownOnFailure(Future<?> done) {
            if (!done.isSuccess()) {
                streamEnded.countDown();
            }
        }

        private void closeConnectionLater(Channel stream) {
            stream.eventLoop().schedule(() -> stream.parent().close(), 300, TimeUnit.MILLISECONDS);
        }
    }
}
