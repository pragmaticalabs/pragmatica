// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.deadsurface.mintfixture;

import org.pragmatica.cluster.state.kvstore.KVCommand;

/// The outer class mints nothing; the nested record does, and its class file is `NestedRecordFixture$Inner`.
public final class NestedRecordFixture {
    public record Inner(String id) {
        public Object mint() {
            return new KVCommand.TransactionResult(id, true);
        }
    }
}
