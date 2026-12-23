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
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Supplier;

import org.pragmatica.http.CommonContentType;
import org.pragmatica.http.ContentType;
import org.pragmatica.http.Headers;
import org.pragmatica.http.HttpMethod;
import org.pragmatica.http.HttpRequest;
import org.pragmatica.http.HttpStatus;
import org.pragmatica.http.QueryParams;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.utility.IdGenerator;

import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.ChannelInputShutdownReadComplete;
import io.netty.channel.socket.nio.NioDatagramChannel;
import io.netty.handler.codec.http3.DefaultHttp3DataFrame;
import io.netty.handler.codec.http3.DefaultHttp3HeadersFrame;
import io.netty.handler.codec.http3.Http3;
import io.netty.handler.codec.http3.Http3DataFrame;
import io.netty.handler.codec.http3.Http3ErrorCode;
import io.netty.handler.codec.http3.Http3Headers;
import io.netty.handler.codec.http3.Http3HeadersFrame;
import io.netty.handler.codec.http3.Http3RequestStreamInboundHandler;
import io.netty.handler.codec.http3.Http3ServerConnectionHandler;
import io.netty.handler.codec.quic.InsecureQuicTokenHandler;
import io.netty.handler.codec.quic.QuicChannel;
import io.netty.handler.codec.quic.QuicSslContext;
import io.netty.handler.codec.quic.QuicStreamChannel;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.concurrent.Future;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;
import static org.pragmatica.lang.Promise.resolved;


/// HTTP/3 server implementation using Netty QUIC transport.
///
/// Binds a UDP socket and handles HTTP/3 requests over QUIC,
/// converting them to the same [HttpRequest]/[ResponseWriter]
/// interface used by the HTTP/1.1 server.
final class Http3Server {
    private static final Logger log = LoggerFactory.getLogger(Http3Server.class);
    /// The QUIC idle timeout the server negotiates. The connection's keepalive interval while a response is owed derives
    /// from it ([OwedResponses], #4072).
    private static final TimeSpan QUIC_IDLE_TIMEOUT = TimeSpan.timeSpan(5).seconds();

    private final int port;
    private final Option<EventLoopGroup> workerGroup;
    private final Option<Channel> serverChannel;
    private final boolean ownsGroup;
    private final StopOnce stopOnce = new StopOnce();

    private Http3Server(int port,
                        Option<EventLoopGroup> workerGroup,
                        Option<Channel> serverChannel,
                        boolean ownsGroup) {
        this.port = port;
        this.workerGroup = workerGroup;
        this.serverChannel = serverChannel;
        this.ownsGroup = ownsGroup;
    }

    int port() {
        return port;
    }

    /// #1612: the same dependent, bounded chain as [NettyHttpServer#stop()] — the datagram channel close is
    /// bounded, then an owned group is shut down with no quiet period (see [ServerShutdown]) and awaited,
    /// bounded, and the first failure is reported typed. A shared group belongs to its owner and is left
    /// running. Before #1612 this already waited for termination, but unbounded, with the default quiet
    /// period, and reporting success whatever the outcome.
    ///
    /// #4356: the server is stopped once; every later call returns the outcome of the first (see [StopOnce]).
    Promise<Unit> stop() {
        return stopOnce.stop(this::closeAndTerminate);
    }

    private Promise<Unit> closeAndTerminate() {
        log.info("Stopping HTTP/3 server on port {}", port);

        return serverChannel.map(ServerShutdown::closed)
                            .or(Promise.unitPromise())
                            .fold(this::shutdownGroupThen);
    }

    /// Package-private for the #1612 stop tests: the owned group and the datagram channel, to wedge the channel's
    /// loop or confirm termination.
    Option<EventLoopGroup> workerGroup() {
        return workerGroup;
    }

    Option<Channel> serverChannel() {
        return serverChannel;
    }

    private Promise<Unit> shutdownGroupThen(Result<Unit> closeOutcome) {
        return shutdownOwnedGroup().fold(groupOutcome -> resolved(closeOutcome.flatMap(_ -> groupOutcome)))
                                 .onSuccessRun(() -> log.info("HTTP/3 server on port {} stopped", port))
                                 .onFailure(cause -> log.warn("HTTP/3 server on port {} did not stop cleanly: {}",
                                                              port,
                                                              cause.message()));
    }

    private Promise<Unit> shutdownOwnedGroup() {
        return ownsGroup
               ? workerGroup.map(ServerShutdown::terminated)
                            .or(Promise.unitPromise())
               : Promise.unitPromise();
    }

    /// Create and start an HTTP/3 server with its own event loop group.
    static Promise<Http3Server> create(HttpServerConfig config,
                                       LiveTls<QuicSslContext> liveTls,
                                       BiConsumer<HttpRequest, ResponseWriter> handler) {
        var group = new MultiThreadIoEventLoopGroup(NioIoHandler.newFactory());

        return bind(config, liveTls, handler, group, true);
    }

    /// Create and start an HTTP/3 server using an externally managed event loop group.
    static Promise<Http3Server> createShared(HttpServerConfig config,
                                             LiveTls<QuicSslContext> liveTls,
                                             BiConsumer<HttpRequest, ResponseWriter> handler,
                                             EventLoopGroup workerGroup) {
        return bind(config, liveTls, handler, workerGroup, false);
    }

