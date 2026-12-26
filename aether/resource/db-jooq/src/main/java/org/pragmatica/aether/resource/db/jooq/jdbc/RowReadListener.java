// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.resource.db.jooq.jdbc;

import org.pragmatica.lang.Contract;

import org.jooq.ExecuteContext;
import org.jooq.ExecuteListener;
import org.jooq.exception.DataAccessException;
import org.jooq.exception.SQLStateClass;

import static org.pragmatica.aether.resource.db.jooq.jdbc.FailureOutline.failureOutline;
import static org.pragmatica.lang.Option.option;


/// Marks what jOOQ raises after the statement has run. From that point on the failure comes from reading the rows,
/// and its text may quote a stored value. Failures of the statement itself (syntax, constraint, missing column) are
/// raised earlier and stay untouched.
@SuppressWarnings("JBCT-EX-01")  // jOOQ lets a listener replace a failure only with a RuntimeException
final class RowReadListener implements ExecuteListener {
    private static final String STATEMENT_RAN = RowReadListener.class.getName() + ".statementRan";

    @Contract
    @Override
    public void executeEnd(ExecuteContext context) {
        context.data(STATEMENT_RAN, Boolean.TRUE);
    }

    /// jOOQ reports one failure once per layer it passes, so an already marked failure is left as it is.
    @Contract
    @Override
    public void exception(ExecuteContext context) {
        if (option(context.data(STATEMENT_RAN)).isPresent() && !(context.exception() instanceof RowReadFailure)) {
            context.exception(new RowReadFailure(failureOutline(context.exception())));
        }
    }

    /// Reaches a transaction callback which reads through `tx.dsl()`, so it is the `DataAccessException` jOOQ documents,
    /// and it answers the SQLSTATE of the failure it replaces. The failure itself is not held.
    static final class RowReadFailure extends DataAccessException {
        private static final String NO_SQL_STATE = "00000";

        private final transient FailureOutline outline;

        private RowReadFailure(FailureOutline outline) {
            super("Row read failed");
            this.outline = outline;
        }

        FailureOutline outline() {
            return outline;
        }

        @Override
        public String sqlState() {
            return outline.sqlState()
                          .or(NO_SQL_STATE);
        }

        @Override
        public SQLStateClass sqlStateClass() {
            return outline.sqlState()
                          .map(SQLStateClass::fromCode)
                          .or(SQLStateClass.NONE);
        }
    }
}
