/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.pragmatica.postgres.net.netty;

import java.util.concurrent.TimeUnit;

import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.postgres.SqlError;
import org.pragmatica.postgres.net.Connection;

import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.nio.NioIoHandler;

import static org.pragmatica.lang.Promise.promise;
import static org.pragmatica.lang.Result.unitResult;
import static org.pragmatica.lang.Unit.unit;


/// Asks a server whether it still serves queries, over a connection of its own.
public sealed interface ConnectionProbe {
    /// The server has no free connection slot. It is the server itself that says so.
    String TOO_MANY_CONNECTIONS = "53300";

    /// Connects with the builder's settings and runs `SELECT 1`. Succeeds when the server answers it, and also when the
    /// server refuses the connection with SQLSTATE 53300: a server that is full is alive.
    ///
    /// The probe never takes a pool connection: a fully leased pool must not look like a dead server.
    ///
    /// An answer that does not come within `limit` fails the probe with a timeout. The probe runs on an event loop of its
    /// own, and the returned promise resolves only after that loop has ended (at most 2 s more). Ending the loop closes the
    /// probe's connection in whatever state it is, a connect or a startup the server never answers included, so probes that
    /// time out leave no connections behind. A host name lookup that hangs keeps its virtual thread until the resolver gives up.
    ///
    /// @param builder the connection settings; the probe sets its event loop, so do not build anything else from it
    static Promise<Unit> probe(NettyConnectibleBuilder builder, TimeSpan limit) {
        var group = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());

        return answer(builder.eventLoopGroup(group)).timeout(limit)
                     .fold(result -> ended(group).replaceResult(_ -> result.fold(ConnectionProbe::refusal,
                                                                                 Result::success)));
    }

    /// Starts on a thread of its own, because opening the stream resolves the host name on the calling thread.
    private static Promise<Unit> answer(NettyConnectibleBuilder builder) {
        return promise((Promise<Unit> answer) -> resolveWithAnswer(builder, answer));
    }

    @Contract
    private static void resolveWithAnswer(NettyConnectibleBuilder builder, Promise<Unit> answer) {
        builder.plain().getConnection().flatMap(ConnectionProbe::selectOne).onResult(answer::resolve);
    }

    /// The outcome is the query's. A failed close is dropped: the end of the event loop closes the connection anyway.
    private static Promise<Unit> selectOne(Connection connection) {
        return connection.completeQuery("SELECT 1")
                         .mapToUnit()
                         .fold(result -> connection.close()
                                                   .replaceResult(_ -> result));
    }

    /// Exactly this SQLSTATE and not its error type, which covers the whole class 53 (disk full, out of memory). The
    /// refusal is turned into a success on purpose: it is an answer from a living server, which is all the probe asks for.
    private static Result<Unit> refusal(Cause cause) {
        return cause instanceof SqlError.ServerError error && TOO_MANY_CONNECTIONS.equals(error.response().code())
               ? unitResult()
               : cause.result();
    }

    private static Promise<Unit> ended(EventLoopGroup group) {
        var ended = Promise.<Unit> promise();

        group.shutdownGracefully(0, OwnedEventLoopGroup.SHUTDOWN_TIMEOUT_SECONDS, TimeUnit.SECONDS)
             .addListener(_ -> ended.succeed(unit()));

        return ended;
    }

    record unused() implements ConnectionProbe {}
}
