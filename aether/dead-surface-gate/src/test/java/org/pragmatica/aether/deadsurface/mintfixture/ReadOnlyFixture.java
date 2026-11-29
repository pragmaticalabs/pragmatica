// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.deadsurface.mintfixture;

import org.pragmatica.cluster.state.kvstore.KVCommand;

/// Counting what must NOT be there: reads, a type test and a class literal mint nothing, so this class is absent from the map.
public final class ReadOnlyFixture {
    public boolean accepted(Object candidate) {
        return candidate instanceof KVCommand.TransactionResult result && result.accepted();
    }

    public Class<?> type() {
        return KVCommand.TransactionResult.class;
    }

    public java.util.function.Predicate<KVCommand.TransactionResult> reader() {
        return KVCommand.TransactionResult::accepted;
    }
}
