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
    static Promise<ResourceHealth> health(Fn0<Promise<Unit>> probe) {
        return probe.apply()
                    .<ResourceHealth> map(_ -> ResourceHealth.Healthy.healthy())
                    .recover(ResourceHealth.Unhealthy::unhealthy);
    }

    /// Opens a connection with `open` and asks the driver whether it is valid. The driver's own check is used and not
    /// `SELECT 1`, which is not valid SQL on every supported database.
    ///
    /// The probe runs on a virtual thread of its own. When [#LIMIT] passes, that thread is interrupted: a virtual thread
    /// blocked on a socket then closes the socket, so probes that time out leave no connections behind. This holds for a
    /// driver that connects on the calling thread; [#properties] makes the PostgreSQL driver do so.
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
                           () -> isValid(open,
                                         config.effectiveJdbcUrl(),
                                         properties(config)))
                     .fold(ConnectionHealth::refusal, ConnectionHealth::validity);
    }

    /// The JDBC boundary: what is thrown here is turned into a cause by the one caller.
    @SuppressWarnings("JBCT-EX-01")
    private static boolean isValid(ThrowingFn2<Connection, String, Properties> open,
                                   String url,
                                   Properties properties) throws Throwable {
        try (var connection = open.apply(url, properties)) {
            return connection.isValid(limitSeconds());
        }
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

    /// `loginTimeout=0` is what makes the PostgreSQL driver connect on the calling thread. Without the property the driver
    /// takes `DriverManager`'s global login timeout, which others in the JVM can set, and with any timeout it connects on
    /// a thread of its own that an interrupt of ours does not reach. The two other timeouts are in seconds here; other
    /// drivers read the same names in other units, so only the PostgreSQL driver gets them.
    private static Properties properties(DatabaseConnectorConfig config) {
        var properties = new Properties();

        config.effectiveUsername(JDBC).onPresent(username -> properties.setProperty("user", username));
        config.effectivePassword(JDBC).onPresent(password -> properties.setProperty("password", password));
        if (usesPostgresDriver(config.effectiveType(JDBC))) {
            properties.setProperty("loginTimeout", "0");
            properties.setProperty("connectTimeout", String.valueOf(limitSeconds()));
            properties.setProperty("socketTimeout", String.valueOf(limitSeconds()));
        }

        return properties;
    }

    private static boolean usesPostgresDriver(DatabaseType type) {
        return type == DatabaseType.POSTGRESQL || type == DatabaseType.COCKROACHDB;
    }

    private static int limitSeconds() {
        return (int) LIMIT.duration().toSeconds();
    }

    record unused() implements ConnectionHealth {}
}
