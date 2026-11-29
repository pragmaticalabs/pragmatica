// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.deadsurface.mintfixture;

import static org.pragmatica.cluster.state.kvstore.KVCommand.TransactionResult.transactionResult;
import static org.pragmatica.lang.Option.none;

/// One static-imported call of the factory (branch 2: `invokestatic transactionResult`).
public final class FactoryFixture {
    public Object mint() {
        return transactionResult("id", none());
    }
}
