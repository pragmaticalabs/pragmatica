// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package com.example.closure;

/// A sealed type reached only as a `Map` value (#4004).
public sealed interface Figure {
    record Circle(Shade shade) implements Figure {}

    record Square(Depth depth) implements Figure {}
}
