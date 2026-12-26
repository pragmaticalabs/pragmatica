// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.resource.db;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Properties;

import org.pragmatica.aether.resource.ResourceHealth;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Functions.Fn0;
import org.pragmatica.lang.Functions.ThrowingFn2;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.CoreError;
import org.pragmatica.lang.io.TimeSpan;

import static org.pragmatica.aether.resource.db.DatabaseConnectorConfig.Transport.JDBC;
import static org.pragmatica.lang.Option.option;
import static org.pragmatica.lang.Option.some;
import static org.pragmatica.lang.Result.unitResult;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;


/// The health check of the database connectors. It asks the server over a connection of its own and never takes one from
/// the pool: a fully leased pool must not look like a dead database.
public sealed interface ConnectionHealth {
    /// How long a database may take to answer one check, connecting included. After it the check is over and its connection
    /// is closed.
    TimeSpan LIMIT = timeSpan(5).seconds();
    /// The server has no free connection slot. It is the server itself that says so.
    String TOO_MANY_CONNECTIONS = "53300";

    /// Reads a finished probe as the health of the resource. Design-out: a dead resource is an answer of the health check
    /// and not a failure of it, so the returned promise never fails, and the cause is kept in the answer.
    /// That includes a probe that throws while it starts, as when the node is out of file descriptors.
    static Promise<ResourceHealth> health(Fn0<Promise<Unit>> probe) {
        return Promise.lift(DatabaseConnectorError::databaseFailure, probe::apply)
                      .flatMap(started -> started)
                      .<ResourceHealth> map(_ -> ResourceHealth.Healthy.healthy())
                      .recover(ResourceHealth.Unhealthy::unhealthy);
    }

    /// Opens a connection with `open` and asks the driver whether it is valid. The driver's own check is used and not
    /// `SELECT 1`, which is not valid SQL on every supported database.
    ///
    /// The probe runs on a virtual thread of its own. When [#LIMIT] passes, that thread is interrupted: a virtual thread
    /// blocked on a socket then closes the socket, so probes that time out leave no connections behind. This holds for a
    /// driver that connects on the calling thread; [#postgresTimeouts] makes the PostgreSQL driver do so.
    ///
    /// @param owner the factory, whose class loader the driver is looked up with
    /// @param open  opens the connection; the factory calls `DriverManager` itself, which only offers a caller the drivers
    ///              its class loader can see
    static Promise<Unit> jdbcProbe(Class<?> owner,
                                   DatabaseConnectorConfig config,
                                   ThrowingFn2<Connection, String, Properties> open) {
        var answer = Promise.<Unit> promise();
        var prober = Thread.ofVirtual()
                           .name("jdbc-health-probe")
                           .start(() -> answer.resolve(SharedPoolSupport.underClassLoaderOf(owner,
                                                                                            () -> answer(config, open))));

        return answer.timeout(LIMIT)
                     .withFailure(cause -> stopOnTimeout(cause, prober));
    }

    /// Only a timeout interrupts. After any other failure the thread is done with the connection and is running this very
    /// code and what follows it, which an interrupt would break.
    @Contract
    private static void stopOnTimeout(Cause cause, Thread prober) {
        if (cause instanceof CoreError.Timeout) {
            prober.interrupt();
        }
    }

    private static Result<Unit> answer(DatabaseConnectorConfig config,
                                       ThrowingFn2<Connection, String, Properties> open) {
        return Result.lift(ConnectionHealth::connectionFailure,
                           () -> open.apply(probeUrl(config),
                                            credentials(config)))
                     .flatMap(ConnectionHealth::askedAndClosed)
                     .fold(ConnectionHealth::refusal, Result::success);
    }

    /// The outcome is the driver's check. A failed close is dropped: the database has answered by then.
    private static Result<Unit> askedAndClosed(Connection connection) {
        var valid = Result.lift(ConnectionHealth::connectionFailure, () -> connection.isValid(limitSeconds()));

        return Result.lift(ConnectionHealth::connectionFailure, connection::close)
                     .fold(_ -> valid, _ -> valid)
                     .flatMap(ConnectionHealth::validity);
    }

    private static Result<Unit> validity(boolean valid) {
        return valid
               ? unitResult()
               : DatabaseConnectorError.connectionFailed("the driver reports a new connection as not valid").result();
    }

    /// The refusal of a full PostgreSQL server is turned into a success on purpose: it is an answer from a living server,
    /// which is all the probe asks for.
    private static Result<Unit> refusal(Cause cause) {
        return cause instanceof DatabaseConnectorError.ConnectionFailed failed && failed.sqlState()
                                                                                        .equals(some(TOO_MANY_CONNECTIONS))
               ? unitResult()
               : cause.result();
    }

    private static DatabaseConnectorError connectionFailure(Throwable failure) {
        return failure instanceof SQLException refused
               ? DatabaseConnectorError.connectionFailed(refused.getMessage(),
                                                         some(refused),
                                                         option(refused.getSQLState()))
               : DatabaseConnectorError.databaseFailure(failure);
    }

    private static Properties credentials(DatabaseConnectorConfig config) {
        var credentials = new Properties();

        config.effectiveUsername(JDBC).onPresent(username -> credentials.setProperty("user", username));
        config.effectivePassword(JDBC).onPresent(password -> credentials.setProperty("password", password));

        return credentials;
    }

    private static String probeUrl(DatabaseConnectorConfig config) {
        var url = config.effectiveJdbcUrl();

        return usesPostgresDriver(config.effectiveType(JDBC))
               ? url + parameterSeparator(url) + postgresTimeouts(url)
               : url;
    }

    private static String parameterSeparator(String url) {
        return url.contains("?")
               ? "&"
               : "?";
    }

    /// `loginTimeout=0` is what makes the PostgreSQL driver connect on the calling thread. Without it the driver takes
    /// `DriverManager`'s global login timeout, which others in the JVM can set, and with any timeout it connects on a thread
    /// of its own that an interrupt of ours does not reach. The timeouts go at the end of the URL and not into the driver's
    /// properties, because the URL wins over the properties and its last value wins over the ones before it, so timeouts
    /// in the configured URL do not undo these. They are in seconds; other drivers read the same names in other units, so
    /// only the PostgreSQL driver gets them.
    private static String postgresTimeouts(String url) {
        return "loginTimeout=0&socketTimeout=" + limitSeconds() + "&connectTimeout=" + connectSeconds(url);
    }

    /// The driver waits this long for each host of the URL in turn, so the hosts share the limit: a dead first host must
    /// not use up the time of the live one the pool works with.
    private static int connectSeconds(String url) {
        var hosts = url.split("\\?") [0].split(",").length;

        return Math.max(1, limitSeconds() / hosts);
    }

    private static boolean usesPostgresDriver(DatabaseType type) {
        return type == DatabaseType.POSTGRESQL || type == DatabaseType.COCKROACHDB;
    }

    private static int limitSeconds() {
        return (int) LIMIT.duration().toSeconds();
    }

    record unused() implements ConnectionHealth {}
}
