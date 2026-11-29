// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.deadsurface.mintfixture;

import java.util.function.BiFunction;

import org.pragmatica.cluster.state.kvstore.KVCommand;

/// Two constructor references: javac shares one constant-pool handle between them, so only a per-instruction count reads 2 (branch 3,
/// `REF_newInvokeSpecial` as an `invokedynamic` bootstrap argument).
public final class CtorRefFixture {
    public Object first() {
        BiFunction<String, Boolean, KVCommand.TransactionResult> maker = KVCommand.TransactionResult::new;

        return maker.apply("a", true);
    }

    public Object second() {
        BiFunction<String, Boolean, KVCommand.TransactionResult> maker = KVCommand.TransactionResult::new;

        return maker.apply("b", false);
    }
}
