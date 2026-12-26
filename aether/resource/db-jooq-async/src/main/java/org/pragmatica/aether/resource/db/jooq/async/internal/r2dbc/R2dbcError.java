/*
 *  Copyright (c) 2025 Sergiy Yevtushenko.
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
 *
 */
package org.pragmatica.aether.resource.db.jooq.async.internal.r2dbc;

import java.sql.SQLException;

import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.utils.SqlStates;

import io.r2dbc.spi.R2dbcDataIntegrityViolationException;
import io.r2dbc.spi.R2dbcException;
import io.r2dbc.spi.R2dbcTimeoutException;
import io.r2dbc.spi.R2dbcTransientException;
import org.jooq.exception.DataTypeException;
import org.jooq.exception.MappingException;

import static org.pragmatica.aether.resource.db.jooq.async.internal.r2dbc.R2dbcError.DatabaseFailure.databaseFailure;


/// Typed error causes for R2DBC operations.
/// Maps common R2DBC exceptions to domain-friendly error types.
public sealed interface R2dbcError extends Cause {
    /// Connection to database failed.
    record ConnectionFailed(String message, Option<String> sqlState) implements R2dbcError, Cause.Transient {
        @Override
        public String clientMessage() {
            return "Database connection failed";
        }

        public ConnectionFailed(String message) {
            this(message, Option.none());
        }

        @Override
        public String message() {
            return "Connection failed: " + message;
        }
    }

    /// SQL query execution failed.
    record QueryFailed(String message, Option<String> sqlState) implements R2dbcError {
        @Override
        public String clientMessage() {
            return "Database query failed";
        }

        public QueryFailed(String message) {
            this(message, Option.none());
        }

        public static QueryFailed queryFailed(String message) {
            return new QueryFailed(message);
        }

        @Override
        public String message() {
            return "Query failed: " + message;
        }
    }

    /// Database constraint violation (unique, foreign key, etc).
    record ConstraintViolation(String constraint, Option<String> sqlState) implements R2dbcError {
        @Override
        public String clientMessage() {
            return "Database constraint violated";
        }

        public ConstraintViolation(String constraint) {
            this(constraint, Option.none());
        }

        @Override
        public String message() {
            return "Constraint violation: " + constraint;
        }
    }

    /// Operation timeout exceeded.
    record Timeout(String operation) implements R2dbcError, Cause.Transient {
        @Override
        public String clientMessage() {
            return "Database operation timed out";
        }

        @Override
        public String message() {
            return "Timeout: " + operation;
        }
    }

    /// Query returned no result when one was expected.
    enum NoResult implements R2dbcError {
        INSTANCE;
        @Override
        public String message() {
            return "Query returned no result when one was expected";
        }
    }

    /// Query returned multiple results when single was expected.
    record MultipleResults(int count) implements R2dbcError {
        @Override
        public String message() {
            return "Expected single result but got " + count;
        }
    }

    /// General database failure (catch-all for unexpected errors).
    record DatabaseFailure(Throwable cause) implements R2dbcError {
        @Override
        public String clientMessage() {
            return "Database operation failed";
        }

        public static DatabaseFailure databaseFailure(Throwable cause) {
            return new DatabaseFailure(cause);
        }

        @Override
        public String message() {
            return "Database operation failed: " + Option.option(cause.getMessage()).or(() -> cause.getClass()
                                                                                                   .getName());
        }
    }

    /// Maps R2DBC exceptions to typed R2dbcError causes.
    ///
    /// @param throwable Exception to map
    ///
    /// @return Corresponding R2dbcError
    static R2dbcError fromException(Throwable throwable) {
        return classify(driverException(throwable), throwable, false);
    }

    /// Maps R2DBC exceptions with context to typed R2dbcError causes.
    ///
    /// @param throwable Exception to map
    /// @param ignored Ignored parameter for API compatibility (SQL removed for security)
    ///
    /// @return Corresponding R2dbcError
    @SuppressWarnings("unused")
    static R2dbcError fromException(Throwable throwable, String ignored) {
        return classify(driverException(throwable), throwable, true);
    }

    /// Maps the failure of a row-returning query. What fails while jOOQ reads a column may quote the stored value, so
    /// it is answered by the class of the innermost cause only; a failure of the statement itself is mapped as by
    /// [#fromException(Throwable, String)].
    ///
    /// @param throwable Exception raised by the row stream
    /// @param sql Statement text, not reported
    ///
    /// @return Corresponding R2dbcError
    static R2dbcError fromRowStream(Throwable throwable, String sql) {
        return fieldReadFailure(throwable).map(failure -> conversionFailed(rootCause(failure)))
                               .or(() -> fromException(throwable, sql));
    }

    /// jOOQ wraps a column read failure in an `SQLException` of its own, above whatever the converter or the driver
    /// raised. A statement failure has the driver's `R2dbcException` above any `SQLException`. This relies on how jOOQ
    /// wraps, and is pinned by a test that fetches from a real database.
    private static Option<Throwable> fieldReadFailure(Throwable throwable) {
        return switch (throwable) {
            case R2dbcException _ -> Option.none();
            case SQLException e -> Option.some(e);
            default -> Option.option(throwable.getCause()).flatMap(R2dbcError::fieldReadFailure);
        };
    }

    private static Throwable rootCause(Throwable throwable) {
        return Option.option(throwable.getCause())
                     .map(R2dbcError::rootCause)
                     .or(throwable);
    }

    /// The R2DBC exception a failure carries: the failure itself, or the one a wrapping layer (jOOQ's
    /// `DataAccessException`) holds as its cause. The SQLSTATE and the transient / constraint classification live
    /// on that exception, so reading only the outermost one loses them.
    private static Option<R2dbcException> driverException(Throwable throwable) {
        return throwable instanceof R2dbcException e
               ? Option.some(e)
               : Option.option(throwable.getCause()).flatMap(R2dbcError::driverException);
    }

    private static R2dbcError classify(Option<R2dbcException> driver, Throwable throwable, boolean queryContext) {
        return driver.map(e -> classifyDriver(e, queryContext))
                     .or(() -> driverless(throwable));
    }

    private static R2dbcError driverless(Throwable throwable) {
        return throwable instanceof DataTypeException || throwable instanceof MappingException
               ? conversionFailed(throwable)
               : databaseFailure(throwable);
    }

    /// A row which could not be converted to its record type. The error's text may quote the stored value, so only
    /// its class is kept.
    static R2dbcError conversionFailed(Throwable error) {
        return new QueryFailed("Row conversion failed: " + error.getClass().getSimpleName());
    }

    private static R2dbcError classifyDriver(R2dbcException e, boolean queryContext) {
        var sqlState = Option.option(e.getSqlState());

        return switch (e) {
            case R2dbcTimeoutException _ -> new Timeout(e.getMessage());
            case R2dbcDataIntegrityViolationException _ -> new ConstraintViolation(e.getMessage(), sqlState);
            case R2dbcTransientException _ -> new ConnectionFailed(e.getMessage(), sqlState);
            default -> classifyBySqlState(e, sqlState, queryContext);
        };
    }

    private static R2dbcError classifyBySqlState(R2dbcException e, Option<String> sqlState, boolean queryContext) {
        if (sqlState.filter(SqlStates::isTransient).isPresent()) {
            return new ConnectionFailed(e.getMessage(), sqlState);
        }

        return queryContext
               ? new QueryFailed(e.getMessage(), sqlState)
               : databaseFailure(e);
    }
}
