// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package com.example.uuidslice;

import java.io.File;

import org.pragmatica.aether.slice.annotation.Slice;
import org.pragmatica.lang.Promise;


/// Fixture for #4120 (C-4029-6): `File` is a concrete class no registered codec covers, so its slice must refuse to
/// load, naming the type. It never loads in a test that expects success. The name is from before #4459, when `UUID`
/// was such a class.
@Slice
public interface UuidSlice {
    Promise<String> byId(File id);

    static UuidSlice uuidSlice() {
        return new UuidSlice() {
            @Override
            public Promise<String> byId(File id) {
                return Promise.success(id.toString());
            }
        };
    }
}