    /// Package-private so the #1612 tests can pass an owned group and check its termination at the moment a
    /// failed create reports.
    static Promise<Http3Server> bind(HttpServerConfig config,
                                     LiveTls<QuicSslContext> liveTls,
                                     BiConsumer<HttpRequest, ResponseWriter> handler,
                                     EventLoopGroup group,
                                     boolean ownsGroup) {
        return bind(config, liveTls, handler, group, ownsGroup, none());
    }

    /// #2310 test seam: `streamWriteInterceptor` supplies, per request stream, a handler installed between the HTTP/3
    /// frame codec and the request handler, so a test can fail a response frame write the way a transport failure
    /// would. Production passes none.
    ///
    /// #2032: the engine provider reads `liveTls` once per NEW connection (Netty's server codec calls it for each
    /// connection it accepts), so a [LiveTls#swap] reaches every later connection while open ones keep their engine.
    @SuppressWarnings("JBCT-UTIL-01")
    static Promise<Http3Server> bind(HttpServerConfig config,
                                     LiveTls<QuicSslContext> liveTls,
                                     BiConsumer<HttpRequest, ResponseWriter> handler,
                                     EventLoopGroup group,
                                     boolean ownsGroup,
                                     Option<Supplier<ChannelHandler>> streamWriteInterceptor) {
        var codec = Http3.newQuicServerCodecBuilder()
                         .sslEngineProvider(quic -> liveTls.current()
                                                           .newEngine(quic.alloc()))
                         .maxIdleTimeout(QUIC_IDLE_TIMEOUT.millis(),
                                         TimeUnit.MILLISECONDS)
                         .initialMaxData(10_000_000)
                         .initialMaxStreamDataBidirectionalLocal(1_000_000)
                         .initialMaxStreamDataBidirectionalRemote(1_000_000)
                         .initialMaxStreamsBidirectional(100)
                         .tokenHandler(InsecureQuicTokenHandler.INSTANCE)
                         .handler(new QuicConnectionInitializer(handler, config, streamWriteInterceptor))
                         .build();
        var bootstrap = new Bootstrap().group(group).channel(NioDatagramChannel.class).handler(codec);

        return config.bindAddress()
                     .fold(cause -> bindHostRefused(config, cause, group, ownsGroup),
                           address -> bindTo(address, bootstrap, config, group, ownsGroup));
    }

    private static Promise<Http3Server> bindTo(InetSocketAddress address,
                                               Bootstrap bootstrap,
                                               HttpServerConfig config,
                                               EventLoopGroup group,
                                               boolean ownsGroup) {
        return Promise.promise(promise -> bootstrap.bind(address)
                                                   .addListener(future -> onBind(config,
                                                                                 promise,
                                                                                 future,
                                                                                 group,
                                                                                 ownsGroup)));
    }

    /// #2180: see [NettyHttpServer]: a bind host that does not resolve refuses startup, the owned group is released
    /// before the failure is reported.
    private static Promise<Http3Server> bindHostRefused(HttpServerConfig config,
                                                        Cause cause,
                                                        EventLoopGroup group,
                                                        boolean ownsGroup) {
        log.error("HTTP/3 server '{}' will not start: {}", config.name(), cause.message());

        return releaseGroupOnBindFailure(ownsGroup, group).fold(_ -> cause.promise());
    }

    @SuppressWarnings("JBCT-PAT-01")  // Netty future callback
    private static void onBind(HttpServerConfig config,
                               Promise<Http3Server> promise,
                               io.netty.util.concurrent.Future<? super Void> future,
                               EventLoopGroup group,
                               boolean ownsGroup) {
        if (future.isSuccess()) {
            var channel = ((io.netty.channel.ChannelFuture) future).channel();
            // #2867: the bound port, as NettyHttpServer reports it: with port 0 the OS-assigned one
            var boundPort = ((InetSocketAddress) channel.localAddress()).getPort();

            log.info("HTTP/3 QUIC server '{}' started on port {}", config.name(), boundPort);
            promise.succeed(new Http3Server(boundPort, Option.option(group), Option.option(channel), ownsGroup));
        } else {
            // #1612: the group this create made is terminated (bounded) BEFORE the failure is reported; the bind
            // failure is what the create reports, and a termination failure is only logged.
            var bindFailed = new HttpServerError.BindFailed(config.port(), future.cause(), config.bindHost());

            releaseGroupOnBindFailure(ownsGroup, group).onResultRun(() -> promise.fail(bindFailed));
        }
    }

    private static Promise<Unit> releaseGroupOnBindFailure(boolean ownsGroup, EventLoopGroup group) {
        return ownsGroup
               ? ServerShutdown.terminated(group).onFailure(cause -> log.warn("HTTP/3 server event loop did not terminate after a failed bind: {}",
                                                                              cause.message()))
               : Promise.unitPromise();
    }

    /// Initializer for each new QUIC connection.
    /// Adds [Http3ServerConnectionHandler] which manages HTTP/3 streams.
    private static class QuicConnectionInitializer extends ChannelInitializer<QuicChannel> {
        private final BiConsumer<HttpRequest, ResponseWriter> handler;
        private final HttpServerConfig config;
        private final Option<Supplier<ChannelHandler>> streamWriteInterceptor;

