// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.storage;

import java.nio.file.Path;

import org.pragmatica.aether.slice.kvstore.StorageId;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Causes;

import static org.pragmatica.lang.Unit.unit;


/// STUB (red commit): the enforcing implementation follows.
public final class StorageIdentityLock {
    private StorageIdentityLock() {}

    public static Result<StorageIdentityLock> acquire(Path volume, String holder) {
        return Causes.cause("not implemented").result();
    }

    public StorageId storageId() {
        throw new UnsupportedOperationException();
    }

    public Unit release() {
        return unit();
    }
}
