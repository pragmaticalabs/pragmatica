// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// See LICENSE in the repository root for full terms.
package org.pragmatica.jdbc;

import java.sql.SQLException;

import org.pragmatica.lang.Cause;
import org.pragmatica.lang.utils.SqlStates;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// #2438: what a server SQLSTATE means for a caller is decided by one classifier, `SqlStates`, for every database
/// family. This holds both `JdbcError.fromException` overloads to it for a plain `SQLException` carrying each state
/// (no typed subclass, so the SQLSTATE alone decides): the mapped type follows `SqlStates.classify` and transience
/// follows `SqlStates.isTransient`. `08007` and `08P01` are class 08 but never retried; `57P01` is not class 08 but is.
class JdbcErrorSqlStatesParityTest {
    static final String[] STATES = {
        "08001", "08003", "08004", "08006", "08007", "08P01", "23505", "40001", "40P01", "53200", "53300", "57P01", "57P02", "57P03",
        "57P04", "57014", "42601", "XX000"
    };

    @Test
    void fromExceptionWithoutSql_agreesWithSqlStates_forEveryState() {
        for (var state : STATES) {
            var error = JdbcError.fromException(new SQLException("probe", state));

            assertAgrees(state, error, JdbcError.DatabaseFailure.class);
        }
    }

    @Test
    void fromExceptionWithSql_agreesWithSqlStates_forEveryState() {
        for (var state : STATES) {
            var error = JdbcError.fromException(new SQLException("probe", state), "select 1");

            assertAgrees(state, error, JdbcError.QueryFailed.class);
        }
    }

    @Test
    void unretryableConnectionStates_areNotTransient() {
        for (var state : new String[] {"08007", "08P01", "57014"}) {
            assertThat(JdbcError.fromException(new SQLException("probe", state)).isTransient()).as(state).isFalse();
            assertThat(JdbcError.fromException(new SQLException("probe", state), "select 1").isTransient()).as(state).isFalse();
        }
    }

    @Test
    void transientStates_areTransient() {
        for (var state : new String[] {"08006", "08001", "57P01", "53300", "40001"}) {
            assertThat(JdbcError.fromException(new SQLException("probe", state)).isTransient()).as(state).isTrue();
            assertThat(JdbcError.fromException(new SQLException("probe", state), "select 1").isTransient()).as(state).isTrue();
        }
    }

    @Test
    void absentSqlState_isNotTransient() {
        assertThat(JdbcError.fromException(new SQLException("probe")).isTransient()).isFalse();
        assertThat(JdbcError.fromException(new SQLException("probe"), "select 1").isTransient()).isFalse();
    }

    private static void assertAgrees(String state, JdbcError error, Class<? extends JdbcError> otherType) {
        assertThat(error.isTransient()).as("%s via %s", state, error.getClass().getSimpleName()).isEqualTo(SqlStates.isTransient(state));
        assertThat(error).as(state).isInstanceOf(expectedType(SqlStates.classify(state), otherType));
    }

    private static Class<? extends Cause> expectedType(SqlStates.Kind kind, Class<? extends JdbcError> otherType) {
        return switch (kind) {
            case CONSTRAINT_VIOLATION -> JdbcError.ConstraintViolation.class;
            case ROLLBACK -> JdbcError.TransactionRollback.class;
            case TRANSIENT_CONNECTION -> JdbcError.ConnectionFailed.class;
            case OTHER -> otherType;
        };
    }
}