        QuicConnectionInitializer(BiConsumer<HttpRequest, ResponseWriter> handler,
                                  HttpServerConfig config,
                                  Option<Supplier<ChannelHandler>> streamWriteInterceptor) {
            this.handler = handler;
            this.config = config;
            this.streamWriteInterceptor = streamWriteInterceptor;
        }

        @Contract
        @Override
        protected void initChannel(QuicChannel ch) {
            ch.pipeline()
              .addLast(new Http3ServerConnectionHandler(new Http3StreamInitializer(handler,
                                                                                   config,
                                                                                   streamWriteInterceptor,
                                                                                   OwedResponses.owedResponses(ch,
                                                                                                               QUIC_IDLE_TIMEOUT))));
        }
    }

    /// Initializer for each new HTTP/3 request stream.
    /// Creates a fresh [Http3RequestHandler] per stream (no shared state). Typed on [Channel], not [QuicStreamChannel],
    /// because it needs nothing QUIC-specific; package-private so a test can install it on an `EmbeddedChannel` and pin
    /// that the server's config reaches each stream.
    static class Http3StreamInitializer extends ChannelInitializer<Channel> {
        private final BiConsumer<HttpRequest, ResponseWriter> handler;
        private final HttpServerConfig config;
        private final Option<Supplier<ChannelHandler>> streamWriteInterceptor;
        private final OwedResponses owedResponses;

        Http3StreamInitializer(BiConsumer<HttpRequest, ResponseWriter> handler,
                               HttpServerConfig config,
                               Option<Supplier<ChannelHandler>> streamWriteInterceptor) {
            this(handler, config, streamWriteInterceptor, OwedResponses.NONE);
        }

        Http3StreamInitializer(BiConsumer<HttpRequest, ResponseWriter> handler,
                               HttpServerConfig config,
                               Option<Supplier<ChannelHandler>> streamWriteInterceptor,
                               OwedResponses owedResponses) {
            this.handler = handler;
            this.config = config;
            this.streamWriteInterceptor = streamWriteInterceptor;
            this.owedResponses = owedResponses;
        }

        /// #2386: the frame-boundary guard goes first, ahead of Netty's frame codec, so it sees the stream's bytes.
        /// #2746: the [QuicStreamFinisher] goes ahead of the codec too (behind the guard, which handles no writes), so the
        /// response's last bytes carry the stream's `FIN`.
        @Contract
        @Override
        protected void initChannel(Channel ch) {
            ch.pipeline().addFirst(QuicStreamFinisher.INSTANCE);
            ch.pipeline().addFirst(new Http3FrameBoundaryGuard());
            streamWriteInterceptor.onPresent(interceptor -> ch.pipeline()
                                                              .addLast(interceptor.get()));
            ch.pipeline().addLast(Http3RequestHandler.http3RequestHandler(config, handler, owedResponses));
        }
    }

    /// Per-stream HTTP/3 request handler.
    ///
    /// Accumulates headers and data frames, then dispatches
    /// to the shared request handler when input closes.
    /// Each stream gets its own instance — no @Sharable needed.
    ///
    /// A stream that breaks HTTP/3 framing is never dispatched, not even its valid prefix (#2386): see
    /// [#exceptionCaught] and [#userEventTriggered].
    ///
    /// A body over `maxContentLength` is answered 413 as soon as it crosses the limit and is never dispatched
    /// (I1: it was cut to the limit and dispatched as if complete). The trailer section, when the client sends one, is
    /// delivered as [HttpRequest#trailers()] (#2310).
    /// The body buffer is released on every exit: dispatch,
    /// rejection, a stream that closes without headers, and a stream torn down before its input closed.
    ///
    /// I3/F6: the same two bounds as HTTP/1.1. IDLE: a body that delivers no frame for `readTimeout` (QUIC's own 5 s
    /// idle covers only a silent CONNECTION, not one silent stream among busy ones). RATE: a body arriving below
    /// `bodyRateLimit` once its grace has passed, which is what bounds a client trickling a byte every few seconds.
    /// Either answers 408, resets the stream's input and never dispatches. A slow upload above the minimum rate
    /// completes however long it takes.
    ///
    /// A streamed request ([Disposition.Stream]) is never buffered: its DATA frames go to the route's [BodySink] one at a
    /// time (see [BodyStream]) under the same bounds, and when its input ends the sink gets the request (head and
    /// trailers, empty body) and its response. A refusal is answered as above and aborts the sink (413:
    /// [BodySink.Ended#TOO_LARGE]; 408: [BodySink.Ended#TIMED_OUT]); an undecodable target is answered 400 and a framing
    /// error closes the stream, both aborting it [BodySink.Ended#MALFORMED]; a stream torn down first aborts it
    /// [BodySink.Ended#DISCONNECTED]. A failed `accept` hands the sink its response and then resets the stream's input.
    /// While the stream waits for its sink, the body's idle and rate bounds are held ([BodyGuard#hold]); a sink that does
    /// not accept within the stall bound (the route's idle bound, else the read timeout) is answered 503 with
    /// `Retry-After` and aborted [BodySink.Ended#STALLED].
    ///
    /// Package-private so the server-level tests can drive it in an `EmbeddedChannel`.
    static class Http3RequestHandler extends Http3RequestStreamInboundHandler {
        private static final Logger log = LoggerFactory.getLogger(Http3RequestHandler.class);
        private static final TimeSpan NO_BOUND = TimeSpan.timeSpan(0).millis();
        private static final Cause MISSING_METHOD = Causes.cause("Missing :method pseudo-header");

