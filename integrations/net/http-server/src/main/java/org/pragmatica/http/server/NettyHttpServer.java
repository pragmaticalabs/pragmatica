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
package org.pragmatica.http.server;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;

import org.pragmatica.http.*;
import org.pragmatica.http.HttpMethod;
import org.pragmatica.http.HttpRequest;
import org.pragmatica.http.websocket.WebSocketEndpoint;
import org.pragmatica.http.websocket.WebSocketHandler;
import org.pragmatica.http.websocket.WebSocketMessage;
import org.pragmatica.http.websocket.WebSocketSession;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.utility.IdGenerator;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.Unpooled;
import io.netty.channel.*;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.http.*;
import io.netty.handler.codec.http.websocketx.*;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.stream.ChunkedWriteHandler;
import io.netty.handler.timeout.IdleState;
import io.netty.handler.timeout.IdleStateEvent;
import io.netty.handler.timeout.IdleStateHandler;
import io.netty.util.AttributeKey;
import io.netty.util.ReferenceCountUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.pragmatica.lang.Option.option;
import static org.pragmatica.lang.Option.some;
import static org.pragmatica.lang.Promise.resolved;


/// Netty-based HTTP server implementation.
final class NettyHttpServer implements HttpServer {
    private static final Logger log = LoggerFactory.getLogger(NettyHttpServer.class);

    private final int port;
    private final Option<EventLoopGroup> bossGroup;
    private final Option<EventLoopGroup> workerGroup;
    private final Option<Channel> serverChannel;
    private final boolean ownsGroups;
    private final StopOnce stopOnce = new StopOnce();

    private NettyHttpServer(int port,
                            Option<EventLoopGroup> bossGroup,
                            Option<EventLoopGroup> workerGroup,
                            Option<Channel> serverChannel,
                            boolean ownsGroups) {
        this.port = port;
        this.bossGroup = bossGroup;
        this.workerGroup = workerGroup;
        this.serverChannel = serverChannel;
        this.ownsGroups = ownsGroups;
    }

    @Override
    public int port() {
        return port;
    }

    /// #1612: every step is a DEPENDENT continuation of the one before it. The server channel close is
    /// bounded; the owned groups are then shut down with no quiet period (see [ServerShutdown]) and awaited,
    /// bounded. The returned promise resolves only when both have settled, with the first failure among them
    /// (a timed-out close or termination), typed. Shared groups belong to their owner and are left running.
    ///
    /// Before #1612 this already waited for termination (the listener sat on the future `shutdownGracefully()`
    /// returns, which is the termination future), but nothing was bounded, so a wedged loop hung `stop()`
    /// forever; the default 2 s quiet period delayed every stop; and a failed termination still reported
    /// success.
    ///
    /// #4356: the server is stopped once; every later call returns the outcome of the first (see [StopOnce]).
    @Override
    public Promise<Unit> stop() {
        return stopOnce.stop(this::closeAndTerminate);
    }

    private Promise<Unit> closeAndTerminate() {
        log.info("Stopping HTTP server on port {}", port);

        return serverChannel.map(ServerShutdown::closed)
                            .or(Promise.unitPromise())
                            .fold(this::shutdownGroupsThen);
    }

    /// Package-private for the #1612 stop tests: the owned groups, to wedge a loop or confirm termination.
    Option<EventLoopGroup> bossGroup() {
        return bossGroup;
    }

    Option<EventLoopGroup> workerGroup() {
        return workerGroup;
    }

    Option<Channel> serverChannel() {
        return serverChannel;
    }

    private Promise<Unit> shutdownGroupsThen(Result<Unit> closeOutcome) {
        return shutdownOwnedGroups().fold(groupsOutcome -> resolved(closeOutcome.flatMap(_ -> groupsOutcome)))
                                  .onSuccessRun(() -> log.info("HTTP server on port {} stopped", port))
                                  .onFailure(cause -> log.warn("HTTP server on port {} did not stop cleanly: {}",
                                                               port,
                                                               cause.message()));
    }

    private Promise<Unit> shutdownOwnedGroups() {
        return ownsGroups
               ? shutdownGroups(bossGroup, workerGroup)
               : Promise.unitPromise();
    }

    /// Both shutdowns are requested before either is awaited; the outcome is the first failure.
    private static Promise<Unit> shutdownGroups(Option<EventLoopGroup> bossGroup, Option<EventLoopGroup> workerGroup) {
        var bossTerminated = terminatedIfPresent(bossGroup);
        var workerTerminated = terminatedIfPresent(workerGroup);

        return bossTerminated.fold(bossOutcome -> ServerShutdown.firstFailureOf(bossOutcome, workerTerminated));
    }

    private static Promise<Unit> terminatedIfPresent(Option<EventLoopGroup> group) {
        return group.map(ServerShutdown::terminated)
                    .or(Promise.unitPromise());
    }

