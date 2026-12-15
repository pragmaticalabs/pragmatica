// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package com.example.bodykinds;

import org.pragmatica.aether.slice.annotation.Slice;
import org.pragmatica.lang.Promise;

/// Fixture for the binary-body wire tests that need every inline field kind and both enum read forms: its generated
/// factory registers the slice-side codecs for [Kinds], [Level] and [Mood].
@Slice
public interface BodyKindsSlice {
    Promise<Kinds> echo(Kinds request);

    // Nested enum types are not collected from record components: naming them as parameter types is what registers
    // their codecs in the generated factory, which the wire tests need to encode a `Kinds`.
    Promise<Level> level(Level request);

    Promise<Mood> mood(Mood request);

    static BodyKindsSlice bodyKindsSlice() {
        return new BodyKindsSlice() {
            @Override
            public Promise<Kinds> echo(Kinds request) {
                return Promise.success(request);
            }

            @Override
            public Promise<Level> level(Level request) {
                return Promise.success(request);
            }

            @Override
            public Promise<Mood> mood(Mood request) {
                return Promise.success(request);
            }
        };
    }
}
