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
package org.pragmatica.net.tcp;

import java.net.InetSocketAddress;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Supplier;

import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Causes;

import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.PooledByteBufAllocator;
import io.netty.channel.*;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.DatagramChannel;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioDatagramChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.handler.logging.LogLevel;
import io.netty.handler.logging.LoggingHandler;
import io.netty.handler.ssl.SslContext;
import io.netty.util.concurrent.Future;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.pragmatica.lang.Promise.promise;
import static org.pragmatica.lang.Promise.resolved;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;


/// Convenient wrapper for Netty server setup boilerplate.
/// Supports TLS, socket options, client connections, and optional UDP binding reusing the same worker group.
public interface Server {
    Logger log = LoggerFactory.getLogger(Server.class);
    String name();
    /// The port the server is bound to: the configured one, or the one the OS assigned when the configured port is 0.
    int port();
    /// Get the boss EventLoopGroup for metrics collection.
    EventLoopGroup bossGroup();
    /// Get the worker EventLoopGroup for metrics collection.
    EventLoopGroup workerGroup();
    /// Get the optional UDP channel, if UDP was configured and bound.
    Option<Channel> udpChannel();

    Promise<Channel> connectTo(NodeAddress peerLocation);

    /// Shutdown the server.
    ///
    /// @param intermediateOperation Operation to run between server channel shutdown and event loop groups shutdown.
    ///                              Enables graceful shutdown: stop accepting new connections, finish existing work, then shutdown.
    ///
    /// @return resolves once both event loop groups have terminated, with the intermediate operation's outcome. It may
    ///         FAIL with the group shutdown's cause (a failed or timed-out termination); a caller in a shutdown sequence
    ///         must not abort on it (#1610). Channel closes and group termination are each bounded, so a wedged event
    ///         loop cannot hang it; an `intermediateOperation` that never resolves DOES hang it — that bound is the
    ///         caller's.
    Promise<Unit> stop(Supplier<Promise<Unit>> intermediateOperation);

    /// Create a server with the given configuration (TCP only).
    ///
    /// @param config          server configuration
    /// @param channelHandlers supplier for channel handlers (called for each new connection)
    ///
    /// @return promise of the running server
    static Promise<Server> server(ServerConfig config, Supplier<List<ChannelHandler>> channelHandlers) {
        return server(config, channelHandlers, Option.empty());
    }

    /// Create a server with TCP and UDP support.
    ///
    /// @param config          server configuration
    /// @param channelHandlers supplier for TCP channel handlers (called for each new connection)
    /// @param udpHandlers     supplier for UDP channel handlers
    ///
    /// @return promise of the running server
    static Promise<Server> server(ServerConfig config,
                                  Supplier<List<ChannelHandler>> channelHandlers,
                                  Supplier<List<ChannelHandler>> udpHandlers) {
        return server(config, channelHandlers, Option.some(udpHandlers));
    }

    /// A TLS configuration that cannot be built refuses the start, typed, before any event loop exists: a server (or its
    /// outgoing connections) configured for TLS never silently runs in plain text.
    private static Promise<Server> server(ServerConfig config,
                                          Supplier<List<ChannelHandler>> channelHandlers,
                                          Option<Supplier<List<ChannelHandler>>> udpHandlers) {
        var serverTls = tlsContext(config, "server", config.tls(), TlsContextFactory::createServer);
        var clientTls = tlsContext(config, "client", config.clientTls(), TlsContextFactory::createClient);

        return serverTls.flatMap(serverContext -> clientTls.map(clientContext -> bindServer(config,
                                                                                            channelHandlers,
                                                                                            udpHandlers,
                                                                                            serverContext,
                                                                                            clientContext)))
                        .fold(cause -> refused(config, cause),
                              promise -> promise);
    }

