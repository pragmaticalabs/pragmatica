// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.db.migration;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import org.pragmatica.aether.resource.db.DatabaseConnectorConfig;
import org.pragmatica.aether.resource.db.DatabaseConnectorError;
import org.pragmatica.aether.resource.db.DatabaseType;
import org.pragmatica.aether.resource.db.PoolConfig;
import org.pragmatica.aether.resource.db.RowMapper;
import org.pragmatica.aether.resource.db.SqlConnector;
import org.pragmatica.db.migration.ParsedMigration.MigrationType;
import org.pragmatica.db.migration.SchemaHistoryRepository.AppliedMigration;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.SqlStates;

import org.junit.jupiter.api.Test;

import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;
import static org.assertj.core.api.Assertions.assertThat;


/// #2438: what a server SQLSTATE means for a caller is decided by one classifier, `SqlStates`. This holds the history
/// insert's collision check to it: a failed insert is a [MigrationError.HistoryRowCollision] exactly when the failure
/// is a typed constraint violation, or its SQLSTATE is a constraint violation by `SqlStates.classify`, or (SQLite
/// drivers carry no usable SQLSTATE) its message reads `UNIQUE constraint failed`. Class `23` is read whole, so
/// `23503` and `23502` count as collisions too: the verdict the check always had.
class HistoryRowCollisionClassificationTest {
    private static final String[] STATES = {"23505",
                                            "23503",
                                            "23502",
                                            "23000",
                                            "40001",
                                            "40P01",
                                            "08006",
                                            "08007",
                                            "08P01",
                                            "53300",
                                            "57P01",
                                            "57014",
                                            "42601",
                                            "XX000"};

    private static final AppliedMigration ROW = AppliedMigration.appliedMigration(1,
                                                                                  MigrationType.VERSIONED,
                                                                                  "a",
                                                                                  "V1__a.sql",
                                                                                  1L,
                                                                                  "node",
                                                                                  0L,
                                                                                  0);

    @Test
    void sqlStateAlone_isCollisionExactlyWhenSqlStatesSaysConstraintViolation() {
        for (var state : STATES) {
            var failure = DatabaseConnectorError.queryFailed("INSERT", "boom", none(), some(state));

            assertThat(isCollision(failure)).as(state)
                      .isEqualTo(SqlStates.classify(state) == SqlStates.Kind.CONSTRAINT_VIOLATION);
        }
    }

    @Test
    void constraintStates_areCollisions() {
        for (var state : new String[]{"23505", "23503", "23502"}) {
            assertThat(isCollision(DatabaseConnectorError.queryFailed("INSERT",
                                                                      "boom",
                                                                      none(),
                                                                      some(state)))).as(state)
                      .isTrue();
        }
    }

    @Test
    void transientAndOtherStates_keepTheirCause() {
        for (var state : new String[]{"40001", "08006", "08007", "53300", "57P01", "57014", "42601"}) {
            var failure = DatabaseConnectorError.queryFailed("INSERT", "boom", none(), some(state));

            assertThat(collisionOutcome(failure)).as(state).isSameAs(failure);
        }
    }

    @Test
    void typedConstraintViolation_withoutSqlState_isCollision() {
        assertThat(isCollision(DatabaseConnectorError.constraintViolation("pk", "duplicate key", none()))).isTrue();
    }

    @Test
    void sqliteMessageWithoutSqlState_isCollision() {
        var failure = DatabaseConnectorError.queryFailed("INSERT",
                                                         "UNIQUE constraint failed: aether_schema_history.version",
                                                         none(),
                                                         none());

        assertThat(isCollision(failure)).isTrue();
    }

    @Test
    void sqliteMessageBesideAnUnrelatedSqlState_isStillCollision() {
        var failure = DatabaseConnectorError.queryFailed("INSERT",
                                                         "UNIQUE constraint failed: aether_schema_history.version",
                                                         none(),
                                                         some("HY000"));

        assertThat(isCollision(failure)).isTrue();
    }

    @Test
    void noSqlStateAndAnotherMessage_keepsItsCause() {
        var failure = DatabaseConnectorError.queryFailed("INSERT", "connection reset", none(), none());

        assertThat(collisionOutcome(failure)).isSameAs(failure);
    }

    private static boolean isCollision(Cause failure) {
        return collisionOutcome(failure) instanceof MigrationError.HistoryRowCollision;
    }

    private static Cause collisionOutcome(Cause failure) {
        return SchemaHistoryRepository.schemaHistoryRepository()
                                      .recordMigration(new FailingInsert(failure),
                                                       ROW)
                                      .await()
                                      .fold(cause -> cause,
                                            _ -> DatabaseConnectorError.timeout("unexpected success"));
    }

    /// A session whose every update fails as scripted; the collision check reads nothing else.
    private record FailingInsert(Cause failure) implements SqlConnector {
        @Override
        public <T> Promise<T> pinned(Duration statementTimeout,
                                     TransactionCallback<T> body,
                                     TransactionCallback<Unit> release) {
            return body.execute(this);
        }

        @Override
        public <T> Promise<T> queryOne(String sql, RowMapper<T> mapper, Object... params) {
            return failure.promise();
        }

        @Override
        public <T> Promise<Option<T>> queryOptional(String sql, RowMapper<T> mapper, Object... params) {
            return Promise.success(none());
        }

        @Override
        public Promise<Integer> update(String sql, Object... params) {
            return failure.promise();
        }

        @Override
        public <T> Promise<List<T>> queryList(String sql, RowMapper<T> mapper, Object... params) {
            return Promise.success(List.of());
        }

        @Override
        public Promise<int[]> batch(String sql, List<Object[]> paramsList) {
            return Promise.success(new int[0]);
        }

        @Override
        public <T> Promise<T> transactional(TransactionCallback<T> callback) {
            return callback.execute(this);
        }

        @Override
        public DatabaseConnectorConfig config() {
            return new DatabaseConnectorConfig(none(),
                                               some(DatabaseType.H2),
                                               some("localhost"),
                                               none(),
                                               some("test"),
                                               none(),
                                               none(),
                                               PoolConfig.DEFAULT,
                                               Map.of(),
                                               none(),
                                               none(),
                                               none());
        }

        @Override
        public Promise<Boolean> isHealthy() {
            return Promise.success(true);
        }
    }
}
