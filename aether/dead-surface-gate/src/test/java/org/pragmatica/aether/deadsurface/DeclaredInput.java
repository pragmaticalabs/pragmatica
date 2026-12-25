// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.deadsurface;

/// One input the product accepts: `member` is `binary.Class$Name#member`, and `read` says whether main code reads it.
record DeclaredInput(String member, boolean read) {
    static DeclaredInput declaredInput(String ownerInternalName, String member, boolean read) {
        return new DeclaredInput(ownerInternalName.replace('/', '.') + "#" + member, read);
    }
}