        private final BiConsumer<HttpRequest, ResponseWriter> handler;
        private final RequestClassifier classifier;
        private final TimeSpan readTimeout;
        private final BodyRateLimit bodyRateLimit;
        private final OwedResponses owedResponses;
        /// The response this stream owes, from its HEADERS frame until it is answered, reset, cancelled or removed (#4072).
        private OwedResponses.Owed owed = OwedResponses.Owed.NONE;
        private Http3HeadersFrame headersFrame;
        /// The request's method, parsed from `headersFrame` before the request is classified; no request is built without it.
        private HttpMethod method;
        private Option<Http3HeadersFrame> trailersFrame = Option.none();
        private ByteBuf bodyData;
        private boolean rejected;
        private Option<BodyGuard> guard = none();
        /// The body of a streamed request ([Disposition.Stream]) on its way to the sink; empty for an aggregated one.
        private Option<Streamed> stream = none();

        Http3RequestHandler(BiConsumer<HttpRequest, ResponseWriter> handler,
                            int maxContentLength,
                            TimeSpan readTimeout,
                            BodyRateLimit bodyRateLimit) {
            this(handler, RequestClassifier.aggregateAll(maxContentLength), readTimeout, bodyRateLimit);
        }

        Http3RequestHandler(BiConsumer<HttpRequest, ResponseWriter> handler,
                            RequestClassifier classifier,
                            TimeSpan readTimeout,
                            BodyRateLimit bodyRateLimit) {
            this(handler, classifier, readTimeout, bodyRateLimit, OwedResponses.NONE);
        }

        Http3RequestHandler(BiConsumer<HttpRequest, ResponseWriter> handler,
                            RequestClassifier classifier,
                            TimeSpan readTimeout,
                            BodyRateLimit bodyRateLimit,
                            OwedResponses owedResponses) {
            this.handler = handler;
            this.classifier = classifier;
            this.readTimeout = readTimeout;
            this.bodyRateLimit = bodyRateLimit;
            this.owedResponses = owedResponses;
        }

        /// The handler every request stream gets: the server's configured classifier, read timeout and minimum body
        /// rate. Package-private so a test can pin that the configured values, not defaults, reach the stream.
        static Http3RequestHandler http3RequestHandler(HttpServerConfig config,
                                                       BiConsumer<HttpRequest, ResponseWriter> handler) {
            return http3RequestHandler(config, handler, OwedResponses.NONE);
        }

        /// The same, for a connection that keeps itself alive while a stream's response is owed (#4072).
        static Http3RequestHandler http3RequestHandler(HttpServerConfig config,
                                                       BiConsumer<HttpRequest, ResponseWriter> handler,
                                                       OwedResponses owedResponses) {
            return new Http3RequestHandler(handler,
                                           config.effectiveClassifier(),
                                           config.readTimeout(),
                                           config.bodyRateLimit(),
                                           owedResponses);
        }

        /// #2310: the first HEADERS frame is the header section; one after it is the trailer section (RFC 9114
        /// §4.1). Netty's request-stream validation refuses any HEADERS frame after the trailers, and its trailer
        /// decoding refuses pseudo-header fields and a section over SETTINGS_MAX_FIELD_SECTION_SIZE.
        ///
        /// The first one is classified here, before any body frame is read: a rejected request is answered at once and
        /// its input reset, and an admitted one is bounded by what the classifier said (size, idle, minimum rate,
        /// duration).
        @Contract
        @Override
        protected void channelRead(ChannelHandlerContext ctx, Http3HeadersFrame frame) {
            if (headersFrame == null) {
                headersFrame = frame;
                owed = owedResponses.owe();
                methodOf(frame.headers()).onSuccess(parsed -> classify(ctx, parsed))
                        .onFailure(cause -> rejectMethod(ctx, cause));
            } else {
                trailersFrame = some(frame);
            }
        }

        /// #3679: the method comes from the `:method` pseudo-header, parsed by the one parser every transport uses
        /// ([HttpMethod#httpMethod]). An absent pseudo-header is a malformed request (RFC 9114 §4.3.1).
        private static Result<HttpMethod> methodOf(Http3Headers h3Headers) {
            return Option.option(h3Headers.method())
                         .map(CharSequence::toString)
                         .toResult(MISSING_METHOD)
                         .flatMap(HttpMethod::httpMethod);
        }

        /// #3679: a method the server does not recognize is answered 501 (RFC 9110 §15.6.2), an absent one 400, on the
        /// head: before the classifier (routing and authorization by head) and before any handler. The response does not
        /// echo the method.
        private void rejectMethod(ChannelHandlerContext ctx, Cause cause) {
            log.debug("Rejecting HTTP/3 request: {}", cause.message());
            if (cause instanceof HttpMethod.UnknownMethod) {
                reject(ctx, HttpStatus.NOT_IMPLEMENTED, "Method not implemented");
            } else {
                reject(ctx, HttpStatus.BAD_REQUEST, "Missing request method");
            }
        }

