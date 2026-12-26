// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.testkit.failedload;

import java.util.List;

import org.pragmatica.aether.slice.Slice;
import org.pragmatica.aether.slice.SliceCreationContext;
import org.pragmatica.aether.slice.SliceMethod;
import org.pragmatica.aether.testkit.trackedresource.TrackedResource;
import org.pragmatica.lang.Promise;
import org.pragmatica.serialization.SliceCodec;


/// Loaded by name from the throw-away slice jar: opens a resource of the slice's own type and one the node provides, and
/// is then created and registered. Its `codec(parent)`, the next step of the load, throws when the probe says so.
public final class ResourceHoldingFactory {
    private ResourceHoldingFactory() {}

    public static Promise<Slice> resourceHoldingSlice(SliceCreationContext ctx) {
        return ctx.resources()
                  .provide(OwnResource.class, "own.resource")
                  .flatMap(_ -> ctx.resources().provide(TrackedResource.class, "tracked.resource"))
                  .map(_ -> new ResourceHoldingSlice());
    }

    private static final class ResourceHoldingSlice implements Slice {
        @Override
        public List<SliceMethod<?, ?>> methods() {
            return List.of();
        }

        @Override
        public SliceCodec codec(SliceCodec parent) {
            if (FailedLoadProbe.codecThrows()) {
                throw new IllegalStateException("codec(parent) blew up after the resources were opened");
            }

            return parent;
        }
    }
}
