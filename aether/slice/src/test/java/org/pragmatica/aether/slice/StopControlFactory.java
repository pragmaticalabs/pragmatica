// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice;

import java.util.List;

import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;

/// Test fixture, loaded by name from a slice jar: a generated-factory stand-in whose slice's `stop()` does whatever
/// the test installed in [StopControl#stop], and counts how often it was asked to. The test copies this class and its
/// nested slice into the slice jar, so the slice is defined by the slice class loader, as a real slice is.
public final class StopControlFactory {
    private StopControlFactory() {}

    public static Promise<Slice> stopControlSlice(SliceCreationContext ctx) {
        return Promise.success(new ControlledSlice());
    }

    private record ControlledSlice() implements Slice {
        @Override
        public Promise<Unit> stop() {
            StopControl.stopCalls.incrementAndGet();

            return StopControl.stop.get();
        }

        @Override
        public List<SliceMethod<?, ?>> methods() {
            return List.of();
        }
    }
}
