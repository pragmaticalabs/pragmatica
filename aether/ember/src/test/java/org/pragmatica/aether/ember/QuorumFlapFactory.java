// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.ember;

import org.pragmatica.aether.slice.Slice;
import org.pragmatica.aether.slice.SliceCreationContext;
import org.pragmatica.lang.Promise;

/// The slice class of [EmberQuorumFlapServesAgainTest]. Public and named `<Name>Factory` with a `<name>Slice` method because that is the shape
/// `SliceFactory` looks for.
public final class QuorumFlapFactory {
    private QuorumFlapFactory() {}

    public static Promise<Slice> quorumFlapSlice(SliceCreationContext context) {
        return EmberQuorumFlapServesAgainTest.answering();
    }
}
