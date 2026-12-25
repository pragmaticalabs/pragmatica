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
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse.BodyHandler;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.AsyncCloseable;
import org.pragmatica.lang.io.TimeSpan;

import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioDatagramChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpClientCodec;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http3.DefaultHttp3DataFrame;
import io.netty.handler.codec.http3.DefaultHttp3Headers;
import io.netty.handler.codec.http3.DefaultHttp3HeadersFrame;
import io.netty.handler.codec.http3.Http3;
import io.netty.handler.codec.http3.Http3ClientConnectionHandler;
import io.netty.handler.codec.http3.Http3DataFrame;
import io.netty.handler.codec.http3.Http3HeadersFrame;
import io.netty.handler.codec.http3.Http3RequestStreamInboundHandler;
import io.netty.handler.codec.quic.QuicChannel;
import io.netty.handler.codec.quic.QuicSslContext;
import io.netty.handler.codec.quic.QuicStreamChannel;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.concurrent.ScheduledFuture;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.pragmatica.http.HttpClientError.ConnectionFailed.connectionFailed;
import static org.pragmatica.http.HttpClientError.InvalidResponse.invalidResponse;
import static org.pragmatica.http.HttpClientError.Timeout.timeout;
import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.option;
import static org.pragmatica.lang.Option.some;
import static org.pragmatica.lang.Unit.unit;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;


/// Netty-based HTTP client supporting HTTP/1.1 (TCP) and HTTP/3 (QUIC).
///
/// Creates a new connection per request. Connection pooling is not yet implemented.
/// Implements [AsyncCloseable] for event loop shutdown.
public final class NettyHttpOperations implements HttpOperations, AsyncCloseable {
    private static final Logger log = LoggerFactory.getLogger(NettyHttpOperations.class);
    private static final int MAX_CONTENT_LENGTH = 10 * 1024 * 1024;
    private static final int DEFAULT_HTTP_PORT = 80;
    private static final int DEFAULT_HTTPS_PORT = 443;
    /// Parity with the server's default `readTimeout`.
    private static final TimeSpan DEFAULT_STREAM_IDLE_TIMEOUT = timeSpan(60).seconds();
    /// #4645: the owned loop ends with no quiet period and within this bound.
    private static final long SHUTDOWN_TIMEOUT_MS = 5_000L;

    private final EventLoopGroup eventLoopGroup;
    private final Option<QuicSslContext> quicSslContext;
    private final boolean ownsEventLoop;
    private final TimeSpan streamIdleTimeout;

    private NettyHttpOperations(EventLoopGroup eventLoopGroup,
                                Option<QuicSslContext> quicSslContext,
                                boolean ownsEventLoop,
                                TimeSpan streamIdleTimeout) {
        this.eventLoopGroup = eventLoopGroup;
        this.quicSslContext = quicSslContext;
        this.ownsEventLoop = ownsEventLoop;
        this.streamIdleTimeout = streamIdleTimeout;
    }

    /// Creates NettyHttpOperations for HTTP/1.1 only (TCP) with its own event loop.
    ///
    /// @return NettyHttpOperations instance
    public static NettyHttpOperations nettyHttpOperations() {
        return new NettyHttpOperations(defaultEventLoop(), none(), true, DEFAULT_STREAM_IDLE_TIMEOUT);
    }

    /// Creates NettyHttpOperations with HTTP/3 QUIC support.
    ///
    /// @param quicSslContext QUIC SSL context for HTTP/3 connections
    ///
    /// @return NettyHttpOperations instance with HTTP/3 capability
    public static NettyHttpOperations nettyHttpOperations(QuicSslContext quicSslContext) {
        return new NettyHttpOperations(defaultEventLoop(), option(quicSslContext), true, DEFAULT_STREAM_IDLE_TIMEOUT);
    }

