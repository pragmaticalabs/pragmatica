// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.resource.db.async;

import org.pragmatica.aether.resource.db.DatabaseConnectorError;
import org.pragmatica.aether.resource.db.RowMapper.RowAccessor;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.postgres.PgRow;

import static org.pragmatica.lang.Option.option;


final class PgRowAccessor implements RowAccessor {
    private final PgRow row;

    PgRowAccessor(PgRow row) {
        this.row = row;
    }

    @Override
    public Result<String> getString(String column) {
        try {
            return option(row.getString(column)).toResult(DatabaseConnectorError.queryFailed("getString(" + column + ")",
                                                                                             "Column value was NULL"));
        } catch (Exception e) {
            return DatabaseConnectorError.queryFailed("getString(" + column + ")", e).result();
        }
    }

    @Override
    public Result<Integer> getInt(String column) {
        try {
            return option(row.getInt(column)).toResult(DatabaseConnectorError.queryFailed("getInt(" + column + ")",
                                                                                          "Column value was NULL"));
        } catch (Exception e) {
            return DatabaseConnectorError.queryFailed("getInt(" + column + ")", e).result();
        }
    }

    @Override
    public Result<Long> getLong(String column) {
        try {
            return option(row.getLong(column)).toResult(DatabaseConnectorError.queryFailed("getLong(" + column + ")",
                                                                                           "Column value was NULL"));
        } catch (Exception e) {
            return DatabaseConnectorError.queryFailed("getLong(" + column + ")", e).result();
        }
    }

    @Override
    public Result<Double> getDouble(String column) {
        try {
            return option(row.getDouble(column)).toResult(DatabaseConnectorError.queryFailed("getDouble(" + column + ")",
                                                                                             "Column value was NULL"));
        } catch (Exception e) {
            return DatabaseConnectorError.queryFailed("getDouble(" + column + ")", e).result();
        }
    }

    @Override
    public Result<Boolean> getBoolean(String column) {
        try {
            return option(row.getBoolean(column)).toResult(DatabaseConnectorError.queryFailed("getBoolean(" + column
                                                                                             + ")",
                                                                                              "Column value was NULL"));
        } catch (Exception e) {
            return DatabaseConnectorError.queryFailed("getBoolean(" + column + ")", e).result();
        }
    }

    @Override
    public Result<byte[]> getBytes(String column) {
        try {
            return option(row.getBytes(column)).toResult(DatabaseConnectorError.queryFailed("getBytes(" + column + ")",
                                                                                            "Column value was NULL"));
        } catch (Exception e) {
            return DatabaseConnectorError.queryFailed("getBytes(" + column + ")", e).result();
        }
    }

    @Override
    public <V> Result<V> getObject(String column, Class<V> type) {
        try {
            var value = row.get(column, type);

            return option(value).toResult(DatabaseConnectorError.queryFailed("getObject(" + column
                                                                            + ", " + type.getSimpleName()
                                                                            + ")",
                                                                             "Column value was NULL"));
        } catch (Exception e) {
            return DatabaseConnectorError.queryFailed("getObject(" + column + ", " + type.getSimpleName() + ")",
                                                      e)
                                         .result();
        }
    }

    @Override
    public <V> Result<Option<V>> getOptional(String column, Class<V> type) {
        try {
            return Result.success(option(row.get(column, type)));
        } catch (Exception e) {
            return DatabaseConnectorError.queryFailed("getOptional(" + column + ", " + type.getSimpleName() + ")",
                                                      e)
                                         .result();
        }
    }
}
