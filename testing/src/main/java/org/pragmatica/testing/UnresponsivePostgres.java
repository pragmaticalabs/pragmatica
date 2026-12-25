/*
 *  Copyright (c) 2025-2026 Sergiy Yevtushenko.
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
package org.pragmatica.testing;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;

import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;

import static org.pragmatica.lang.Result.lift;
import static org.pragmatica.lang.Result.unitResult;


/// A PostgreSQL that accepts connections and serves none, for tests that need no Docker.
///
/// - [#silent()]: reads and never answers, like a paused server. The client's own time limit is all that ends the call.
/// - [#refusing(String, String)]: answers the startup message with one error carrying the given SQLSTATE, then closes.
///
/// It counts the connections it accepted and those whose client went away, so a test can assert that a client which gave
/// up also closed its socket.
public final class UnresponsivePostgres implements AutoCloseable {
    private static final int SSL_REQUEST_CODE = 80877103;
    private static final int BACKLOG = 50;

    private final ServerSocket server;
    private final Fn1<Result<Unit>, Socket> conversation;
    private final AtomicInteger accepted = new AtomicInteger();
    private final AtomicInteger left = new AtomicInteger();

    private UnresponsivePostgres(ServerSocket server, Fn1<Result<Unit>, Socket> conversation) {
        this.server = server;
        this.conversation = conversation;
        Thread.ofVirtual().name("unresponsive-postgres").start(this::acceptAll);
    }

    public static UnresponsivePostgres silent() {
        return listening(_ -> unitResult());
    }

    public static UnresponsivePostgres refusing(String sqlState, String message) {
        return listening(client -> refuse(client, errorResponse(sqlState, message)));
    }

    /// Throws when no loopback port can be bound: the test that asked for the server cannot run.
    private static UnresponsivePostgres listening(Fn1<Result<Unit>, Socket> conversation) {
        return lift(() -> new ServerSocket(0,
                                           BACKLOG,
                                           InetAddress.getLoopbackAddress())).map(server -> new UnresponsivePostgres(server,
                                                                                                                     conversation))
                   .getOrThrow("No loopback port for the server");
    }

    public String host() {
        return server.getInetAddress()
                     .getHostAddress();
    }

    public int port() {
        return server.getLocalPort();
    }

    /// Connections accepted so far.
    public int accepted() {
        return accepted.get();
    }

    /// Accepted connections whose client has not gone away yet.
    public int open() {
        return accepted.get() - left.get();
    }

    @Contract
    @Override
    public void close() throws IOException {
        server.close();
    }

    @Contract
    private void acceptAll() {
        while (!server.isClosed()) {
            try {
                var client = server.accept();

                accepted.incrementAndGet();
                Thread.ofVirtual().start(() -> serve(client));
            } catch (IOException _) {
            // The server socket was closed: the loop condition ends the thread.
            }
        }
    }

    /// A failure ends the conversation and is dropped: a reset is one of the ways a client goes away.
    @Contract
    private void serve(Socket client) {
        conversation.apply(client)
                    .flatMap(_ -> lift(() -> client.getInputStream()
                                                   .transferTo(OutputStream.nullOutputStream())))
                    .onResult(_ -> leave(client));
    }

    @Contract
    private void leave(Socket client) {
        lift(client::close).onResult(_ -> left.incrementAndGet());
    }

    private static Result<Unit> refuse(Socket client, byte[] error) {
        return lift(() -> new DataInputStream(client.getInputStream())).flatMap(in -> passStartup(client, in))
                   .flatMap(_ -> send(client, error))
                   .flatMap(_ -> lift(client::shutdownOutput));
    }

    /// Reads up to the startup message itself, declining the encryption a client may ask for first.
    private static Result<Unit> passStartup(Socket client, DataInputStream in) {
        return startupCode(in).flatMap(code -> passStartup(client, in, code));
    }

    private static Result<Unit> passStartup(Socket client, DataInputStream in, int code) {
        return code == SSL_REQUEST_CODE
               ? declineSsl(client, in)
               : unitResult();
    }

    private static Result<Unit> declineSsl(Socket client, DataInputStream in) {
        return send(client, new byte[]{'N'}).flatMap(_ -> startupCode(in))
                   .mapToUnit();
    }

    private static Result<Unit> send(Socket client, byte[] bytes) {
        return lift(() -> client.getOutputStream()
                                .write(bytes));
    }

    /// Reads one startup packet whole and returns the code that follows its length.
    private static Result<Integer> startupCode(DataInputStream in) {
        return lift(() -> in.readNBytes(in.readInt() - Integer.BYTES)).map(packet -> ByteBuffer.wrap(packet).getInt());
    }

    private static byte[] errorResponse(String sqlState, String message) {
        var fields = "SFATAL\0VFATAL\0C%s\0M%s\0\0".formatted(sqlState, message).getBytes(StandardCharsets.UTF_8);

        return ByteBuffer.allocate(1 + Integer.BYTES + fields.length)
                         .put((byte)'E')
                         .putInt(Integer.BYTES + fields.length)
                         .put(fields)
                         .array();
    }
}
