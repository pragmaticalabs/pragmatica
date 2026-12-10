// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package com.example.bodycodec;

/// One primitive and one String component: the smallest record whose binary body has a field tag to disagree about.
public record Probe(int count, String label) {
    public static Probe probe(int count, String label) {
        return new Probe(count, label);
    }
}
