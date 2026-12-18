// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.dependency;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import org.pragmatica.aether.slice.ProvisioningContext;
import org.pragmatica.aether.slice.Slice;
import org.pragmatica.aether.slice.SliceCreationContext;
import org.pragmatica.aether.slice.SliceMethod;
import org.pragmatica.lang.Promise;

/// Test fixture, loaded by name from a slice jar: a generated-factory stand-in that records that it ran, under which
/// slice id, and provisions one resource through the slice-scoped facade, as a generated factory does.
public final class ProbingFactory {
    /// The slice id of every factory invocation, in order. Shared by every slice jar of a test: they all load this
    /// class from the same parent loader.
    public static final List<String> created = new CopyOnWriteArrayList<>();

    private ProbingFactory() {}

    public static Promise<Slice> probingSlice(SliceCreationContext ctx) {
        created.add(ctx.sliceId().or("unscoped"));

        return ctx.resources()
                  .provide(String.class, "probe", ProvisioningContext.provisioningContext())
                  .map(_ -> () -> List.<SliceMethod<?, ?>> of());
    }
}