    private static Result<Option<SslContext>> tlsContext(ServerConfig config,
                                                         String side,
                                                         Option<TlsConfig> tls,
                                                         java.util.function.Function<TlsConfig, Result<SslContext>> factory) {
        return tls.map(configured -> factory.apply(configured)
                                            .map(Option::some)
                                            .fold(cause -> new TlsError.ServerTlsRefused(config.name(),
                                                                                         side,
                                                                                         cause).<Option<SslContext>> result(),
                                                  Result::success))
                  .or(Result.success(Option.<SslContext> empty()));
    }

    private static Promise<Server> refused(ServerConfig config, Cause cause) {
        log.error("Server '{}' will not start: {}", config.name(), cause.message());

        return cause.promise();
    }

    private static Promise<Server> bindServer(ServerConfig config,
                                              Supplier<List<ChannelHandler>> channelHandlers,
                                              Option<Supplier<List<ChannelHandler>>> udpHandlers,
                                              Option<SslContext> sslContext,
                                              Option<SslContext> clientSslContext) {
        record server(String name,
                      int port,
                      EventLoopGroup bossGroup,
                      EventLoopGroup workerGroup,
                      Channel serverChannel,
                      Option<Channel> udpChannel,
                      Supplier<List<ChannelHandler>> channelHandlers,
                      Option<SslContext> clientSslContext) implements Server {
            /// #1610: every step is a DEPENDENT continuation of the one before it, so the returned promise
            /// resolves only once both event loop groups have TERMINATED — and with them every channel,
            /// including the UDP one — rather than when their shutdown was merely requested. Before, the
            /// group shutdown and the caller's resolution were two independent `onResult` actions with no
            /// mutual order, and `shutdownGracefully()` only initiates, so `stop()` could resolve while the
            /// ports were still bound. The intermediate operation's outcome is what `stop()` reports; the
            /// groups are shut down whatever it was.
            @Override
            public Promise<Unit> stop(Supplier<Promise<Unit>> intermediate) {
                log.trace("Stopping {}: closing server channel", name());

                return Promise.all(closed(serverChannel),
                                   udpClosed())
                              .id()
                              .fold(_ -> intermediate.get())
                              .fold(this::shutdownGroupsThen);
            }

            private Promise<Unit> udpClosed() {
                return udpChannel.map(Server::closed)
                                 .or(Promise.unitPromise());
            }

            private Promise<Unit> shutdownGroupsThen(Result<Unit> intermediateOutcome) {
                return shutdownGroups().fold(groupsOutcome -> resolved(intermediateOutcome.flatMap(_ -> groupsOutcome)));
            }

            private Promise<Unit> shutdownGroups() {
                log.debug("Stopping {}: shutting down boss and worker groups", name());
                // Both shutdowns are requested before either is awaited; the outcome is the first failure, as
                // the typed cause itself rather than an `all(...)` composite.
                var bossTerminated = terminated(bossGroup);
                var workerTerminated = terminated(workerGroup);

                return bossTerminated.fold(bossOutcome -> firstFailureOf(bossOutcome, workerTerminated))
                                     .onSuccessRun(() -> log.info("Server {} stopped",
                                                                  name()))
                                     .onFailure(cause -> log.warn("Server {} did not stop cleanly: {}",
                                                                  name(),
                                                                  cause.message()));
            }

            @Override
            public Promise<Channel> connectTo(NodeAddress address) {
                var bootstrap = new Bootstrap().group(workerGroup)
                                               .channel(NioSocketChannel.class)
                                               .option(ChannelOption.TCP_NODELAY, true)
                                               .option(ChannelOption.ALLOCATOR, PooledByteBufAllocator.DEFAULT)
                                               .handler(createTcpChildHandler(channelHandlers, clientSslContext));
                var promise = Promise.<Channel> promise();

                bootstrap.connect(address.host(),
                                  address.port())
                         .addListener((ChannelFutureListener) future -> {
                                          if (future.isSuccess()) {
                                              promise.succeed(future.channel());
                                          } else {
                                              promise.fail(Causes.fromThrowable(future.cause()));
                                          }
                                      });

                return promise;
            }
        }
        var bossGroup = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
        var workerGroup = new MultiThreadIoEventLoopGroup(NioIoHandler.newFactory());
        var socketOptions = config.socketOptions();
        var bootstrap = new ServerBootstrap().group(bossGroup, workerGroup)
                                             .channel(NioServerSocketChannel.class)
                                             .handler(new LoggingHandler(LogLevel.TRACE))
                                             .childHandler(createTcpChildHandler(channelHandlers, sslContext))
                                             .option(ChannelOption.SO_BACKLOG,
                                                     socketOptions.soBacklog())
                                             .option(ChannelOption.ALLOCATOR, PooledByteBufAllocator.DEFAULT)
                                             .childOption(ChannelOption.SO_KEEPALIVE,
                                                          socketOptions.soKeepalive())
                                             .childOption(ChannelOption.TCP_NODELAY,
                                                          socketOptions.tcpNoDelay())
                                             .childOption(ChannelOption.ALLOCATOR, PooledByteBufAllocator.DEFAULT);
        var promise = Promise.<Server> promise();

        bootstrap.bind(config.port())
                 .addListener((ChannelFutureListener) future -> {
                                  if (future.isSuccess()) {
                                      var tcpChannel = future.channel();
                                      var boundPort = ((InetSocketAddress) tcpChannel.localAddress()).getPort();

                                      logTcpStarted(config, boundPort, sslContext);
                                      bindUdpIfConfigured(config,
                                                          workerGroup,
                                                          udpHandlers,
                                                          udpChannel -> promise.succeed(new server(config.name(),
                                                                                                   boundPort,
                                                                                                   bossGroup,
                                                                                                   workerGroup,
                                                                                                   tcpChannel,
                                                                                                   udpChannel,
                                                                                                   channelHandlers,
                                                                                                   clientSslContext)));
                                  } else {
                                      bossGroup.shutdownGracefully();
                                      workerGroup.shutdownGracefully();
                                      promise.fail(Causes.fromThrowable(future.cause()));
                                  }
                              });

        return promise;
    }