        private void classify(ChannelHandlerContext ctx, HttpMethod parsed) {
            method = parsed;
            switch (classifier.classify(headRequest())) {
                case Disposition.Reject reject -> rejectWith(ctx, reject.respond());
                case Disposition.Aggregate aggregate -> admit(ctx, aggregate);
                case Disposition.Stream streamed -> beginStream(ctx, streamed);
            }
        }

        private void admit(ChannelHandlerContext ctx, Disposition.Aggregate aggregate) {
            var bounds = aggregate.bounds();
            var started = BodyGuard.start(ctx.executor(),
                                          aggregate.maxBytes(),
                                          bounds.map(BodyBounds::idle).or(readTimeout),
                                          bounds.map(BodyBounds::rate).or(bodyRateLimit),
                                          bounds.map(BodyBounds::maxDuration).or(NO_BOUND),
                                          aggregate.release(),
                                          reason -> onRefused(ctx, reason, aggregate.maxBytes()));

            guard = some(started);
            started.refuseIfDeclaredTooLarge(declaredLength());
        }

        /// A streamed request's sink, and its body on the way to it.
        private record Streamed(BodySink sink, BodyStream body) {}

        /// Streams the body to the sink, frame by frame, under the same bounds as an aggregated one. Reading the stream
        /// stops while a frame waits or is being accepted, so QUIC stops granting the client stream credit: the server
        /// holds at most the stream's flow-control window. A target that cannot be decoded is answered 400 at once.
        private void beginStream(ChannelHandlerContext ctx, Disposition.Stream streamed) {
            var sink = streamed.sink();

            if (RequestTarget.requestTarget(targetOf(headersFrame.headers())).isFailure()) {
                sink.abort(BodySink.Ended.MALFORMED);
                reject(ctx, HttpStatus.BAD_REQUEST, "Malformed request target");

                return;
            }

            var bounds = streamed.bounds();

            stream = some(new Streamed(sink,
                                       BodyStream.bodyStream(ctx.executor(),
                                                             ctx.channel(),
                                                             sink,
                                                             cause -> rejectWith(ctx, writer -> sink.fail(cause, writer)),
                                                             BodyStream.Pacing.pacing(this::holdGuard,
                                                                                      this::resumeGuard,
                                                                                      bounds.map(BodyBounds::idle)
                                                                                            .or(readTimeout),
                                                                                      () -> onStalled(ctx)))));
            var started = BodyGuard.start(ctx.executor(),
                                          streamed.maxBytes(),
                                          bounds.map(BodyBounds::idle).or(readTimeout),
                                          bounds.map(BodyBounds::rate).or(bodyRateLimit),
                                          bounds.map(BodyBounds::maxDuration).or(NO_BOUND),
                                          () -> {},
                                          reason -> onRefused(ctx, reason, streamed.maxBytes()));

            guard = some(started);
            started.refuseIfDeclaredTooLarge(declaredLength());
        }

        /// The stream stopped reading to wait for its sink: the client's idle and rate bounds stop with it.
        private void holdGuard() {
            guard.onPresent(BodyGuard::hold);
        }

        private void resumeGuard() {
            guard.onPresent(BodyGuard::resume);
        }

        /// The sink stalled past the bound (the route's idle bound, else the read timeout): 503, retryable, and the sink
        /// is aborted [BodySink.Ended#STALLED] once its outstanding `accept` resolves.
        private void onStalled(ChannelHandlerContext ctx) {
            if (!rejected) {
                log.debug("HTTP/3 streamed request body: the sink stalled");
                stream.onPresent(streamed -> rejectStalled(ctx, streamed));
            }
        }

        private void rejectStalled(ChannelHandlerContext ctx, Streamed streamed) {
            var pacing = streamed.body().pacing();

            endStream(BodySink.Ended.STALLED);
            rejectWith(ctx, pacing::answerStalled);
        }

        /// The server ends the streamed request: the sink is aborted with `cause` (after its outstanding `accept`).
        private void endStream(Cause cause) {
            stream.onPresent(streamed -> streamed.body()
                                                 .abort(cause));
        }

        /// The whole body arrived and was accepted: the sink gets the request (head and trailers, empty body) and its
        /// response.
        private void complete(ChannelHandlerContext ctx, BodySink sink) {
            var requestId = IdGenerator.generate("req");
            var trailers = Headers.trailers(trailersFrame.map(frame -> extractHeaders(frame.headers())).or(Map.of()));

            sink.complete(requestOf(requestId,
                                    RequestTarget.lenientTarget(targetOf(headersFrame.headers())),
                                    new byte[0],
                                    trailers),
                          new Http3ResponseWriter(ctx, requestId, owed));
        }

        private long declaredLength() {
            return Option.option(headersFrame.headers().get("content-length"))
                         .flatMap(value -> Result.lift(Causes::fromThrowable,
                                                       () -> Long.parseLong(value.toString().strip()))
                                                 .option())
                         .or(-1L);
        }

        private void stopTimers() {
            guard.onPresent(BodyGuard::stop);
            guard = none();
        }

