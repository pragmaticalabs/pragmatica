// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package com.example.closure;

import org.pragmatica.aether.slice.annotation.Slice;
import org.pragmatica.lang.Promise;


/// Fixture for the codec closure (#4004): the signature names [Canvas] only.
@Slice
public interface CanvasSlice {
    Promise<Canvas> paint(Canvas request);

    static CanvasSlice canvasSlice() {
        return new CanvasSlice() {
            @Override
            public Promise<Canvas> paint(Canvas request) {
                return Promise.success(request);
            }
        };
    }
}
