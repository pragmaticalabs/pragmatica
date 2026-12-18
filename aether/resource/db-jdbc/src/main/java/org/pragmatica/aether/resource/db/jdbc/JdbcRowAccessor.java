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
            var value = rs.getString(column);

            return rs.wasNull()
                   ? Result.success("")
                   : Result.success(option(value).or(""));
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
            var value = rs.getBytes(column);

            return rs.wasNull()
                   ? Result.success(new byte[0])
                   : Result.success(option(value).or(new byte[0]));
        } catch (SQLException e) {
            return DatabaseConnectorError.queryFailed("getBytes(" + column + ")", e).result();
        }
    }

    @Override
    public <V> Result<V> getObject(String column, Class<V> type) {
        var context = "getObject(" + column + ", " + type.getSimpleName() + ")";

        return type == Instant.class
               ? readInstant(column, context).map(type::cast)
               : readValue(column, type, context);
    }

    /// An `Instant` is read with a UTC-calendar `getTimestamp`, mirroring the UTC-calendar binding of the connector's
    /// parameter binding: a `timestamptz` and a `timestamp` column both yield the stored UTC instant on every JVM zone.
    private Result<Instant> readInstant(String column, String context) {
        try {
            return option(rs.getTimestamp(column,
                                          Calendar.getInstance(UTC))).map(Timestamp::toInstant)
                         .toResult(nullValue(context));
        } catch (SQLException e) {
            return DatabaseConnectorError.queryFailed(context, e).result();
        }
    }

    private <V> Result<V> readValue(String column, Class<V> type, String context) {
        try {
            return option(rs.getObject(column, type)).toResult(nullValue(context));
        } catch (SQLException e) {
            return DatabaseConnectorError.queryFailed(context, e).result();
        }
    }

    private static DatabaseConnectorError nullValue(String context) {
        return DatabaseConnectorError.queryFailed(context, "Column value was NULL");
    }
}
