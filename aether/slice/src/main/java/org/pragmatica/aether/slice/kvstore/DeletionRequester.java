// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;
package org.pragmatica.aether.slice.kvstore;

/// Who asks for the deletion of a machine. Not part of any committed value, so it is declared outside [AetherValue], whose enums are wire values.
public enum DeletionRequester {
    OPERATOR,
    AUTOMATIC
}