    /// No quiet period (#1610). A quiet period never protected in-flight writes here: in Netty 4.2.9
    /// `SingleThreadIoEventLoop.run` calls `ioHandler.prepareToDestroy()` on the first iteration after shutdown
    /// begins, and `NioIoHandler.prepareToDestroy` closes every registered channel — before `confirmShutdown`
    /// ever consults the quiet period. The period would only delay termination (and a loop with live peers may
    /// never go quiet, stretching every stop to the timeout). The timeout is enforced on the event loop
    /// itself, so a wedged loop cannot enforce it; the caller-side [Promise#timeout] bounds the wait regardless.
    long SHUTDOWN_TIMEOUT_MS = 5_000L;
    /// Bound on each channel close in [#stop]. A close runs on the channel's event loop, so a wedged loop never
    /// completes it; without this bound `stop()` would hang there and never ask the groups to shut down (#1614).
    long CHANNEL_CLOSE_TIMEOUT_MS = 2_000L;

    /// A channel close, bounded; its outcome is not what `stop()` reports — the group shutdown runs either way.
    private static Promise<Unit> closed(Channel channel) {
        return completion(channel.close()).timeout(timeSpan(CHANNEL_CLOSE_TIMEOUT_MS).millis());
    }

    private static Promise<Unit> terminated(EventLoopGroup group) {
        return completion(group.shutdownGracefully(0, SHUTDOWN_TIMEOUT_MS, TimeUnit.MILLISECONDS)).timeout(timeSpan(SHUTDOWN_TIMEOUT_MS + 1_000L).millis());
    }

    private static Promise<Unit> firstFailureOf(Result<Unit> first, Promise<Unit> second) {
        return second.fold(secondOutcome -> resolved(first.flatMap(_ -> secondOutcome)));
    }

