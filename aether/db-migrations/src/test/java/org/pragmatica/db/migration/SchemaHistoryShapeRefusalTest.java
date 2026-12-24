// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.db.migration;

import java.util.List;
import java.util.Map;

import org.pragmatica.aether.resource.db.DatabaseConnectorConfig;
import org.pragmatica.aether.resource.db.DatabaseConnectorError;
import org.pragmatica.aether.resource.db.DatabaseType;
import org.pragmatica.aether.resource.db.PoolConfig;
import org.pragmatica.aether.resource.db.RowMapper;
import org.pragmatica.aether.resource.db.SqlConnector;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;

import org.junit.jupiter.api.Test;

import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;
import static org.assertj.core.api.Assertions.assertThat;


/// Which failures of the shape probe mean "a history table of an earlier version" (#2636). The recovery that refusal
/// names drops or renames the table, so no other failure may be taken for it.
class SchemaHistoryShapeRefusalTest {
    /// The SQL Server driver reports a missing column with a SQLSTATE outside class 42.
    @Test
    void bootstrap_sqlServerMissingColumn_isRefusedByName() {
        var missing = DatabaseConnectorError.QueryFailed.queryFailed("SELECT script_key",
                                                                     "Invalid column name 'script_key'.",
                                                                     none(),
                                                                     some("S0001")).unwrap();

        assertThat(bootstrapMessage(missing)).contains("no script_key column").contains("baseline");
    }

    @Test
    void bootstrap_lostConnectionDuringTheProbe_passesThrough() {
        var lost = DatabaseConnectorError.connectionFailed("Connection reset", none(), some("08S01"));

        assertThat(bootstrapMessage(lost)).isEqualTo(lost.message());
    }

    private static String bootstrapMessage(Cause probeFailure) {
        return SchemaHistoryRepository.schemaHistoryRepository()
                                      .bootstrap(new ProbeFailingConnector(probeFailure))
                                      .await()
                                      .fold(Cause::message, Object::toString);
    }

    /// A SQL Server whose history table is at the latest version; the shape probe fails with the given cause.
    private record ProbeFailingConnector(Cause probeFailure) implements SqlConnector {
        @Override
        public DatabaseConnectorConfig config() {
            return new DatabaseConnectorConfig(none(),
                                               some(DatabaseType.SQLSERVER),
                                               some("localhost"),
                                               none(),
                                               some("test"),
                                               none(),
                                               none(),
                                               PoolConfig.DEFAULT,
                                               Map.of(),
                                               none(),
                                               none());
        }

        @Override
        public Promise<Integer> update(String sql, Object... params) {
            return Promise.success(0);
        }

        @SuppressWarnings("unchecked")
        @Override
        public <T> Promise<Option<T>> queryOptional(String sql, RowMapper<T> mapper, Object... params) {
            return sql.contains("schema_version")
                   ? Promise.success((Option<T>) some(SchemaHistoryEvolution.LATEST_VERSION))
                   : probeFailure.promise();
        }

        @Override
        public <T> Promise<T> queryOne(String sql, RowMapper<T> mapper, Object... params) {
            return probeFailure.promise();
        }

        @Override
        public <T> Promise<List<T>> queryList(String sql, RowMapper<T> mapper, Object... params) {
            return probeFailure.promise();
        }

        @Override
        public Promise<int[]> batch(String sql, List<Object[]> paramsList) {
            return probeFailure.promise();
        }

        @Override
        public <T> Promise<T> transactional(TransactionCallback<T> callback) {
            return callback.execute(this);
        }

        @Override
        public Promise<Boolean> isHealthy() {
            return Promise.success(true);
        }
    }
}