    /// Creates NettyHttpOperations with a shared event loop (HTTP/1.1 only).
    ///
    /// @param eventLoop Shared event loop group
    ///
    /// @return NettyHttpOperations instance using the shared event loop
    public static NettyHttpOperations nettyHttpOperations(EventLoopGroup eventLoop) {
        return new NettyHttpOperations(eventLoop, none(), false, DEFAULT_STREAM_IDLE_TIMEOUT);
    }

    /// Creates NettyHttpOperations with HTTP/3 QUIC support and shared event loop.
    ///
    /// @param quicSslContext QUIC SSL context for HTTP/3 connections
    /// @param eventLoop Shared event loop group
    ///
    /// @return NettyHttpOperations instance with HTTP/3 and shared event loop
    public static NettyHttpOperations nettyHttpOperations(QuicSslContext quicSslContext, EventLoopGroup eventLoop) {
        return nettyHttpOperations(quicSslContext, eventLoop, DEFAULT_STREAM_IDLE_TIMEOUT);
    }

    /// Creates NettyHttpOperations with HTTP/3 QUIC support, a shared event loop and a per-stream idle timeout (#2022).
    ///
    /// The bound is an IDLE guard, not a total deadline: it is re-armed on every received frame (headers or DATA) of
    /// the response stream. When it expires the request fails with [HttpClientError.Timeout], the stream is closed and
    /// the buffered body is released. A response that is slow but keeps sending frames is never timed out. The other
    /// factories use 60 s, the server's default `readTimeout`. A zero or negative value disables the guard.
    ///
    /// Note the QUIC connection has its own, fixed 5 s idle timeout: a bound above 5 s is reached only while the peer
    /// keeps the connection alive.
    ///
    /// @param quicSslContext QUIC SSL context for HTTP/3 connections
    /// @param eventLoop Shared event loop group
    /// @param streamIdleTimeout Longest time between two received frames of one response stream
    ///
    /// @return NettyHttpOperations instance with HTTP/3, shared event loop and stream idle guard
    public static NettyHttpOperations nettyHttpOperations(QuicSslContext quicSslContext,
                                                          EventLoopGroup eventLoop,
                                                          TimeSpan streamIdleTimeout) {
        return new NettyHttpOperations(eventLoop, option(quicSslContext), false, streamIdleTimeout);
    }

    @Override
    public <T> Promise<HttpResult<T>> send(HttpRequest request, BodyHandler<T> handler) {
        var uri = request.uri();
        var scheme = option(uri.getScheme()).or("http");

        if ("https".equalsIgnoreCase(scheme) && quicSslContext.isPresent()) {
            return sendHttp3(request, handler, uri);
        }

        return sendHttp1(request, handler, uri);
    }

    @Override
    public Promise<Unit> close() {
        if (!ownsEventLoop) {
            return Promise.success(unit());
        }

        return Promise.<Unit> promise(promise -> eventLoopGroup.shutdownGracefully(0,
                                                                                   SHUTDOWN_TIMEOUT_MS,
                                                                                   TimeUnit.MILLISECONDS)
                                                               .addListener(_ -> promise.succeed(unit()))).timeout(timeSpan(SHUTDOWN_TIMEOUT_MS + 1_000L).millis());
    }

    // --- HTTP/1.1 ---
    private <T> Promise<HttpResult<T>> sendHttp1(HttpRequest request, BodyHandler<T> handler, URI uri) {
        return Promise.promise(promise -> initiateHttp1Request(request, handler, uri, promise));
    }

    @SuppressWarnings("JBCT-PAT-01")  // Netty bootstrap + channel future callback
    private <T> void initiateHttp1Request(HttpRequest request,
                                          BodyHandler<T> handler,
                                          URI uri,
                                          Promise<HttpResult<T>> promise) {
        var host = uri.getHost();
        var port = resolvePort(uri, DEFAULT_HTTP_PORT);
        var path = resolvePath(uri);
        var bootstrap = new Bootstrap().group(eventLoopGroup)
                                       .channel(NioSocketChannel.class)
                                       .handler(new Http1ChannelInitializer<>(promise, handler));
        var channels = requestChannels(promise);
        var connecting = bootstrap.connect(new InetSocketAddress(host, port));

        channels.register(connecting.channel());
        connecting.addListener(future -> handleHttp1Connect(future, request, host, path, promise));
    }

