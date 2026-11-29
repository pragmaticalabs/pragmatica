// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.deadsurface.mintfixture;

import org.pragmatica.cluster.state.kvstore.KVCommand;

/// One `new` of the result (matcher branch 1: `invokespecial <init>`).
public final class NewFixture {
    public Object mint() {
        return new KVCommand.TransactionResult("id", true);
    }
}
