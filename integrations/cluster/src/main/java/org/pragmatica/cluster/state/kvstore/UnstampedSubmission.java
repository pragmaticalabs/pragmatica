// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.cluster.state.kvstore;

import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.utils.Causes;


/// The applier refused a batch with commands because its id carries no submission stamp (#4334), so it cannot be ordered against the committed
/// state. Terminal: the id never gains a stamp.
public record UnstampedSubmission(String batchId, String message) implements Cause.Terminal {
    static final Fn1<UnstampedSubmission, String> FACTORY = Causes.forOneValue("Batch %s carries no submission stamp",
                                                                               UnstampedSubmission::new);

    public static UnstampedSubmission unstampedSubmission(String batchId) {
        return FACTORY.apply(batchId);
    }
}
