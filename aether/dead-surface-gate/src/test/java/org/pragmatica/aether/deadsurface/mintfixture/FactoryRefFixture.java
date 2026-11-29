// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.deadsurface.mintfixture;

import java.util.function.BiFunction;

import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVCommand.Refusal;
import org.pragmatica.lang.Option;

/// A method reference to the factory (branch 3, `REF_invokeStatic` as an `invokedynamic` bootstrap argument).
public final class FactoryRefFixture {
    public Object mint() {
        BiFunction<String, Option<Refusal>, KVCommand.TransactionResult> maker = KVCommand.TransactionResult::transactionResult;

        return maker.apply("id", Option.none());
    }
}
