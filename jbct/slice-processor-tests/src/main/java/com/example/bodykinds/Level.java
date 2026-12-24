// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package com.example.bodykinds;

/// An application enum with no UNKNOWN sentinel: an unrecognised ordinal must fail with a typed exception.
public enum Level {
    LOW,
    HIGH
}
