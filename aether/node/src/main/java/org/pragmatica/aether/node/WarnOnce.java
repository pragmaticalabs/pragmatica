// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.pragmatica.lang.Contract;


/// For work a tick repeats: the first failure of a key is said, its repeats are not, and a success opens the key again.
public final class WarnOnce {
    private final Set<String> said = ConcurrentHashMap.newKeySet();

    private WarnOnce() {}

    public static WarnOnce warnOnce() {
        return new WarnOnce();
    }

    /// Runs `line` when `key` has not failed since its last success.
    @Contract
    public void failed(String key, Runnable line) {
        if (said.add(key)) {
            line.run();
        }
    }

    @Contract
    public void succeeded(String key) {
        said.remove(key);
    }

    /// Forgets every key outside `keys`: their owners are gone, and one that comes back is said again.
    @Contract
    public void keepOnly(Set<String> keys) {
        said.retainAll(keys);
    }

    @Contract
    public void allSucceeded() {
        said.clear();
    }
}
