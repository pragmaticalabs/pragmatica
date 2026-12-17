// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.dependency;

import java.util.List;

import org.pragmatica.aether.slice.Slice;
import org.pragmatica.aether.slice.SliceCreationContext;
import org.pragmatica.aether.slice.SliceMethod;
import org.pragmatica.lang.Promise;

/// Test fixture whose `.class` bytes are packaged INTO the slice jar, so the slice's own class loader defines it (the
/// loader is child-first) and the slice it returns reports that loader. Stateless on purpose: a copy defined by the
/// slice loader shares no static state with the test's copy.
public final class LoaderProbeFactory {
    private LoaderProbeFactory() {}

    public static Promise<Slice> loaderProbeSlice(SliceCreationContext ctx) {
        return Promise.success(() -> List.<SliceMethod<?, ?>> of());
    }
}
