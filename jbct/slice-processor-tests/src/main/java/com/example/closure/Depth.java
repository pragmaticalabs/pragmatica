// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package com.example.closure;

/// Reached only as a component of a sealed variant (#4004).
public record Depth(int levels) {
    public static Depth depth(int levels) {
        return new Depth(levels);
    }
}
