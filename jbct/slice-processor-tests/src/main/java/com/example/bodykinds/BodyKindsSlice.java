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

    static BodyKindsSlice bodyKindsSlice() {
        return new BodyKindsSlice() {
            @Override
            public Promise<Kinds> echo(Kinds request) {
                return Promise.success(request);
            }
        };
    }
}
