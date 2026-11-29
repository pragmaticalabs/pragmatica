// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.deadsurface.mintfixture;

/// One fully qualified, line-broken `new`: it compiles to the same instruction as a plain one (branch 1).
public final class QualifiedNewFixture {
    public Object mint() {
        return new org.pragmatica.cluster.state.kvstore.KVCommand
            .TransactionResult("id", true);
    }
}
