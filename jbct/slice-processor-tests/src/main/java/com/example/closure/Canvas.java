// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package com.example.closure;

import java.util.List;
import java.util.Map;

import org.pragmatica.lang.Option;


/// Every type below this record is named by no method signature (#4004).
public record Canvas(Option<Shade> shade, List<Leaf> leaves, Map<String, Figure> figures, Option<Tree> tree) {
    public static Canvas canvas(Option<Shade> shade,
                                List<Leaf> leaves,
                                Map<String, Figure> figures,
                                Option<Tree> tree) {
        return new Canvas(shade, List.copyOf(leaves), Map.copyOf(figures), tree);
    }
}
