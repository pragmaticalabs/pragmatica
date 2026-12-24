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

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;

import org.pragmatica.lang.Contract;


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
    private final Conversation conversation;
    private final AtomicInteger accepted = new AtomicInteger();
    private final AtomicInteger left = new AtomicInteger();

    @FunctionalInterface
    private interface Conversation {
        void with(Socket client) throws IOException;
    }

    private UnresponsivePostgres(Conversation conversation) throws IOException {
        this.server = new ServerSocket(0, BACKLOG, InetAddress.getLoopbackAddress());
        this.conversation = conversation;
        Thread.ofVirtual().name("unresponsive-postgres").start(this::acceptAll);
    }

    public static UnresponsivePostgres silent() throws IOException {
        return new UnresponsivePostgres(_ -> {});
    }

    public static UnresponsivePostgres refusing(String sqlState, String message) throws IOException {
        return new UnresponsivePostgres(client -> refuse(client, sqlState, message));
    }

    public String host() {
        return server.getInetAddress().getHostAddress();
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

    @Contract
    private void serve(Socket client) {
        try (client) {
            conversation.with(client);
            client.getInputStream().transferTo(DataOutputStream.nullOutputStream());
        } catch (IOException _) {
            // A reset is one of the ways a client goes away.
        } finally {
            left.incrementAndGet();
        }
    }

    @Contract
    private static void refuse(Socket client, String sqlState, String message) throws IOException {
        var in = new DataInputStream(client.getInputStream());
        var out = client.getOutputStream();

        if (startupCode(in) == SSL_REQUEST_CODE) {
            out.write('N');
            out.flush();
            startupCode(in);
        }

        out.write(errorResponse(sqlState, message));
        out.flush();
        client.shutdownOutput();
    }

    /// Reads one startup packet whole and returns the code that follows its length.
    private static int startupCode(DataInputStream in) throws IOException {
        var length = in.readInt();
        var code = in.readInt();

        in.readNBytes(length - 2 * Integer.BYTES);

        return code;
    }

    private static byte[] errorResponse(String sqlState, String message) throws IOException {
        var fields = new ByteArrayOutputStream();

        for (var field : new String[]{"SFATAL", "VFATAL", "C" + sqlState, "M" + message}) {
            fields.write(field.getBytes(StandardCharsets.UTF_8));
            fields.write(0);
        }

        fields.write(0);
        var packet = new ByteArrayOutputStream();
        var out = new DataOutputStream(packet);

        out.writeByte('E');
        out.writeInt(fields.size() + Integer.BYTES);
        fields.writeTo(out);

        return packet.toByteArray();
    }
}