        @Contract
        @Override
        protected void channelRead(ChannelHandlerContext ctx, Http3DataFrame dataFrame) {
            if (!rejected && guard.map(active -> active.onBytes(dataFrame.content().readableBytes())).or(true)) {
                stream.apply(() -> appendAndRelease(dataFrame),
                             streamed -> streamed.body()
                                                 .offer(dataFrame.content()));
            } else {
                ReferenceCountUtil.release(dataFrame);
            }
        }

        private void appendAndRelease(Http3DataFrame dataFrame) {
            appendData(dataFrame.content());
            ReferenceCountUtil.release(dataFrame);
        }

        @Contract
        @Override
        protected void channelInputClosed(ChannelHandlerContext ctx) {
            stopTimers();
        }

        /// #2386: dispatch waits for [ChannelInputShutdownReadComplete], the event after the input-shutdown one. Netty's
        /// request-stream validation checks the body against `content-length` only when the input ends, and on a
        /// mismatch raises the error and withholds this event; dispatching on input shutdown came before that check.
        @Contract
        @Override
        public void userEventTriggered(ChannelHandlerContext ctx, Object evt) throws Exception {
            if (evt == ChannelInputShutdownReadComplete.INSTANCE) {
                inputComplete(ctx);
            }

            super.userEventTriggered(ctx, evt);
        }

        private void inputComplete(ChannelHandlerContext ctx) {
            if (headersFrame == null || rejected) {
                releaseBody();

                return;
            }

            stream.apply(() -> dispatch(ctx),
                         streamed -> streamed.body()
                                             .end(() -> complete(ctx,
                                                                 streamed.sink())));
        }

        @Contract
        @Override
        public void handlerRemoved(ChannelHandlerContext ctx) {
            stopTimers();
            releaseBody();
            endStream(BodySink.Ended.DISCONNECTED);
            owed.release();
        }

        private void dispatch(ChannelHandlerContext ctx) {
            var requestId = IdGenerator.generate("req");
            var responseWriter = new Http3ResponseWriter(ctx, requestId, owed);
            var target = RequestTarget.requestTarget(targetOf(headersFrame.headers()));

            if (target.isFailure()) {
                rejectMalformedTarget(responseWriter, requestId, target);
            } else {
                dispatchRequest(requestId, responseWriter, target.unwrap());
            }
        }

        @SuppressWarnings({"JBCT-PAT-01", "JBCT-EX-01"})  // Netty handler boundary: must catch exceptions to send error response
        private void dispatchRequest(String requestId, Http3ResponseWriter responseWriter, RequestTarget target) {
            // #2310: building the request (headers, request trailers, body) is inside the guard too, so a failure there
            // is answered 500 instead of closing the stream from exceptionCaught
            try {
                handler.accept(buildRequestContext(requestId, target), responseWriter);
            } catch (Exception e) {
                log.error("Error handling HTTP/3 request {}", requestId, e);
                responseWriter.error(HttpStatus.INTERNAL_SERVER_ERROR, "Internal Server Error");
            }
        }

        /// #2419: the request target is decoded by the same function as on HTTP/1.1 (`RequestTarget`), and one whose
        /// percent-escapes cannot be decoded is answered 400 there too; the buffered body is released unread.
        private void rejectMalformedTarget(Http3ResponseWriter responseWriter,
                                           String requestId,
                                           Result<RequestTarget> target) {
            target.onFailure(cause -> log.debug("Rejecting HTTP/3 request {} with 400: {}", requestId, cause.message()));
            releaseBody();
            responseWriter.error(HttpStatus.BAD_REQUEST, "Malformed request target");
        }

        private static String targetOf(Http3Headers h3Headers) {
            return Option.option(h3Headers.path())
                         .map(CharSequence::toString)
                         .or("/");
        }

        /// The size limit is enforced by the [BodyGuard] before a frame is appended, so the buffer never holds more than
        /// the classifier allowed.
        private void appendData(ByteBuf content) {
            if (bodyData == null) {
                bodyData = Unpooled.buffer(content.readableBytes());
            }

            bodyData.writeBytes(content);
        }

        private void onRefused(ChannelHandlerContext ctx, BodyGuard.Refusal reason, long maxBytes) {
            guard = none();
            if (!rejected) {
                log.debug("HTTP/3 request body refused: {}", reason);
                endStream(reason == BodyGuard.Refusal.TOO_LARGE
                          ? BodySink.Ended.TOO_LARGE
                          : BodySink.Ended.TIMED_OUT);
                switch (reason) {
                    case TOO_LARGE -> reject(ctx,
                                             HttpStatus.REQUEST_ENTITY_TOO_LARGE,
                                             "Request body exceeds the " + maxBytes + "-byte limit");
                    case IDLE -> reject(ctx,
                                        HttpStatus.REQUEST_TIMEOUT,
                                        "Request body idle longer than the read timeout");
                    case DURATION -> reject(ctx,
                                            HttpStatus.REQUEST_TIMEOUT,
                                            "Request body took longer than the route's max_duration");
                    case TOO_SLOW -> reject(ctx,
                                            HttpStatus.REQUEST_TIMEOUT,
                                            "Request body arrived below the minimum rate");
                }
            }
        }

