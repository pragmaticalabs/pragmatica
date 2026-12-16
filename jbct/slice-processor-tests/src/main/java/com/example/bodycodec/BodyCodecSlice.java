// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package com.example.bodycodec;

import org.pragmatica.aether.slice.annotation.Slice;
import org.pragmatica.lang.Promise;


/// Fixture for the binary-body wire tests: its generated factory registers the slice-side codec for [Probe].
@Slice
public interface BodyCodecSlice {
    Promise<Probe> echo(Probe request);

    static BodyCodecSlice bodyCodecSlice() {
        return new BodyCodecSlice() {
            @Override
            public Promise<Probe> echo(Probe request) {
                return Promise.success(request);
            }
        };
    }
}