    /// A Netty future as a promise: success, or its failure cause. The listener is attached on the calling thread, never
    /// inside `Promise.promise(consumer)`: that runs on a virtual thread, so with no free carrier a finished close would be
    /// reported as timed out (#4362).
    private static Promise<Unit> completion(Future<?> future) {
        Promise<Unit> settled = promise();

        future.addListener(done -> settled.resolve(outcomeOf(done)));

        return settled;
    }

    private static Result<Unit> outcomeOf(Future<?> done) {
        return done.isSuccess()
               ? Result.unitResult()
               : Causes.fromThrowable(done.cause()).result();
    }

    private static void logTcpStarted(ServerConfig config, int boundPort, Option<SslContext> sslContext) {
        var protocol = sslContext.map(_ -> "TLS").or("TCP");

        log.info("Server {} started on port {} ({})", config.name(), boundPort, protocol);
    }

    private static void bindUdpIfConfigured(ServerConfig config,
                                            EventLoopGroup workerGroup,
                                            Option<Supplier<List<ChannelHandler>>> udpHandlers,
                                            Consumer<Option<Channel>> callback) {
        config.udpPort()
              .flatMap(port -> udpHandlers.map(handlers -> new UdpBindParams(port, handlers)))
              .apply(() -> callback.accept(Option.empty()),
                     params -> bindUdp(config, workerGroup, params, callback));
    }

    private static void bindUdp(ServerConfig config,
                                EventLoopGroup workerGroup,
                                UdpBindParams params,
                                Consumer<Option<Channel>> callback) {
        var udpBootstrap = new Bootstrap().group(workerGroup)
                                          .channel(NioDatagramChannel.class)
                                          .option(ChannelOption.ALLOCATOR, PooledByteBufAllocator.DEFAULT)
                                          .handler(createUdpHandler(params.handlers()));

        udpBootstrap.bind(params.port())
                    .addListener((ChannelFutureListener) udpFuture -> handleUdpBindResult(config,
                                                                                          params,
                                                                                          udpFuture,
                                                                                          callback));
    }

    private static void handleUdpBindResult(ServerConfig config,
                                            UdpBindParams params,
                                            ChannelFuture udpFuture,
                                            Consumer<Option<Channel>> callback) {
        if (udpFuture.isSuccess()) {
            log.info("Server {} UDP bound on port {}", config.name(), params.port());
            callback.accept(Option.some(udpFuture.channel()));
        } else {
            log.warn("Server {} failed to bind UDP port {}: {}",
                     config.name(),
                     params.port(),
                     udpFuture.cause().getMessage());
            callback.accept(Option.empty());
        }
    }

    private static ChannelInitializer<SocketChannel> createTcpChildHandler(Supplier<List<ChannelHandler>> channelHandlers,
                                                                           Option<SslContext> sslContext) {
        return new ChannelInitializer<>() {
            @Override
            protected void initChannel(SocketChannel ch) {
                var pipeline = ch.pipeline();

                sslContext.onPresent(ctx -> pipeline.addLast(ctx.newHandler(ch.alloc())));
                for (var handler : channelHandlers.get()) {
                    pipeline.addLast(handler);
                }
            }
        };
    }

    private static ChannelInitializer<DatagramChannel> createUdpHandler(Supplier<List<ChannelHandler>> udpHandlers) {
        return new ChannelInitializer<>() {
            @Override
            protected void initChannel(DatagramChannel ch) {
                var pipeline = ch.pipeline();

                for (var handler : udpHandlers.get()) {
                    pipeline.addLast(handler);
                }
            }
        };
    }

    record UdpBindParams(int port, Supplier<List<ChannelHandler>> handlers) {}

    /// Create a server with the simple configuration.
    ///
    /// @param name            server name for logging
    /// @param port            port to bind to
    /// @param channelHandlers supplier for channel handlers
    ///
    /// @return promise of the running server
    static Promise<Server> server(String name, int port, Supplier<List<ChannelHandler>> channelHandlers) {
        return server(ServerConfig.serverConfig(name, port), channelHandlers);
    }
}