    static Promise<HttpServer> create(HttpServerConfig config, BiConsumer<HttpRequest, ResponseWriter> handler) {
        return createOwning(config,
                            handler,
                            new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory()),
                            new MultiThreadIoEventLoopGroup(NioIoHandler.newFactory()));
    }

    static Promise<HttpServer> createShared(HttpServerConfig config,
                                            BiConsumer<HttpRequest, ResponseWriter> handler,
                                            EventLoopGroup bossGroup,
                                            EventLoopGroup workerGroup) {
        return bind(config, handler, bossGroup, workerGroup, false);
    }

    /// A server that OWNS `bossGroup` and `workerGroup`: its stop, or a failed bind, terminates them.
    /// Package-private so the #1612 tests can hold the groups and check termination at the moment a failed
    /// create reports.
    static Promise<HttpServer> createOwning(HttpServerConfig config,
                                            BiConsumer<HttpRequest, ResponseWriter> handler,
                                            EventLoopGroup bossGroup,
                                            EventLoopGroup workerGroup) {
        return bind(config, handler, bossGroup, workerGroup, true);
    }

    private static Promise<HttpServer> bind(HttpServerConfig config,
                                            BiConsumer<HttpRequest, ResponseWriter> handler,
                                            EventLoopGroup bossGroup,
                                            EventLoopGroup workerGroup,
                                            boolean ownsGroups) {
        return serverTls(config).fold(cause -> tlsBuildFailed(config, cause, ownsGroups, bossGroup, workerGroup),
                                      liveTls -> bindConfigured(config,
                                                                handler,
                                                                bossGroup,
                                                                workerGroup,
                                                                ownsGroups,
                                                                liveTls));
    }

    /// #2032: the TLS the listener reads per connection: the caller's holder, else one wrapping the context built from
    /// the configured `TlsConfig`, else none (plain HTTP).
    private static Result<Option<LiveTls<SslContext>>> serverTls(HttpServerConfig config) {
        return config.liveTls()
                     .map(liveTls -> Result.success(some(liveTls)))
                     .or(() -> builtTls(config));
    }

    private static Result<Option<LiveTls<SslContext>>> builtTls(HttpServerConfig config) {
        return config.tls()
                     .map(tls -> LiveTls.liveTls(tls).map(Option::some))
                     .or(Result.success(Option.<LiveTls<SslContext>> empty()));
    }

    /// A TLS configuration that fails to build refuses startup: serving plain HTTP on a port the operator
    /// configured for TLS would be fail-open.
    private static Promise<HttpServer> tlsBuildFailed(HttpServerConfig config,
                                                      Cause cause,
                                                      boolean ownsGroups,
                                                      EventLoopGroup bossGroup,
                                                      EventLoopGroup workerGroup) {
        var failure = new HttpServerError.TlsFailed(config.name(), config.port(), cause);

        log.error("HTTP server '{}' will not start: {}", config.name(), failure.message());

        return releaseGroupsOnBindFailure(ownsGroups, bossGroup, workerGroup).fold(_ -> failure.promise());
    }

    private static Promise<HttpServer> bindConfigured(HttpServerConfig config,
                                                      BiConsumer<HttpRequest, ResponseWriter> handler,
                                                      EventLoopGroup bossGroup,
                                                      EventLoopGroup workerGroup,
                                                      boolean ownsGroups,
                                                      Option<LiveTls<SslContext>> liveTls) {
        var socketOptions = config.socketOptions();
        var bootstrap = new ServerBootstrap().group(bossGroup, workerGroup)
                                             .channel(NioServerSocketChannel.class)
                                             .childHandler(new HttpServerInitializer(config, handler, liveTls))
                                             .option(ChannelOption.SO_BACKLOG,
                                                     socketOptions.soBacklog())
                                             .childOption(ChannelOption.SO_KEEPALIVE,
                                                          socketOptions.soKeepalive());

        return config.bindAddress()
                     .fold(cause -> bindHostRefused(config, cause, ownsGroups, bossGroup, workerGroup),
                           address -> bindTo(address, bootstrap, config, liveTls, bossGroup, workerGroup, ownsGroups));
    }

    private static Promise<HttpServer> bindTo(InetSocketAddress address,
                                              ServerBootstrap bootstrap,
                                              HttpServerConfig config,
                                              Option<LiveTls<SslContext>> liveTls,
                                              EventLoopGroup bossGroup,
                                              EventLoopGroup workerGroup,
                                              boolean ownsGroups) {
        return Promise.promise(promise -> bootstrap.bind(address)
                                                   .addListener((ChannelFuture future) -> onBind(config,
                                                                                                 promise,
                                                                                                 future,
                                                                                                 liveTls,
                                                                                                 bossGroup,
                                                                                                 workerGroup,
                                                                                                 ownsGroups)));
    }

    /// #2180: a bind host that does not resolve refuses startup: falling back to every interface would widen the
    /// exposure the operator narrowed. Like a failed bind, the groups this create made are released first.
    private static Promise<HttpServer> bindHostRefused(HttpServerConfig config,
                                                       Cause cause,
                                                       boolean ownsGroups,
                                                       EventLoopGroup bossGroup,
                                                       EventLoopGroup workerGroup) {
        log.error("HTTP server '{}' will not start: {}", config.name(), cause.message());

        return releaseGroupsOnBindFailure(ownsGroups, bossGroup, workerGroup).fold(_ -> cause.promise());
    }

    private static void onBind(HttpServerConfig config,
                               Promise<HttpServer> promise,
                               ChannelFuture future,
                               Option<LiveTls<SslContext>> liveTls,
                               EventLoopGroup bossGroup,
                               EventLoopGroup workerGroup,
                               boolean ownsGroups) {
        if (future.isSuccess()) {
            var protocol = liveTls.map(_ -> "HTTPS").or("HTTP");
            var boundPort = ((InetSocketAddress) future.channel().localAddress()).getPort();

            log.info("{} server '{}' started on port {}", protocol, config.name(), boundPort);
            promise.succeed(new NettyHttpServer(boundPort,
                                                Option.option(bossGroup),
                                                Option.option(workerGroup),
                                                Option.option(future.channel()),
                                                ownsGroups));
        } else {
            // #1612: the groups this create made are terminated (bounded) BEFORE the failure is reported, so a
            // caller that retries sees no event-loop threads left over from this attempt. The bind failure is
            // what the create reports; a termination failure is only logged.
            var bindFailed = new HttpServerError.BindFailed(config.port(), future.cause(), config.bindHost());

            releaseGroupsOnBindFailure(ownsGroups, bossGroup, workerGroup).onResultRun(() -> promise.fail(bindFailed));
        }
    }

    private static Promise<Unit> releaseGroupsOnBindFailure(boolean ownsGroups,
                                                            EventLoopGroup bossGroup,
                                                            EventLoopGroup workerGroup) {
        return ownsGroups
               ? shutdownGroups(some(bossGroup), some(workerGroup)).onFailure(cause -> log.warn("HTTP server event loops did not terminate after a failed bind: {}",
                                                                                                cause.message()))
               : Promise.unitPromise();
    }

    private static class HttpServerInitializer extends ChannelInitializer<SocketChannel> {
        private final HttpServerConfig config;
        private final BiConsumer<HttpRequest, ResponseWriter> handler;
        private final Option<LiveTls<SslContext>> liveTls;
        private final Map<String, WebSocketEndpoint> wsEndpoints;

        HttpServerInitializer(HttpServerConfig config,
                              BiConsumer<HttpRequest, ResponseWriter> handler,
                              Option<LiveTls<SslContext>> liveTls) {
            this.config = config;
            this.handler = handler;
            this.liveTls = liveTls;
            this.wsEndpoints = new HashMap<>();
            for (var endpoint : config.webSocketEndpoints()) {
                wsEndpoints.put(endpoint.path(), endpoint);
            }
        }

        @Contract
        @Override
        protected void initChannel(SocketChannel ch) {
            var pipeline = ch.pipeline();

            ResponseSequence.install(ch, config.responseTimeout());
            // #2032: the holder's context is read here, once per connection, so a swap reaches every later connection
            liveTls.onPresent(tls -> pipeline.addLast(tls.current().newHandler(ch.alloc())));
            // I3: reader-idle events; HttpRequestHandler closes the connection on one unless a response is pending
            pipeline.addLast(new IdleStateHandler(config.readTimeout().millis(),
                                                  0,
                                                  0,
                                                  TimeUnit.MILLISECONDS));
            pipeline.addLast(new HttpServerCodec());
            // The ingest gate: classifies each request on its head, before any body byte is read, and bounds the body (its
            // size, the idle bound, F6's minimum rate, the duration) on the chunks before the aggregator assembles them.
            // The aggregator's own limit is therefore only the largest int: the gate has already enforced the request's.
            pipeline.addLast(new RequestGate(config));
            pipeline.addLast(new HttpObjectAggregator(Integer.MAX_VALUE));
            if (config.chunkedWriteEnabled()) {
                pipeline.addLast(new ChunkedWriteHandler());
            }
            // #2184: one router per channel installs the protocol handler for the requested endpoint only
            pipeline.addLast(new WebSocketUpgradeRouter(wsEndpoints, config.maxContentLength()));
            // Create a new handler instance per channel (not @Sharable)
            pipeline.addLast(new HttpRequestHandler(handler, wsEndpoints));
        }
    }

    /// #2184: routes a WebSocket upgrade request by path. Netty installs a single handshake handler bound to the
    /// path of the first `WebSocketServerProtocolHandler` in a pipeline, so one static handler per endpoint
    /// never handshakes the second and later endpoints. This router, per channel, installs exactly one protocol
    /// handler for the endpoint the request names and passes the request into its handshake. An upgrade to a
    /// path with no endpoint is refused with 404 and the connection is closed. Any other message passes through
    /// untouched.
    ///
    /// Once handed over, the handshake either completes or fails with the connection closed: the endpoint is
    /// matched on the raw path, as Netty's handshake path check is, and a version Netty cannot handshake is
    /// answered with 426 here, before anything is installed, so a client may retry on the same connection.
    static class WebSocketUpgradeRouter extends ChannelInboundHandlerAdapter {
        private static final Logger log = LoggerFactory.getLogger(WebSocketUpgradeRouter.class);

        private final Map<String, WebSocketEndpoint> wsEndpoints;
        private final int maxMessageLength;
        /// Set on the event loop when an upgrade is refused with its connection closing (#2433): a request pipelined behind
        /// it on the same connection is dropped, not passed on.
        private boolean refused;

        WebSocketUpgradeRouter(Map<String, WebSocketEndpoint> wsEndpoints, int maxMessageLength) {
            this.wsEndpoints = wsEndpoints;
            this.maxMessageLength = maxMessageLength;
        }

        /// #2386, #2406: an upgrade whose `Host` is not admitted by [HostField] passes on, to be refused 400 by
        /// [HttpRequestHandler].
        @Contract
        @Override
        public void channelRead(ChannelHandlerContext ctx, Object msg) {
            if (refused) {
                ReferenceCountUtil.release(msg);
            } else if (msg instanceof FullHttpRequest request && isWebSocketUpgrade(request) && HostField.admits(request)) {
                route(ctx, request);
            } else {
                ctx.fireChannelRead(msg);
            }
        }

        private void route(ChannelHandlerContext ctx, FullHttpRequest request) {
            var path = rawPath(request.uri());

            option(wsEndpoints.get(path)).onPresent(endpoint -> accept(ctx, request, endpoint))
                  .onEmpty(() -> refuse(ctx, request, path));
        }

        private void accept(ChannelHandlerContext ctx, FullHttpRequest request, WebSocketEndpoint endpoint) {
            if (isSupportedVersion(request)) {
                // the 101 is this request's response: handed over when the responses before it have been written
                inOrder(ctx, () -> handOver(ctx, request, endpoint), false);
            } else {
                refuseVersion(ctx, request);
            }
        }

        /// The handshake handler releases the request and fires `HandshakeComplete`, which
        /// [HttpRequestHandler] turns into the endpoint's session and `Open`. The frame aggregator sits after the
        /// protocol handler, so a fragmented message reaches the handler whole; one longer than the configured
        /// content length closes the connection.
        private void handOver(ChannelHandlerContext ctx, FullHttpRequest request, WebSocketEndpoint endpoint) {
            ctx.pipeline().addAfter(ctx.name(), "ws-frame-aggregator", new WebSocketFrameAggregator(maxMessageLength));
            ctx.pipeline()
               .addAfter(ctx.name(),
                         "ws-protocol",
                         new WebSocketServerProtocolHandler(protocolConfig(endpoint.path())));
            ctx.fireChannelRead(request);
        }

        private static boolean isSupportedVersion(FullHttpRequest request) {
            return option(new WebSocketServerHandshakerFactory(request.uri(), null, false).newHandshaker(request)).isPresent();
        }

        /// RFC 6455 4.4: 426 names the supported version and keeps the connection, so the client may retry.
        private static void refuseVersion(ChannelHandlerContext ctx, FullHttpRequest request) {
            request.release();
            inOrder(ctx,
                    () -> WebSocketServerHandshakerFactory.sendUnsupportedVersionResponse(ctx.channel()),
                    false);
        }

        /// `checkStartsWith` lets a query string (`/ws/events?token=...`) through the handshake handler's own
        /// path check; the endpoint itself was already selected by exact path.
        private static WebSocketServerProtocolConfig protocolConfig(String path) {
            return WebSocketServerProtocolConfig.newBuilder()
                                                .websocketPath(path)
                                                .checkStartsWith(true)
                                                .build();
        }

        private void refuse(ChannelHandlerContext ctx, FullHttpRequest request, String path) {
            log.debug("Refusing WebSocket upgrade to {}: no endpoint registered", path);
            refused = true;
            request.release();
            var response = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.NOT_FOUND);

            response.headers().set(HttpHeaderNames.CONTENT_LENGTH, 0);
            response.headers().set(HttpHeaderNames.CONNECTION, HttpHeaderValues.CLOSE);
            inOrder(ctx,
                    () -> ctx.writeAndFlush(response)
                             .addListener(ChannelFutureListener.CLOSE),
                    true);
        }

        /// A refusal is a response like any other: it waits for the responses of the requests before it (see
        /// [ResponseSequence]), so closing the connection cannot lose one of them.
        private static void inOrder(ChannelHandlerContext ctx, Runnable write, boolean closes) {
            var sequence = ResponseSequence.responseSequence(ctx.channel());

            sequence.complete(sequence.reserve(), write, closes);
        }

        private static boolean isWebSocketUpgrade(FullHttpRequest request) {
            return request.headers()
                          .contains(HttpHeaderNames.UPGRADE, HttpHeaderValues.WEBSOCKET, true);
        }
    }

    /// Per-channel HTTP request handler.
    /// NOT @Sharable - each channel gets its own instance to maintain WebSocket state safely.
    static class HttpRequestHandler extends SimpleChannelInboundHandler<Object> {
        private static final Logger log = LoggerFactory.getLogger(HttpRequestHandler.class);
        private static final AttributeKey<Option<WebSocketState>> WS_STATE = AttributeKey.valueOf("wsState");

        private final BiConsumer<HttpRequest, ResponseWriter> handler;
        private final Map<String, WebSocketEndpoint> wsEndpoints;
        /// Requests dispatched whose response write has not completed. Written from whatever thread completes the
        /// response, read on the event loop, hence atomic. While it is non-zero the client is waiting on us, so a
        /// silent connection is not idle.
        private final AtomicInteger pendingResponses = new AtomicInteger();
        /// Set on the event loop when the exchange ends the connection (#2419, #2433): a request answered with a refusal that
        /// closes it, or one that asked for `Connection: close` (or is HTTP/1.0 without keep-alive). A request pipelined
        /// behind it on the same connection is dropped, not dispatched. Every way of ending an exchange sets it.
        private boolean refusing;

        HttpRequestHandler(BiConsumer<HttpRequest, ResponseWriter> handler,
                           Map<String, WebSocketEndpoint> wsEndpoints) {
            this.handler = handler;
            this.wsEndpoints = wsEndpoints;
        }

        @Contract
        @Override
        protected void channelRead0(ChannelHandlerContext ctx, Object msg) {
            if (msg instanceof FullHttpRequest request) {
                handleHttpRequest(ctx, request);
            } else if (msg instanceof WebSocketFrame frame) {
                handleWebSocketFrame(ctx, frame);
            }
        }

        private void handleHttpRequest(ChannelHandlerContext ctx, FullHttpRequest request) {
            // WebSocket upgrades never reach here: WebSocketUpgradeRouter consumes them
            var requestId = IdGenerator.generate("req");

            if (refusing) {
                return;
            }

            if (request.decoderResult().isFailure()) {
                rejectUndecodable(ctx, requestId, request);

                return;
            }

            if (!HostField.admits(request)) {
                rejectInvalidHost(ctx, requestId);

                return;
            }

            var method = HttpMethod.httpMethod(request.method().name());

            if (method.isFailure()) {
                rejectUnknownMethod(ctx, requestId, method);

                return;
            }

            var target = RequestTarget.requestTarget(request.uri());

            if (target.isFailure()) {
                rejectMalformedTarget(ctx, requestId, target);
            } else {
                dispatchRequest(ctx, request, requestId, method.unwrap(), target.unwrap());
            }
        }

        private void dispatchRequest(ChannelHandlerContext ctx,
                                     FullHttpRequest request,
                                     String requestId,
                                     HttpMethod method,
                                     RequestTarget target) {
            var requestContext = createRequestContext(requestId, method, request, target);
            var keepAlive = HttpUtil.isKeepAlive(request);
            var responseWriter = new NettyResponseWriter(ctx, requestId, keepAlive, pendingResponses::decrementAndGet);

            refusing = !keepAlive;
            responseWriter.guard();
            pendingResponses.incrementAndGet();
            try {
                handler.accept(requestContext, responseWriter);
            } catch (Exception e) {
                log.error("Error handling request {}", requestId, e);
                responseWriter.error(HttpStatus.INTERNAL_SERVER_ERROR, "Internal Server Error");
            }
        }

        /// I2: Netty's decoder does not drop a request it could not decode. It hands on a placeholder (an empty-body
        /// `GET /bad-request` for an unreadable request line, the real line with no body for oversized headers)
        /// marked by a failed `decoderResult()`. It must never reach the handler as a real request: it is answered
        /// and the connection is closed, because the decoder's position in the byte stream is no longer trustworthy.
        ///
        /// Netty's `HttpObjectDecoder` enters its bad-message state after such a failure and discards the rest of the
        /// connection's input, so nothing pipelined behind it is decoded; the `refusing` flag that [#refuse] sets is defence
        /// in depth, pinned by `Http1PipelineDropTest`.
        private void rejectUndecodable(ChannelHandlerContext ctx, String requestId, FullHttpRequest request) {
            var cause = request.decoderResult().cause();
            var status = undecodableStatus(cause, request);

            log.debug("Rejecting undecodable request {} with {}: {}", requestId, status.code(), cause.getMessage());
            pendingResponses.incrementAndGet();
            refuse(ctx, requestId, status, status.message(), pendingResponses::decrementAndGet);
        }

        /// #2419: a request target whose percent-escapes cannot be decoded is answered 400 on this transport as on HTTP/3,
        /// instead of the decoder's exception escaping the handler and closing the connection with no response.
        private void rejectMalformedTarget(ChannelHandlerContext ctx, String requestId, Result<RequestTarget> target) {
            target.onFailure(cause -> log.debug("Rejecting request {} with 400: {}", requestId, cause.message()));
            // Not counted in pendingResponses, unlike the two rejects above: that count only keeps the read-idle close away
            // from a connection awaiting a response, and this one closes with the response (keepAlive false) and is no
            // longer read from (refusing), so there is no later idle check the count could change.
            refuse(ctx,
                   requestId,
                   HttpStatus.BAD_REQUEST,
                   "Malformed request target",
                   () -> {});
        }

        /// #3679: RFC 9110 §15.6.2 — a method the server does not recognize is answered 501 before routing,
        /// authorization, audit and any handler, never read as `GET`. The cause is logged; the response does not echo the method.
        private void rejectUnknownMethod(ChannelHandlerContext ctx, String requestId, Result<HttpMethod> method) {
            method.onFailure(cause -> log.debug("Rejecting request {} with 501: {}", requestId, cause.message()));
            pendingResponses.incrementAndGet();
            refuse(ctx,
                   requestId,
                   HttpStatus.NOT_IMPLEMENTED,
                   "Method not implemented",
                   pendingResponses::decrementAndGet);
        }

        /// #2386, #2406: RFC 9112 §3.2 — a request whose `Host` is missing (HTTP/1.1), repeated or malformed is answered
        /// 400, and the connection is closed, since which host the client meant is ambiguous. Netty's decoder keeps
        /// every line and checks no value.
        private void rejectInvalidHost(ChannelHandlerContext ctx, String requestId) {
            log.debug("Rejecting request {} with 400: Host header missing, repeated or malformed", requestId);
            pendingResponses.incrementAndGet();
            refuse(ctx, requestId, HttpStatus.BAD_REQUEST, "Invalid Host header", pendingResponses::decrementAndGet);
        }

        /// The one way a refusal is answered: the response closes the connection, and nothing pipelined behind the request
        /// is dispatched (#2433).
        private void refuse(ChannelHandlerContext ctx,
                            String requestId,
                            HttpStatus status,
                            String message,
                            Runnable onWritten) {
            refusing = true;
            new NettyResponseWriter(ctx, requestId, false, onWritten).error(status, message);
        }

        /// An over-long line with no headers decoded is the request line (414); an over-long line after the headers
        /// (a chunk-size line) is a malformed body (400).
        private static HttpStatus undecodableStatus(Throwable cause, FullHttpRequest request) {
            return switch (cause) {
                case TooLongHttpHeaderException _ -> HttpStatus.REQUEST_HEADER_FIELDS_TOO_LARGE;
                case TooLongHttpLineException _ when request.headers().isEmpty() -> HttpStatus.REQUEST_URI_TOO_LONG;
                default -> HttpStatus.BAD_REQUEST;
            };
        }

        private void handleWebSocketFrame(ChannelHandlerContext ctx, WebSocketFrame frame) {
            Option.option(ctx.channel().attr(WS_STATE).get())
                  .flatMap(opt -> opt)
                  .onPresent(state -> {
                                 if (frame instanceof TextWebSocketFrame textFrame) {
                                     state.handler.handle(state.session,
                                                          new WebSocketMessage.Text(textFrame.text()));
                                 } else if (frame instanceof BinaryWebSocketFrame binaryFrame) {
                                     var bytes = new byte[binaryFrame.content()
                                                                     .readableBytes()];

                                     binaryFrame.content()
                                                .readBytes(bytes);
                                     state.handler.handle(state.session,
                                                          new WebSocketMessage.Binary(bytes));
                                 }
                             });
        }

        @Contract
        @Override
        public void userEventTriggered(ChannelHandlerContext ctx, Object evt) throws Exception {
            if (evt instanceof WebSocketServerProtocolHandler.HandshakeComplete handshake) {
                endpointOf(handshake).onPresent(endpoint -> open(ctx, endpoint));
            }

            if (evt instanceof IdleStateEvent idle && idle.state() == IdleState.READER_IDLE) {
                closeIfIdle(ctx);
            }

            super.userEventTriggered(ctx, evt);
        }

        /// I3: no byte for the read timeout and no response owed means a stalled request (its aggregation buffer
        /// pinned) or an idle keep-alive connection: close it. A connection awaiting its response is waiting on us,
        /// and an upgraded WebSocket is legitimately silent, so neither is closed.
        private void closeIfIdle(ChannelHandlerContext ctx) {
            var webSocket = option(ctx.channel().attr(WS_STATE).get()).flatMap(opt -> opt).isPresent();

            if (pendingResponses.get() == 0 && !webSocket) {
                log.debug("Closing HTTP connection {}: no request bytes within the read timeout",
                          ctx.channel().remoteAddress());
                ctx.close();
            }
        }

        /// #2184: the endpoint is resolved from the handshake itself, so the session exists only once the
        /// handshake has completed, and `Open` is always the first message the handler sees.
        private Option<WebSocketEndpoint> endpointOf(WebSocketServerProtocolHandler.HandshakeComplete handshake) {
            return option(wsEndpoints.get(rawPath(handshake.requestUri())));
        }

        private static void open(ChannelHandlerContext ctx, WebSocketEndpoint endpoint) {
            var state = new WebSocketState(endpoint.handler().get(),
                                           new NettyWebSocketSession(ctx.channel()));

            ctx.channel().attr(WS_STATE).set(Option.some(state));
            state.handler.handle(state.session, new WebSocketMessage.Open());
        }

        /// #2184: `Close` is delivered exactly once, when an opened channel goes inactive (Netty fires that event
        /// once per channel). That covers a client close frame (the protocol handler answers it and closes the
        /// channel), a server-side [WebSocketSession#close()], and a connection dropped without any close frame.
        @Contract
        @Override
        public void channelInactive(ChannelHandlerContext ctx) {
            option(ctx.channel().attr(WS_STATE).get()).flatMap(opt -> opt)
                  .onPresent(state -> state.handler.handle(state.session,
                                                           new WebSocketMessage.Close()));
            ctx.fireChannelInactive();
        }

        @Contract
        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            log.error("Error in HTTP handler", cause);
            ctx.close();
        }

        private HttpRequest createRequestContext(String requestId,
                                                 HttpMethod method,
                                                 FullHttpRequest request,
                                                 RequestTarget target) {
            var headers = Headers.headers(fieldMap(request.headers()));
            // #2310: the chunked trailer section; the aggregator leaves it empty for a request that sent none
            var trailers = Headers.trailers(fieldMap(request.trailingHeaders()));
            // Read body
            var content = request.content();
            var body = new byte[content.readableBytes()];

            content.readBytes(body);

            return new NettyRequestContext(requestId,
                                           method,
                                           target.path(),
                                           headers,
                                           target.queryParams(),
                                           body,
                                           trailers);
        }

        private static Map<String, List<String>> fieldMap(HttpHeaders fields) {
            // #2310: values of names that differ only in case merge into one list, in arrival order (the list holds the order)
            var fieldMap = new LinkedHashMap<String, List<String>>();

            for (var entry : fields) {
                fieldMap.computeIfAbsent(entry.getKey().toLowerCase(Locale.ROOT),
                                         _ -> new ArrayList<>())
                        .add(entry.getValue());
            }

            return fieldMap;
        }
    }

    /// #2184: the request path exactly as sent, without the query. Netty's handshake compares the raw URI, so
    /// endpoints are matched in the same form: `/ws/%61` is not `/ws/a`.
    private static String rawPath(String uri) {
        var query = uri.indexOf('?');

        return query < 0
               ? uri
               : uri.substring(0, query);
    }

    /// WebSocket state stored per channel.
    private record WebSocketState(WebSocketHandler handler, NettyWebSocketSession session) {}

    private record NettyRequestContext(String requestId,
                                       HttpMethod method,
                                       String path,
                                       Headers headers,
                                       QueryParams queryParams,
                                       byte[] body,
                                       Headers trailers) implements HttpRequest {}

    static class NettyResponseWriter implements ResponseWriter {
        private final ChannelHandlerContext ctx;
        private final String requestId;
        private final boolean keepAlive;
        private final Runnable onWritten;
        /// The response ends the connection after a short linger (see [RequestGate#lingerClose]): a refusal sent while the
        /// client may still be sending its body. Such a response says `Connection: close`.
        private final boolean lingerClose;
        private final ResponseSequence sequence;
        private final ResponseSequence.Slot slot;
        private final io.netty.handler.codec.http.HttpHeaders responseHeaders;
        private final Promise<Unit> flushed = Promise.promise();

        private final java.util.concurrent.atomic.AtomicBoolean written = new java.util.concurrent.atomic.AtomicBoolean(false);

        /// `onWritten` runs once, when the response write completes (succeeded or failed).
        NettyResponseWriter(ChannelHandlerContext ctx, String requestId, boolean keepAlive, Runnable onWritten) {
            this(ctx, requestId, keepAlive, onWritten, false);
        }

        NettyResponseWriter(ChannelHandlerContext ctx,
                            String requestId,
                            boolean keepAlive,
                            Runnable onWritten,
                            boolean lingerClose) {
            this.ctx = ctx;
            this.requestId = requestId;
            this.keepAlive = keepAlive;
            this.onWritten = onWritten;
            this.lingerClose = lingerClose;
            this.sequence = ResponseSequence.responseSequence(ctx.channel());
            this.slot = sequence.reserve();
            this.responseHeaders = new DefaultHttpHeaders();
        }

        @Override
        public ResponseWriter header(String name, String value) {
            responseHeaders.set(name, value);

            return this;
        }

        @Contract
        @Override
        public void write(HttpStatus status, byte[] body, ContentType contentType) {
            writeAsync(status, body, contentType).onFailure(cause -> log.debug("HTTP/1.1 response for request {} was not delivered: {}",
                                                                               requestId,
                                                                               cause.message()));
        }

        /// #2310: a response that cannot be built (a content type that throws, a header value Netty refuses) is answered
        /// `500` with the server's own headers only, and the returned promise fails with the cause; before, the
        /// `written` flag was already set, the error path wrote nothing, and the request hung. The same guard as the
        /// HTTP/3 writer's, minus the stream reset: an HTTP/1.1 response that fails to flush fails the promise, and a
        /// non-keep-alive connection is closed as before.
        @Override
        public Promise<Unit> writeAsync(HttpStatus status, byte[] body, ContentType contentType) {
            if (!written.compareAndSet(false, true)) {
                return flushed;
            }

            return Result.lift(Causes::fromThrowable, () -> response(status, body, contentType, responseHeaders)).fold(this::answerInternalError,
                                                                                                                       this::send);
        }

        private FullHttpResponse response(HttpStatus status,
                                          byte[] body,
                                          ContentType contentType,
                                          HttpHeaders extraHeaders) {
            var response = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1,
                                                       HttpResponseStatus.valueOf(status.code()),
                                                       Unpooled.wrappedBuffer(body));

            response.headers().set(HttpHeaderNames.CONTENT_TYPE, contentType.headerText());
            response.headers().set(HttpHeaderNames.CONTENT_LENGTH, body.length);
            response.headers().set(X_REQUEST_ID, requestId);
            if (keepAlive) {
                response.headers().set(HttpHeaderNames.CONNECTION, HttpHeaderValues.KEEP_ALIVE);
            } else {
                // #2407: a response that ends the connection says so, whether it answers a Connection: close request or a refusal.
                response.headers().set(HttpHeaderNames.CONNECTION, HttpHeaderValues.CLOSE);
            }

            if (extraHeaders.contains(X_REQUEST_ID)) {
                response.headers().remove(X_REQUEST_ID);
            }
            // #2984: the typed ContentType argument is the one Content-Type; a handler-set copy is dropped, not added twice.
            // copy(): the 500 path re-enters with the read-only EmptyHttpHeaders.INSTANCE, whose remove throws; pinned by
            // Http1ResponseFailureTest#failureBeforeTheResponseIsSent_isAnswered500_promptly.
            // #2407: the server's Connection value is the only one; a handler-set copy would repeat the header and could contradict it.
            response.headers()
                    .add(extraHeaders.copy().remove(HttpHeaderNames.CONTENT_TYPE).remove(HttpHeaderNames.CONNECTION));

            return response;
        }

        private Promise<Unit> answerInternalError(Cause cause) {
            log.error("Failed to build HTTP/1.1 response for request {}, answering 500: {}", requestId, cause.message());
            // the promise fails first: the 500's own write may complete it synchronously on the event loop
            flushed.fail(cause);
            var body = "{\"error\":\"Internal Server Error\"}".getBytes(StandardCharsets.UTF_8);

            return send(response(HttpStatus.INTERNAL_SERVER_ERROR,
                                 body,
                                 CommonContentType.APPLICATION_JSON,
                                 EmptyHttpHeaders.INSTANCE));
        }

        /// The response is written when its turn comes (see [ResponseSequence]), not when it is finished: the returned promise
        /// completes with the write.
        private Promise<Unit> send(FullHttpResponse response) {
            sequence.complete(slot, () -> write(response, false), lingerClose || !keepAlive);

            return flushed;
        }

        /// Bounds the wait for this response: unanswered when the sequence's timeout passes, it is answered 504 in its place.
        @Contract
        void guard() {
            sequence.guard(slot, this::expire);
        }

        /// The handler did not answer in time: 504 in this request's place, and the connection closes once the earlier
        /// responses have been written. A handler that answers later finds the request already answered.
        @Contract
        private void expire() {
            if (written.compareAndSet(false, true)) {
                log.warn("Request {} was not answered in time, answering 504", requestId);
                var timedOut = response(HttpStatus.GATEWAY_TIMEOUT,
                                        "{\"error\":\"Gateway Timeout\"}".getBytes(StandardCharsets.UTF_8),
                                        CommonContentType.APPLICATION_JSON,
                                        EmptyHttpHeaders.INSTANCE);

                timedOut.headers().set(HttpHeaderNames.CONNECTION, HttpHeaderValues.CLOSE);
                sequence.complete(slot, () -> write(timedOut, true), true);
            }
        }

        private void write(FullHttpResponse response, boolean closeAfter) {
            var future = ctx.writeAndFlush(response);

            future.addListener(_ -> onWritten.run());
            if (lingerClose) {
                future.addListener(_ -> RequestGate.lingerClose(ctx.channel()));
            } else if (closeAfter || !keepAlive) {
                future.addListener(ChannelFutureListener.CLOSE);
            }

            future.addListener((ChannelFuture result) -> {
                if (result.isSuccess()) {
                    flushed.succeed(Unit.unit());
                } else {
                    flushed.fail(Causes.fromThrowable(result.cause()));
                }
            });
        }
    }

    private static class NettyWebSocketSession implements WebSocketSession {
        private final Channel channel;
        private final String id;

        NettyWebSocketSession(Channel channel) {
            this.channel = channel;
            this.id = IdGenerator.generate("ws");
        }

        @Override
        public String id() {
            return id;
        }

        @Contract
        @Override
        public void send(String text) {
            if (channel.isActive()) {
                channel.writeAndFlush(new TextWebSocketFrame(text));
            }
        }

        @Contract
        @Override
        public void send(byte[] binary) {
            if (channel.isActive()) {
                channel.writeAndFlush(new BinaryWebSocketFrame(Unpooled.wrappedBuffer(binary)));
            }
        }

        @Contract
        @Override
        public void close() {
            if (channel.isActive()) {
                channel.writeAndFlush(new CloseWebSocketFrame()).addListener(ChannelFutureListener.CLOSE);
            }
        }

        @Override
        public boolean isOpen() {
            return channel.isActive();
        }
    }
}
