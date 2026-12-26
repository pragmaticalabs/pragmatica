// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.resource.db.jooq.jdbc;

import org.pragmatica.lang.Contract;

import org.jooq.ExecuteContext;
import org.jooq.ExecuteListener;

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
            context.exception(new RowReadFailure(context.exception()));
        }
    }

    /// The original failure is held as a field, not as the Java cause, so no log or stack trace renders its text.
    static final class RowReadFailure extends RuntimeException {
        private final transient Throwable origin;

        private RowReadFailure(Throwable origin) {
            super("Row read failed");
            this.origin = origin;
        }

        Throwable origin() {
            return origin;
        }
    }
}