    @SuppressWarnings("JBCT-PAT-01")  // Netty future callback
    private static <T> void handleHttp1Connect(io.netty.util.concurrent.Future<? super Void> future,
                                               HttpRequest request,
                                               String host,
                                               String path,
                                               Promise<HttpResult<T>> promise) {
        if (!future.isSuccess()) {
            promise.fail(HttpClientError.fromException(future.cause()));

            return;
        }

        var channel = ((io.netty.channel.ChannelFuture) future).channel();

        writeHttp1Request(channel, request, host, path);
    }

    /// #2386: `Host` is set exactly once, after the caller's headers, so a caller-supplied `host` (any case) replaces
    /// the URI's instead of adding a second line, which a server answers 400 (RFC 9112 §3.2).
    private static void writeHttp1Request(Channel channel, HttpRequest request, String host, String path) {
        var method = HttpMethod.valueOf(request.method());
        var nettyRequest = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, method, path, requestBody(request));

        request.headers().map().forEach((name, values) -> values.forEach(v -> nettyRequest.headers()
                                                                                          .add(name, v)));
        nettyRequest.headers().set("Host", hostOf(request, host));
        nettyRequest.headers().set("Content-Length",
                                   nettyRequest.content().readableBytes());
        channel.writeAndFlush(nettyRequest);
    }

    // --- HTTP/3 ---
    private <T> Promise<HttpResult<T>> sendHttp3(HttpRequest request, BodyHandler<T> handler, URI uri) {
        return Promise.promise(promise -> initiateHttp3Request(request, handler, uri, promise));
    }

    @SuppressWarnings("JBCT-PAT-01")  // Netty QUIC bootstrap
    private <T> void initiateHttp3Request(HttpRequest request,
                                          BodyHandler<T> handler,
                                          URI uri,
                                          Promise<HttpResult<T>> promise) {
        var channels = requestChannels(promise);

        quicSslContext.onPresent(ssl -> connectQuic(request, handler, uri, ssl, channels, promise))
                      .onEmpty(() -> promise.fail(HttpClientError.ConnectionFailed.connectionFailed("No QUIC SSL context for HTTP/3")));
    }

    @SuppressWarnings("JBCT-PAT-01")  // Netty QUIC bootstrap chain
    private <T> void connectQuic(HttpRequest request,
                                 BodyHandler<T> handler,
                                 URI uri,
                                 QuicSslContext ssl,
                                 RequestChannels channels,
                                 Promise<HttpResult<T>> promise) {
        var host = uri.getHost();
        var port = resolvePort(uri, DEFAULT_HTTPS_PORT);
        var codec = Http3.newQuicClientCodecBuilder()
                         .sslContext(ssl)
                         .maxIdleTimeout(5000, TimeUnit.MILLISECONDS)
                         .initialMaxData(10_000_000)
                         .initialMaxStreamDataBidirectionalLocal(1_000_000)
                         .initialMaxStreamDataBidirectionalRemote(1_000_000)
                         .initialMaxStreamsBidirectional(100)
                         .build();
        var bootstrap = new Bootstrap().group(eventLoopGroup).channel(NioDatagramChannel.class).handler(codec);
        var binding = bootstrap.bind(0);

        channels.register(binding.channel());
        binding.addListener(future -> handleQuicBind(future, request, handler, host, port, channels, promise));
    }

    @SuppressWarnings("JBCT-PAT-01")  // Netty future callback chain
    private <T> void handleQuicBind(io.netty.util.concurrent.Future<? super Void> future,
                                    HttpRequest request,
                                    BodyHandler<T> handler,
                                    String host,
                                    int port,
                                    RequestChannels channels,
                                    Promise<HttpResult<T>> promise) {
        if (!future.isSuccess()) {
            promise.fail(HttpClientError.fromException(future.cause()));

            return;
        }

        var datagramChannel = ((io.netty.channel.ChannelFuture) future).channel();

        connectQuicChannel(datagramChannel, request, handler, host, port, channels, promise);
    }

    @SuppressWarnings("JBCT-PAT-01")  // Netty QUIC channel bootstrap
    private <T> void connectQuicChannel(Channel datagramChannel,
                                        HttpRequest request,
                                        BodyHandler<T> handler,
                                        String host,
                                        int port,
                                        RequestChannels channels,
                                        Promise<HttpResult<T>> promise) {
        QuicChannel.newBootstrap(datagramChannel)
                   .handler(new Http3ClientConnectionHandler())
                   .remoteAddress(new InetSocketAddress(host, port))
                   .connect()
                   .addListener(future -> handleQuicConnect(future, request, handler, channels, promise));
    }

    @SuppressWarnings({"JBCT-PAT-01", "unchecked"})  // Netty future callback
    private <T> void handleQuicConnect(io.netty.util.concurrent.Future<?> future,
                                       HttpRequest request,
                                       BodyHandler<T> handler,
                                       RequestChannels channels,
                                       Promise<HttpResult<T>> promise) {
        if (!future.isSuccess()) {
            promise.fail(HttpClientError.fromException(future.cause()));

            return;
        }

        var quicChannel = (QuicChannel) future.getNow();

        channels.register(quicChannel);
        openHttp3Stream(quicChannel, request, handler, channels, promise);
    }

    @SuppressWarnings("JBCT-PAT-01")  // Netty HTTP/3 stream creation
    private <T> void openHttp3Stream(QuicChannel quicChannel,
                                     HttpRequest request,
                                     BodyHandler<T> handler,
                                     RequestChannels channels,
                                     Promise<HttpResult<T>> promise) {
        Http3.newRequestStream(quicChannel, new Http3ResponseHandler<>(promise, handler, streamIdleTimeout)).addListener(future -> handleStreamCreated(future,
                                                                                                                                                       request,
                                                                                                                                                       channels,
                                                                                                                                                       promise));
    }

    @SuppressWarnings({"JBCT-PAT-01", "unchecked"})  // Netty future callback
    private static <T> void handleStreamCreated(io.netty.util.concurrent.Future<?> future,
                                                HttpRequest request,
                                                RequestChannels channels,
                                                Promise<HttpResult<T>> promise) {
        if (!future.isSuccess()) {
            log.error("Failed to create HTTP/3 request stream", future.cause());
            promise.fail(HttpClientError.fromException(future.cause()));

            return;
        }

        var streamChannel = (QuicStreamChannel) future.getNow();

        channels.register(streamChannel);
        writeHttp3Request(streamChannel, request);
    }

    /// Package-private for `NettyHttpOperationsFinLossTest`, which writes a request on a stream it opened itself.
    @Contract
    static void writeHttp3Request(QuicStreamChannel streamChannel, HttpRequest request) {
        var uri = request.uri();
        var headers = new DefaultHttp3Headers();

        headers.method(request.method());
        headers.path(resolvePath(uri));
        // #2386: a caller-supplied `host` becomes the authority rather than a second, conflicting field (RFC 9114 §4.3.1)
        headers.authority(hostOf(request, uri.getHost()));
        headers.scheme(option(uri.getScheme()).or("https"));
        request.headers().map().forEach((name, values) -> values.forEach(v -> setUnlessHost(headers, name, v)));
        var body = requestBody(request);

        streamChannel.pipeline().addFirst(QuicStreamFinisher.INSTANCE);
        writeAndFinish(streamChannel, new DefaultHttp3HeadersFrame(headers), body);
    }

    /// #2746: the request's last bytes carry the stream's `FIN` (the body's last DATA frame, or the HEADERS frame of a
    /// request without a body); a FIN-only frame after them is lost for good when quiche detects its loss together with
    /// earlier data's ([QuicStreamFinisher]).
    @Contract
    private static void writeAndFinish(QuicStreamChannel streamChannel,
                                       DefaultHttp3HeadersFrame headers,
                                       ByteBuf body) {
        if (body.isReadable()) {
            streamChannel.write(headers);
            QuicStreamFinisher.writeAndFinish(streamChannel, new DefaultHttp3DataFrame(body));
        } else {
            body.release();
            QuicStreamFinisher.writeAndFinish(streamChannel, headers);
        }
    }

    // --- Shared Helpers ---
    /// The caller's `host` header when it set one (matched case-insensitively), else the URI's host.
    private static String hostOf(HttpRequest request, String uriHost) {
        return request.headers()
                      .firstValue("host")
                      .orElse(uriHost);
    }

    private static void setUnlessHost(DefaultHttp3Headers headers, String name, String value) {
        if (!"host".equalsIgnoreCase(name)) {
            headers.set(name, value);
        }
    }

    private static EventLoopGroup defaultEventLoop() {
        return new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
    }

    private static int resolvePort(URI uri, int defaultPort) {
        return uri.getPort() > 0
               ? uri.getPort()
               : defaultPort;
    }

    private static String resolvePath(URI uri) {
        var path = option(uri.getRawPath()).or("/");
        var query = option(uri.getRawQuery());

        return query.map(q -> path + "?" + q)
                    .or(path);
    }

    private static ByteBuf requestBody(HttpRequest request) {
        return request.bodyPublisher()
                      .map(NettyHttpOperations::extractBodyBytes)
                      .map(Unpooled::wrappedBuffer)
                      .orElse(Unpooled.EMPTY_BUFFER);
    }

    private static byte[] extractBodyBytes(HttpRequest.BodyPublisher publisher) {
        var subscriber = java.net.http.HttpResponse.BodySubscribers.ofByteArray();

        publisher.subscribe(new BodyPublisherToSubscriber(subscriber));

        return subscriber.getBody()
                         .toCompletableFuture()
                         .join();
    }

    @SuppressWarnings("unchecked")
    static <T> T convertResponseBody(byte[] bytes, BodyHandler<T> handler, int statusCode, HttpHeaders headers) {
        var responseInfo = new ResponseInfoAdapter(statusCode, headers);
        var subscriber = handler.apply(responseInfo);

        subscriber.onSubscribe(new ImmediateSubscription<>(subscriber, bytes));

        return subscriber.getBody()
                         .toCompletableFuture()
                         .join();
    }

    static HttpHeaders buildHttpHeaders(Map<String, List<String>> headerMap) {
        return HttpHeaders.of(headerMap, (_, _) -> true);
    }

    // --- Request channels ---
    /// The release point of one request: a request's own channels (HTTP/3: the bound datagram channel, the QUIC
    /// connection, the request stream; HTTP/1: the connection channel) are registered here as they open, and every
    /// completion of the request's promise (success, failure at any stage, idle expiry) releases them all, once.
    /// Registration after the release (a stage that opened its channel after the request had already completed) closes
    /// the channel at once. Releasing is closing in reverse order of opening; closing a closed channel is a no-op, so the
    /// handlers' own closes on their paths do not conflict with it. Package-private for `NettyHttpOperationsRequestChannelsTest`,
    /// which reaches the late-registration branch deterministically: a promise completed before a stage opens its channel.
    static final class RequestChannels {
        private final ConcurrentLinkedDeque<Channel> opened = new ConcurrentLinkedDeque<>();
        private final AtomicBoolean released = new AtomicBoolean();

        @Contract
        void register(Channel channel) {
            opened.addLast(channel);
            if (released.get()) {
                closeAll();
            }
        }

        @Contract
        void release() {
            released.set(true);
            closeAll();
        }

        private void closeAll() {
            option(opened.pollLast()).onPresent(this::closeAndContinue);
        }

        @Contract
        private void closeAndContinue(Channel channel) {
            channel.close();
            closeAll();
        }
    }

    static RequestChannels requestChannels(Promise<?> promise) {
        var channels = new RequestChannels();

        promise.onResultRun(channels::release);

        return channels;
    }

    // --- Channel Handlers ---
    /// HTTP/1.1 channel initializer adding codec and aggregator.
    private static class Http1ChannelInitializer<T> extends ChannelInitializer<SocketChannel> {
        private final Promise<HttpResult<T>> promise;
        private final BodyHandler<T> handler;

        Http1ChannelInitializer(Promise<HttpResult<T>> promise, BodyHandler<T> handler) {
            this.promise = promise;
            this.handler = handler;
        }

        @Override
        protected void initChannel(SocketChannel ch) {
            ch.pipeline()
              .addLast(new HttpClientCodec())
              .addLast(new HttpObjectAggregator(MAX_CONTENT_LENGTH))
              .addLast(new Http1ResponseHandler<>(promise, handler));
        }
    }

    /// HTTP/1.1 response handler converting Netty response to HttpResult.
    private static class Http1ResponseHandler<T> extends SimpleChannelInboundHandler<FullHttpResponse> {
        private final Promise<HttpResult<T>> promise;
        private final BodyHandler<T> handler;

        Http1ResponseHandler(Promise<HttpResult<T>> promise, BodyHandler<T> handler) {
            this.promise = promise;
            this.handler = handler;
        }

        @Override
        protected void channelRead0(ChannelHandlerContext ctx, FullHttpResponse response) {
            var bytes = extractBytes(response.content());
            var statusCode = response.status().code();
            var headers = buildHttpHeaders(extractResponseHeaders(response));
            var body = convertResponseBody(bytes, handler, statusCode, headers);

            promise.succeed(new HttpResult<>(statusCode, headers, body));
            ctx.close();
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            promise.fail(HttpClientError.fromException(cause));
            ctx.close();
        }

        private static byte[] extractBytes(ByteBuf content) {
            var bytes = new byte[content.readableBytes()];

            content.readBytes(bytes);

            return bytes;
        }

        private static Map<String, List<String>> extractResponseHeaders(FullHttpResponse response) {
            var headerMap = new HashMap<String, List<String>>();

            for (var entry : response.headers()) {
                headerMap.computeIfAbsent(entry.getKey().toLowerCase(Locale.ROOT),
                                          _ -> new ArrayList<>())
                         .add(entry.getValue());
            }

            return headerMap;
        }
    }

    /// HTTP/3 response handler accumulating headers and data frames.
    ///
    /// The response stream is bounded by an idle guard (#2022): the time between received frames, re-armed on every
    /// frame (headers or DATA), not a total deadline. Every way the request ends goes through one of two settle points,
    /// both idempotent: [#completeResponse] (success) and [#settleWithFailure] (idle expiry, transport error, failure
    /// while completing, a stream that ended without headers, loss of the stream or connection). Both stop the guard;
    /// the failure path releases the buffered body, the success path releases it when extracting it. Whatever settles
    /// first wins, nothing completes the promise twice, and frames arriving after that are dropped.
    private static class Http3ResponseHandler<T> extends Http3RequestStreamInboundHandler {
        private final Promise<HttpResult<T>> promise;
        private final BodyHandler<T> handler;
        private final TimeSpan idle;
        private Http3HeadersFrame headersFrame;
        private ByteBuf bodyData;
        private Option<ScheduledFuture<?>> idleTimer = none();
        private boolean settled;

        Http3ResponseHandler(Promise<HttpResult<T>> promise, BodyHandler<T> handler, TimeSpan idle) {
            this.promise = promise;
            this.handler = handler;
            this.idle = idle;
        }

        @Override
        public void handlerAdded(ChannelHandlerContext ctx) {
            armIdle(ctx);
        }

        @Override
        public void handlerRemoved(ChannelHandlerContext ctx) {
            settleWithFailure(connectionFailed("HTTP/3 response stream was removed before the response completed"));
        }

        @Override
        public void channelInactive(ChannelHandlerContext ctx) {
            settleWithFailure(connectionFailed("HTTP/3 response stream closed before the response completed"));
            ctx.fireChannelInactive();
        }

        @Override
        protected void channelRead(ChannelHandlerContext ctx, Http3HeadersFrame frame) {
            if (settled) {
                return;
            }

            armIdle(ctx);
            keepResponseHeaders(frame);
        }

        @Override
        protected void channelRead(ChannelHandlerContext ctx, Http3DataFrame dataFrame) {
            if (!settled) {
                armIdle(ctx);
                appendData(dataFrame.content());
            }

            ReferenceCountUtil.release(dataFrame);
        }

        @Override
        protected void channelInputClosed(ChannelHandlerContext ctx) {
            if (headersFrame == null) {
                failRequest(ctx, invalidResponse("No headers received"));

                return;
            }

            completeResponse(ctx);
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            failRequest(ctx, HttpClientError.fromException(cause));
        }

        /// The first final HEADERS frame is the response: a later one is the trailers and must not replace it.
        /// An informational (1xx) frame is only a stand-in until the final one arrives.
        @Contract
        private void keepResponseHeaders(Http3HeadersFrame frame) {
            if (headersFrame == null || isInformational(headersFrame)) {
                headersFrame = frame;
            }
        }

        private static boolean isInformational(Http3HeadersFrame frame) {
            return option(frame.headers().status()).map(status -> status.toString()
                                                                        .startsWith("1"))
                         .or(false);
        }

        /// (Re)arms the idle guard: nothing was received for the idle bound. A zero or negative bound disables it.
        @Contract
        private void armIdle(ChannelHandlerContext ctx) {
            stopIdle();
            idleTimer = idle.nanos() > 0
                        ? some(ctx.executor().schedule(() -> expireIdle(ctx), idle.nanos(), TimeUnit.NANOSECONDS))
                        : none();
        }

        @Contract
        private void stopIdle() {
            idleTimer.onPresent(timer -> timer.cancel(false));
            idleTimer = none();
        }

        @Contract
        private void expireIdle(ChannelHandlerContext ctx) {
            failRequest(ctx, timeout("no HTTP/3 response frame received within the stream idle bound", idle.duration()));
            closeConnection(ctx);
        }

        /// Closes the QUIC connection the stream belongs to. Every request opens its own connection, so nothing else
        /// rides on it, and it is the only way the server learns the exchange is abandoned: closing the stream channel
        /// alone puts nothing on the wire while the server's FIN is missing, and the STOP_SENDING that
        /// `shutdownInput` sends is invisible to a Netty QUIC server application (no event, queued writes are not
        /// failed). Only the idle guard needs it: the other failure paths end on a stream the peer already finished or
        /// broke.
        @Contract
        private static void closeConnection(ChannelHandlerContext ctx) {
            option(ctx.channel().parent()).onPresent(Channel::close);
        }

        /// Settle with the failure and close the stream.
        @Contract
        private void failRequest(ChannelHandlerContext ctx, Cause cause) {
            settleWithFailure(cause);
            ctx.close();
        }

        /// The one failure settle point: idempotent, stops the guard, releases the buffered body, fails the request.
        @Contract
        private void settleWithFailure(Cause cause) {
            if (settled) {
                return;
            }

            settled = true;
            stopIdle();
            releaseBody();
            promise.fail(cause);
        }

        @Contract
        private void completeResponse(ChannelHandlerContext ctx) {
            if (settled) {
                return;
            }

            var h3Headers = headersFrame.headers();
            var statusCode = parseStatusCode(h3Headers);
            var headers = buildHttpHeaders(extractHttp3Headers(h3Headers));
            var bytes = extractBody();
            var body = convertResponseBody(bytes, handler, statusCode, headers);

            settled = true;
            stopIdle();
            promise.succeed(new HttpResult<>(statusCode, headers, body));
            ctx.close();
        }

        private static int parseStatusCode(io.netty.handler.codec.http3.Http3Headers headers) {
            var status = option(headers.status()).map(CharSequence::toString).or("200");

            return Integer.parseInt(status);
        }

        private static Map<String, List<String>> extractHttp3Headers(io.netty.handler.codec.http3.Http3Headers h3Headers) {
            var headerMap = new HashMap<String, List<String>>();

            for (var entry : h3Headers) {
                var key = entry.getKey().toString().toLowerCase(Locale.ROOT);

                if (!key.startsWith(":")) {
                    headerMap.computeIfAbsent(key, _ -> new ArrayList<>()).add(entry.getValue().toString());
                }
            }

            return headerMap;
        }

        private void appendData(ByteBuf content) {
            if (bodyData == null) {
                bodyData = Unpooled.buffer(content.readableBytes());
            }

            bodyData.writeBytes(content);
        }

        private byte[] extractBody() {
            var bytes = option(bodyData).map(Http3ResponseHandler::readAll).or(new byte[0]);

            releaseBody();

            return bytes;
        }

        private static byte[] readAll(ByteBuf buffer) {
            var bytes = new byte[buffer.readableBytes()];

            buffer.readBytes(bytes);

            return bytes;
        }

        /// The one release point of the buffered body, idempotent.
        @Contract
        private void releaseBody() {
            option(bodyData).onPresent(ByteBuf::release);
            bodyData = null;
        }
    }

    /// Minimal ResponseInfo adapter for BodyHandler.apply().
    private record ResponseInfoAdapter(int statusCode, HttpHeaders headers) implements java.net.http.HttpResponse.ResponseInfo {
        @Override
        public java.net.http.HttpClient.Version version() {
            return java.net.http.HttpClient.Version.HTTP_1_1;
        }
    }

    /// Subscription that delivers bytes immediately upon request.
    private static class ImmediateSubscription<T> implements java.util.concurrent.Flow.Subscription {
        private final java.net.http.HttpResponse.BodySubscriber<T> subscriber;
        private final byte[] bytes;

        ImmediateSubscription(java.net.http.HttpResponse.BodySubscriber<T> subscriber, byte[] bytes) {
            this.subscriber = subscriber;
            this.bytes = bytes;
        }

        @Override
        public void request(long n) {
            subscriber.onNext(List.of(java.nio.ByteBuffer.wrap(bytes)));
            subscriber.onComplete();
        }

        @Override
        public void cancel() {
        // No-op
        }
    }

    /// Adapter bridging JDK BodyPublisher to Flow.Subscriber for body extraction.
    private static class BodyPublisherToSubscriber implements java.util.concurrent.Flow.Subscriber<java.nio.ByteBuffer> {
        private final java.net.http.HttpResponse.BodySubscriber<byte[]> subscriber;

        BodyPublisherToSubscriber(java.net.http.HttpResponse.BodySubscriber<byte[]> subscriber) {
            this.subscriber = subscriber;
        }

        @Override
        public void onSubscribe(java.util.concurrent.Flow.Subscription subscription) {
            subscriber.onSubscribe(subscription);
            subscription.request(Long.MAX_VALUE);
        }

        @Override
        public void onNext(java.nio.ByteBuffer item) {
            subscriber.onNext(List.of(item));
        }

        @Override
        public void onError(Throwable throwable) {
            subscriber.onError(throwable);
        }

        @Override
        public void onComplete() {
            subscriber.onComplete();
        }
    }
}
