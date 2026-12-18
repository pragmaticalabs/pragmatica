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

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.io.TimeSpan;

import io.netty.buffer.Unpooled;
import io.netty.handler.codec.http3.DefaultHttp3UnknownFrame;
import io.netty.handler.codec.http3.Http3;
import io.netty.handler.codec.quic.QuicChannel;
import io.netty.util.concurrent.EventExecutor;


/// #4072: the responses one HTTP/3 connection owes, and the keepalive that runs exactly while it owes any.
///
/// A request owes a response from its HEADERS frame until the first of: the response is committed, the stream is reset, the
/// stream is cancelled or removed. The owed count is the single state, and a keepalive runs if and only if it is above
/// zero: the server sends an ACK-eliciting frame at an interval below half the negotiated idle timeout, so a response that
/// takes longer than the idle timeout to produce is not answered by a connection the transport already idled out. A
/// connection that owes nothing sends nothing and closes at its idle timeout as before. The response's own bounds (the
/// 60 s read timeout and the 503 it answers) are unchanged: they, not the idle timeout, end an owed response that never
/// comes.
///
/// A token is released exactly once however many exits the request reaches: the first release counts, the rest are no-ops.
interface OwedResponses {
    /// Records one response as owed from now, until the returned token is released.
    Owed owe();
    /// For a handler with no connection behind it (a stream under test): nothing is owed to anyone, and nothing is sent.
    OwedResponses NONE = () -> Owed.NONE;
    /// RFC 9114 §7.2.8 reserved frame type (`0x1f * N + 0x21`, here N = 1): every HTTP/3 peer ignores it, and it is carried in
    /// a STREAM frame, which the peer must acknowledge.
    long KEEPALIVE_FRAME_TYPE = 0x40;

    /// One response owed by the connection.
    interface Owed {
        /// No response owed: releasing it does nothing.
        Owed NONE = OwedResponses::nothing;

        /// The response was answered, reset, cancelled or removed. Idempotent.
        @Contract
        void release();

        /// A token whose first release runs `onRelease` and whose later releases do nothing.
        static Owed once(Runnable onRelease) {
            return new Token(onRelease);
        }
    }

    /// The owed responses of `connection`, kept alive at a third of its `idleTimeout` while any is owed. The keepalive frame
    /// goes out on the server's own control stream, so it is never interleaved with a request stream's frames.
    static OwedResponses owedResponses(QuicChannel connection, TimeSpan idleTimeout) {
        var keepalive = new Keepalive(connection.eventLoop(), keepaliveNanos(idleTimeout), () -> ping(connection));

        return keepalive::owe;
    }

    /// The keepalive interval for a negotiated `idleTimeout`: a third of it, so below half with room for a late tick and for
    /// the peer's acknowledgement delay. Never a constant.
    static long keepaliveNanos(TimeSpan idleTimeout) {
        return idleTimeout.nanos() / 3;
    }

    @Contract
    private static void nothing() {}

    /// Best effort by design (FER: degrade forward): a failed write means the control stream is gone and the connection with
    /// it, which closes the owed streams and ends the keepalive through their release.
    @Contract
    private static void ping(QuicChannel connection) {
        Option.option(Http3.getLocalControlStream(connection)).onPresent(control -> control.writeAndFlush(new DefaultHttp3UnknownFrame(KEEPALIVE_FRAME_TYPE,
                                                                                                                                       Unpooled.EMPTY_BUFFER)));
    }

    final class Token implements Owed {
        private final AtomicBoolean released = new AtomicBoolean(false);
        private final Runnable onRelease;

        Token(Runnable onRelease) {
            this.onRelease = onRelease;
        }

        @Contract
        @Override
        public void release() {
            if (released.compareAndSet(false, true)) {
                onRelease.run();
            }
        }
    }

    /// The owed count and the periodic `ping` it drives. The count is touched from any thread (a response is committed
    /// from the handler's thread); arming and ticking run on the connection's event loop, so `armed` needs no lock. The
    /// increment precedes the arming task and a tick reads the count after it, so a response owed while a tick winds the
    /// keepalive down is armed again by its own task.
    final class Keepalive {
        private final AtomicInteger owed = new AtomicInteger();
        private final EventExecutor executor;
        private final long intervalNanos;
        private final Runnable ping;
        private boolean armed;

        Keepalive(EventExecutor executor, long intervalNanos, Runnable ping) {
            this.executor = executor;
            this.intervalNanos = intervalNanos;
            this.ping = ping;
        }

        Owed owe() {
            if (owed.incrementAndGet() == 1) {
                executor.execute(this::arm);
            }

            return Owed.once(owed::decrementAndGet);
        }

        private void arm() {
            if (!armed) {
                armed = true;
                tickAfterInterval();
            }
        }

        private void tickAfterInterval() {
            executor.schedule(this::tick, intervalNanos, TimeUnit.NANOSECONDS);
        }

        private void tick() {
            if (owed.get() > 0) {
                ping.run();
                tickAfterInterval();
            } else {
                armed = false;
            }
        }
    }
}