        /// Answers without dispatching, then asks the client to stop sending (RFC 9114 §4.1.1: a server that does
        /// not need the rest of the request may abort reading it, with H3_NO_ERROR, after a complete response).
        private void reject(ChannelHandlerContext ctx, HttpStatus status, String message) {
            rejectWith(ctx, writer -> writer.error(status, message));
        }

        private void rejectWith(ChannelHandlerContext ctx, Consumer<ResponseWriter> respond) {
            rejected = true;
            stopTimers();
            releaseBody();
            respond.accept(new Http3ResponseWriter(ctx, IdGenerator.generate("req"), owed));
            if (ctx.channel() instanceof QuicStreamChannel stream) {
                stream.shutdownInput(Http3ErrorCode.H3_NO_ERROR.code());
            }
        }

        /// Package-private test seam: whether a body buffer is still held (the aggregated body, or a streamed body's chunk
        /// waiting or being accepted), so a test can assert every exit released it.
        boolean holdsBodyBuffer() {
            return bodyData != null || stream.map(streamed -> streamed.body()
                                                                      .holdsBuffer())
                                             .or(false);
        }

        private void releaseBody() {
            if (bodyData != null) {
                bodyData.release();
                bodyData = null;
            }
        }

        private HttpRequest buildRequestContext(String requestId, RequestTarget target) {
            var trailers = Headers.trailers(trailersFrame.map(frame -> extractHeaders(frame.headers())).or(Map.of()));

            return requestOf(requestId, target, extractBody(), trailers);
        }

        /// The request's head: everything but a body and trailers, which have not arrived. A target that cannot be
        /// decoded is classified by its undecoded path; dispatch answers it 400 before any handler runs.
        private HttpRequest headRequest() {
            return requestOf(IdGenerator.generate("req"),
                             RequestTarget.lenientTarget(targetOf(headersFrame.headers())),
                             new byte[0],
                             Headers.trailers(Map.of()));
        }

        private HttpRequest requestOf(String requestId, RequestTarget target, byte[] body, Headers trailers) {
            var h3Headers = headersFrame.headers();
            var headerMap = extractHeaders(h3Headers);

            return new Http3RequestContext(requestId,
                                           method,
                                           target.path(),
                                           Headers.headers(headerMap),
                                           target.queryParams(),
                                           body,
                                           trailers);
        }

        private byte[] extractBody() {
            if (bodyData == null) {
                return new byte[0];
            }

            var bytes = new byte[bodyData.readableBytes()];

            bodyData.readBytes(bytes);
            releaseBody();

            return bytes;
        }

        private static Map<String, List<String>> extractHeaders(Http3Headers h3Headers) {
            var headerMap = new HashMap<String, List<String>>();

            for (var entry : h3Headers) {
                headerMap.computeIfAbsent(entry.getKey().toString().toLowerCase(Locale.ROOT),
                                          _ -> new ArrayList<>())
                         .add(entry.getValue().toString());
            }

            return headerMap;
        }

