// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package com.example.closure;

/// Reached only as a `List` element (#4004).
public record Leaf(String name) {
    public static Leaf leaf(String name) {
        return new Leaf(name);
    }
}
