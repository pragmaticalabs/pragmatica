/*
 *  Copyright (c) 2022-2025 Sergiy Yevtushenko.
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
package org.pragmatica.net.smtp;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.AsyncCloseable;

import io.netty.bootstrap.Bootstrap;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.handler.codec.LineBasedFrameDecoder;
import io.netty.handler.codec.string.StringDecoder;
import io.netty.handler.codec.string.StringEncoder;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.handler.ssl.util.InsecureTrustManagerFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;
import static org.pragmatica.lang.Unit.unit;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;


/// Asynchronous SMTP client using Netty TCP pipeline.
///
/// Each [#send(SmtpMessage)] call creates a new TCP connection, runs the full SMTP session
/// (EHLO, optional STARTTLS, optional AUTH, MAIL FROM, RCPT TO, DATA, QUIT), and closes.
public interface SmtpClient extends AsyncCloseable {
    Logger log = LoggerFactory.getLogger(SmtpClient.class);
    /// Send an email message, returning a promise that completes with the server response on success.
    Promise<String> send(SmtpMessage message);

    /// Create an SMTP client with its own event loop group.
    /// The event loop will be shut down when the client is closed.
    static SmtpClient smtpClient(SmtpConfig config) {
        var eventLoop = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());

        return new SmtpClientImpl(config, eventLoop, true, SmtpClientImpl::buildInsecureSslContext);
    }

    /// Create an SMTP client sharing the given event loop group.
    /// The event loop will NOT be shut down when the client is closed.
    static SmtpClient smtpClient(SmtpConfig config, EventLoopGroup eventLoopGroup) {
        return new SmtpClientImpl(config, eventLoopGroup, false, SmtpClientImpl::buildInsecureSslContext);
    }

    /// Test seam: a client whose TLS context comes from the caller, so a test can make the context
    /// FAIL to build and observe that the send fails closed. Package-private; production goes
    /// through the two factories above.
    static SmtpClient smtpClient(SmtpConfig config,
                                 EventLoopGroup eventLoopGroup,
                                 Supplier<Result<SslContext>> tlsContext) {
        return new SmtpClientImpl(config, eventLoopGroup, false, tlsContext);
    }
}

record SmtpClientImpl(SmtpConfig config,
                      EventLoopGroup eventLoopGroup,
                      boolean ownsEventLoop,
                      Supplier<Result<SslContext>> tlsContext) implements SmtpClient {
    private static final int MAX_LINE_LENGTH = 512;
    /// #4645: the owned loop ends with no quiet period and within this bound.
    private static final long SHUTDOWN_TIMEOUT_MS = 5_000L;

    /// A TLS mode whose context cannot be built FAILS the send, before a connection is opened. The
    /// previous shape logged the failure, dropped it and went on WITHOUT a context — in STARTTLS
    /// mode the session then skipped STARTTLS and sent AUTH PLAIN in cleartext, and the delivery
    /// succeeded (review of #1075, BLOCKING-1). A TLS setup failure is terminal: the same
    /// configuration produces the same failure.
    @Override
    public Promise<String> send(SmtpMessage message) {
        return buildSslContext().fold(cause -> Promise.failure(cause),
                                      sslContext -> Promise.promise(promise -> initiateSend(message, promise, sslContext)));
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

    private void initiateSend(SmtpMessage message, Promise<String> promise, Option<SslContext> sslContext) {
        var session = new SmtpSession(config, message, promise, sslContext);
        var bootstrap = new Bootstrap().group(eventLoopGroup)
                                       .channel(NioSocketChannel.class)
                                       .handler(SmtpChannelInitializer.forSession(session, config, sslContext));

        connectWithTimeout(bootstrap, session, promise);
    }

    private void connectWithTimeout(Bootstrap bootstrap, SmtpSession session, Promise<String> promise) {
        var address = new InetSocketAddress(config.host(), config.port());

        bootstrap.connect(address).addListener((ChannelFuture future) -> handleConnect(future, session));
        // The timeout goes through the session so the channel is closed with the promise (review
        // of #1075, SF-2): failing the promise alone left the socket open until the client closed.
        promise.async(config.commandTimeout(),
                      _ -> session.onTimeout(new SmtpError.Timeout("SMTP session timed out after " + config.commandTimeout()
                                                                                                           .millis()
                                                                  + "ms")));
    }

    /// The channel is assigned by the initializer, not here: by the time this listener runs a reply
    /// may already have been delivered. What remains is the failure path, which the initializer
    /// cannot report — a connect that never succeeded has no channel to talk on.
    private static void handleConnect(ChannelFuture future, SmtpSession session) {
        if (future.isSuccess()) {
            log.debug("Connected to SMTP server");

            return;
        }

        session.onException(future.cause());
    }

    private Result<Option<SslContext>> buildSslContext() {
        if (config.tlsMode() == SmtpTlsMode.NONE) {
            return Result.success(none());
        }

        return tlsContext.get()
                         .onFailure(cause -> log.warn("Failed to build SSL context; refusing to send without TLS: {}",
                                                      cause.message()))
                         .map(Option::some);
    }

    static Result<SslContext> buildInsecureSslContext() {
        return Result.lift(e -> new SmtpError.TlsSetupFailed(e.getMessage()),
                           () -> SslContextBuilder.forClient()
                                                  .trustManager(InsecureTrustManagerFactory.INSTANCE)
                                                  .build());
    }
}

class SmtpChannelInitializer extends ChannelInitializer<SocketChannel> {
    private static final int MAX_LINE_LENGTH = 512;

    private final SmtpSession session;
    private final SmtpConfig config;
    private final Option<SslContext> sslContext;

    private SmtpChannelInitializer(SmtpSession session, SmtpConfig config, Option<SslContext> sslContext) {
        this.session = session;
        this.config = config;
        this.sslContext = sslContext;
    }

    static SmtpChannelInitializer forSession(SmtpSession session, SmtpConfig config, Option<SslContext> sslContext) {
        return new SmtpChannelInitializer(session, config, sslContext);
    }

    @Override
    protected void initChannel(SocketChannel ch) {
        var pipeline = ch.pipeline();
        // The session gets its channel HERE, not from the connect listener: this runs on the event
        // loop while the pipeline is being built, so it is ordered before the response handler
        // below exists and therefore before any reply can be delivered. A listener added to an
        // already-completed connect future is notified through a QUEUED event-loop task, and an
        // inbound read is delivered ahead of that queue — the greeting then reached the session
        // with no channel to answer on (measured: 5 failures in 3000 sequential sends).
        session.setChannel(ch);
        // For IMPLICIT TLS, add SSL handler first
        if (config.tlsMode() == SmtpTlsMode.IMPLICIT) {
            sslContext.onPresent(ctx -> pipeline.addLast("ssl",
                                                         ctx.newHandler(ch.alloc(), config.host(), config.port())));
        }

        pipeline.addLast("framer",
                         new LineBasedFrameDecoder(MAX_LINE_LENGTH))
                .addLast("decoder",
                         new StringDecoder(StandardCharsets.US_ASCII))
                .addLast("encoder",
                         new StringEncoder(StandardCharsets.US_ASCII))
                .addLast("handler",
                         new SmtpResponseHandler(session));
    }
}
