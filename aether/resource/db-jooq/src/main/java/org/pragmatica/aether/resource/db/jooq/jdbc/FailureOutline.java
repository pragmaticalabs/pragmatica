// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.resource.db.jooq.jdbc;

import java.sql.SQLException;
import java.sql.SQLTimeoutException;

import org.pragmatica.aether.resource.db.jooq.jdbc.RowReadListener.RowReadFailure;
import org.pragmatica.lang.Option;

import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.option;


/// What is kept of a failure the driver did not report for the statement: a class and a SQLSTATE. Its text, its causes
/// and its stack trace may quote a stored value.
///
/// @param type class of the first [SQLException] in the chain that can be classified, else of the innermost cause
/// @param sqlState SQLSTATE of that [SQLException]
record FailureOutline(Class<? extends Throwable> type, Option<String> sqlState) {
    static FailureOutline failureOutline(Throwable throwable) {
        return switch (throwable) {
            case RowReadFailure failure -> failure.outline();
            case SQLException e when isClassifiable(e) -> new FailureOutline(e.getClass(), option(e.getSQLState()));
            default -> option(throwable.getCause()).map(FailureOutline::failureOutline).or(() -> new FailureOutline(throwable.getClass(),
                                                                                                                    none()));
        };
    }

    boolean isTimeout() {
        return SQLTimeoutException.class.isAssignableFrom(type);
    }

    private static boolean isClassifiable(SQLException e) {
        return e instanceof SQLTimeoutException || option(e.getSQLState()).isPresent();
    }
}
