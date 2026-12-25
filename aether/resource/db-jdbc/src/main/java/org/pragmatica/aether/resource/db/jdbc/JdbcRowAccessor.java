// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.resource.db.jdbc;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Calendar;
import java.util.TimeZone;

import org.pragmatica.aether.resource.db.DatabaseConnectorError;
import org.pragmatica.aether.resource.db.RowMapper.RowAccessor;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;

import static org.pragmatica.lang.Option.option;


final class JdbcRowAccessor implements RowAccessor {
    private static final TimeZone UTC = TimeZone.getTimeZone("UTC");

    private final ResultSet rs;

    JdbcRowAccessor(ResultSet rs) {
        this.rs = rs;
    }

    @Override
    public Result<String> getString(String column) {
        try {
            return option(rs.getString(column)).toResult(nullValue("getString(" + column + ")"));
        } catch (SQLException e) {
            return DatabaseConnectorError.queryFailed("getString(" + column + ")", e).result();
        }
    }

    @Override
    public Result<Integer> getInt(String column) {
        try {
            var value = rs.getInt(column);

            return rs.wasNull()
                   ? DatabaseConnectorError.queryFailed("getInt(" + column + ")", "Column value was NULL").result()
                   : Result.success(value);
        } catch (SQLException e) {
            return DatabaseConnectorError.queryFailed("getInt(" + column + ")", e).result();
        }
    }

    @Override
    public Result<Long> getLong(String column) {
        try {
            var value = rs.getLong(column);

            return rs.wasNull()
                   ? DatabaseConnectorError.queryFailed("getLong(" + column + ")", "Column value was NULL").result()
                   : Result.success(value);
        } catch (SQLException e) {
            return DatabaseConnectorError.queryFailed("getLong(" + column + ")", e).result();
        }
    }

    @Override
    public Result<Double> getDouble(String column) {
        try {
            var value = rs.getDouble(column);

            return rs.wasNull()
                   ? DatabaseConnectorError.queryFailed("getDouble(" + column + ")", "Column value was NULL").result()
                   : Result.success(value);
        } catch (SQLException e) {
            return DatabaseConnectorError.queryFailed("getDouble(" + column + ")", e).result();
        }
    }

    @Override
    public Result<Boolean> getBoolean(String column) {
        try {
            var value = rs.getBoolean(column);

            return rs.wasNull()
                   ? DatabaseConnectorError.queryFailed("getBoolean(" + column + ")", "Column value was NULL").result()
                   : Result.success(value);
        } catch (SQLException e) {
            return DatabaseConnectorError.queryFailed("getBoolean(" + column + ")", e).result();
        }
    }

    @Override
    public Result<byte[]> getBytes(String column) {
        try {
            return option(rs.getBytes(column)).toResult(nullValue("getBytes(" + column + ")"));
        } catch (SQLException e) {
            return DatabaseConnectorError.queryFailed("getBytes(" + column + ")", e).result();
        }
    }

    @Override
    public <V> Result<V> getObject(String column, Class<V> type) {
        var context = "getObject(" + column + ", " + type.getSimpleName() + ")";

        return readNullable(column, type, context).flatMap(value -> value.toResult(nullValue(context)));
    }

    @Override
    public <V> Result<Option<V>> getOptional(String column, Class<V> type) {
        return readNullable(column, type, "getOptional(" + column + ", " + type.getSimpleName() + ")");
    }

    private <V> Result<Option<V>> readNullable(String column, Class<V> type, String context) {
        return type == Instant.class
               ? readInstant(column, type, context)
               : readValue(column, type, context);
    }

    /// An `Instant` is read with a UTC-calendar `getTimestamp`, mirroring the UTC-calendar binding of the connector's
    /// parameter binding: a `timestamptz` and a `timestamp` column both yield the stored UTC instant on every JVM zone.
    private <V> Result<Option<V>> readInstant(String column, Class<V> type, String context) {
        try {
            var stored = option(rs.getTimestamp(column, Calendar.getInstance(UTC)));

            return Result.success(stored.map(Timestamp::toInstant).map(type::cast));
        } catch (Exception e) {
            return DatabaseConnectorError.queryFailed(context, e).result();
        }
    }

    /// Catches more than `SQLException`: a driver may answer an impossible conversion with a runtime exception.
    private <V> Result<Option<V>> readValue(String column, Class<V> type, String context) {
        try {
            return Result.success(option(rs.getObject(column, type)));
        } catch (Exception e) {
            return DatabaseConnectorError.queryFailed(context, e).result();
        }
    }

    private static DatabaseConnectorError nullValue(String context) {
        return DatabaseConnectorError.queryFailed(context, "Column value was NULL");
    }
}