        /// #2386: Netty raises each framing or message error of the stream here, synchronously, before it drops the
        /// offending frame and so before the stream's input can end. Marking the stream rejected is what keeps its
        /// valid prefix from being dispatched: closing it is not enough, because when the bad bytes and the `FIN`
        /// arrive in one read, the transport still delivers the input-shutdown events after the close.
        @Contract
        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            rejected = true;
            endStream(BodySink.Ended.MALFORMED);
            log.error("Error in HTTP/3 handler", cause);
            ctx.close();
        }
    }

    private record Http3RequestContext(String requestId,
                                       HttpMethod method,
                                       String path,
                                       Headers headers,
                                       QueryParams queryParams,
                                       byte[] body,
                                       Headers trailers) implements HttpRequest {}

    /// HTTP/3 response writer that sends response as HTTP/3 frames.
    private static class Http3ResponseWriter implements ResponseWriter {
        /// #2386: RFC 9114 §4.2 — connection-specific fields an HTTP/3 message must not carry (`te` is allowed only in a
        /// request), lowercase.
        private static final Set<String> CONNECTION_SPECIFIC = Set.of("connection",
                                                                      "keep-alive",
                                                                      "proxy-connection",
                                                                      "transfer-encoding",
                                                                      "upgrade",
                                                                      "te");

        private final ChannelHandlerContext ctx;
        private final String requestId;
        // Thread-safe: each Http3ResponseWriter is created per-stream and accessed only from the Netty event loop thread
        private final Map<String, String> pendingHeaders = new HashMap<>();
        private final AtomicBoolean written = new AtomicBoolean(false);
        private final AtomicBoolean reset = new AtomicBoolean(false);
        private final Promise<Unit> flushed = Promise.promise();
        /// The response the request owes (#4072): released when this writer commits or resets, which is when it is answered.
        private final OwedResponses.Owed owed;

        Http3ResponseWriter(ChannelHandlerContext ctx, String requestId, OwedResponses.Owed owed) {
            this.ctx = ctx;
            this.requestId = requestId;
            this.owed = owed;
        }

        /// #2310: HTTP/3 field names are lowercase (RFC 9114 §4.2), and Netty refuses a HEADERS frame with an
        /// uppercase one. A handler's `X-Request-Id` used to fail the whole response, leaving the stream unanswered.
        ///
        /// #2386: a connection-specific field (`Connection`, `Keep-Alive`, `Proxy-Connection`, `Transfer-Encoding`,
        /// `Upgrade`, `TE`, in any case) or a name starting with `:` is dropped (RFC 9114 §4.2): a client refuses a
        /// response carrying `connection` or an unknown pseudo-header, and the pseudo-header fields are the writer's
        /// own, so an application `:status` does not replace the real one.
        @Override
        public ResponseWriter header(String name, String value) {
            var fieldName = name.toLowerCase(Locale.ROOT);

            if (CONNECTION_SPECIFIC.contains(fieldName) || fieldName.startsWith(":")) {
                log.debug("Dropping response field '{}' for request {}: not allowed in HTTP/3", name, requestId);
            } else {
                pendingHeaders.put(fieldName, value);
            }

            return this;
        }

        @Contract
        @Override
        public void write(HttpStatus status, byte[] body, ContentType contentType) {
            writeAsync(status, body, contentType);
        }

        /// #2310: a response that fails never leaves the stream to the idle timeout. Until the HEADERS frame is handed
        /// to the channel nothing is committed: a failure building it (a content type that throws, a header the codec
        /// refuses when the headers are built, such as a null value) is answered `500` with the server's own headers
        /// only. From the HEADERS write on, the response is committed: a failed frame write resets the stream with
        /// `H3_INTERNAL_ERROR`. Each failure is logged once, and the returned promise fails with it, as
        /// [NettyHttpServer]'s writer fails its flush promise. A field HTTP/3 forbids never gets this far: [#header]
        /// drops it (#2386).
        @Override
        public Promise<Unit> writeAsync(HttpStatus status, byte[] body, ContentType contentType) {
            if (!written.compareAndSet(false, true)) {
                return flushed;
            }

            return Result.lift(Causes::fromThrowable,
                               () -> responseHeaders(status, body.length, contentType, pendingHeaders)).fold(this::answerInternalError,
                                                                                                             headers -> commit(headers,
                                                                                                                               body));
        }

        private Http3Headers responseHeaders(HttpStatus status,
                                             int contentLength,
                                             ContentType contentType,
                                             Map<String, String> extraHeaders) {
            var headers = new io.netty.handler.codec.http3.DefaultHttp3Headers();

            headers.status(String.valueOf(status.code()));
            headers.set("content-type", contentType.headerText());
            headers.setInt("content-length", contentLength);
            headers.set("x-request-id", requestId);
            extraHeaders.forEach(headers::set);

            return headers;
        }

        private Promise<Unit> answerInternalError(Cause cause) {
            log.error("Failed to build HTTP/3 response for request {}, answering 500: {}", requestId, cause.message());
            var body = "{\"error\":\"Internal Server Error\"}".getBytes(StandardCharsets.UTF_8);
            // the promise fails first: the 500's own writes may complete it synchronously on the event loop
            flushed.fail(cause);

            return commit(responseHeaders(HttpStatus.INTERNAL_SERVER_ERROR,
                                          body.length,
                                          CommonContentType.APPLICATION_JSON,
                                          Map.of()),
                          body);
        }

        /// The HEADERS frame and the body, the last of them carrying a clean `FIN`: the body's DATA frame, or the HEADERS
        /// frame when the body is empty. #2746: never a FIN-only frame after them, which quiche loses for good when its
        /// loss is detected together with earlier data's ([QuicStreamFinisher]). Any failed write resets the stream
        /// instead, once.
        private Promise<Unit> commit(Http3Headers headers, byte[] body) {
            var last = body.length > 0
                       ? writeHeadersThenFinishWith(headers, body)
                       : QuicStreamFinisher.writeAndFinish(ctx, new DefaultHttp3HeadersFrame(headers));

            last.addListener(this::finishOrReset);
            owed.release();

            return flushed;
        }

        private ChannelFuture writeHeadersThenFinishWith(Http3Headers headers, byte[] body) {
            ctx.write(new DefaultHttp3HeadersFrame(headers)).addListener(this::resetOnFailure);

            return QuicStreamFinisher.writeAndFinish(ctx, new DefaultHttp3DataFrame(Unpooled.wrappedBuffer(body)));
        }

        private void resetOnFailure(Future<? super Void> future) {
            if (!future.isSuccess()) {
                reset(future.cause());
            }
        }

        private void finishOrReset(Future<? super Void> future) {
            if (!future.isSuccess()) {
                reset(future.cause());
            } else if (!reset.get()) {
                flushed.succeed(Unit.unit());
            }
        }

        private void reset(Throwable cause) {
            if (reset.compareAndSet(false, true)) {
                // WARN without a stack trace: after the commit the failure is the transport's (often a peer that
                // already went away), not the handler's; H1 does not log it at all and only fails the flush promise
                log.warn("HTTP/3 response for request {} failed after its headers were committed, resetting the stream: {}",
                         requestId,
                         cause.toString());
                ((QuicStreamChannel) ctx.channel()).shutdownOutput(Http3ErrorCode.H3_INTERNAL_ERROR.code());
                owed.release();
                flushed.fail(Causes.fromThrowable(cause));
            }
        }
    }
}
