// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.testkit.documents;

import java.util.List;
import java.util.Map;


/// #3969: one document set whose jsonb columns have list and map roots.
public record Documents(long id,
                        List<String> tags,
                        List<Integer> ints,
                        List<Long> longs,
                        List<Boolean> flags,
                        List<Tag> items,
                        Map<String, String> labels) {
    public static Documents documents(long id,
                                      List<String> tags,
                                      List<Integer> ints,
                                      List<Long> longs,
                                      List<Boolean> flags,
                                      List<Tag> items,
                                      Map<String, String> labels) {
        return new Documents(id, tags, ints, longs, flags, items, labels);
    }

    public record Tag(String name) {
        public static Tag tag(String name) {
            return new Tag(name);
        }
    }
}
