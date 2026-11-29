// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.deadsurface.mintfixture;

import java.util.function.Supplier;

import org.pragmatica.cluster.state.kvstore.KVCommand;

/// A `new` inside a lambda body: the synthetic method is in this class, so it is counted here once (branch 1).
public final class LambdaFixture {
    public Supplier<Object> mint() {
        return () -> new KVCommand.TransactionResult("id", true);
    }
}
