// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package com.example.closure;

import java.util.List;


/// A self-referencing type: the closure walk must end (#4004).
public record Tree(String name, List<Tree> children) {
    public static Tree tree(String name, List<Tree> children) {
        return new Tree(name, List.copyOf(children));
    }
}
