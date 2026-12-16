// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;

/// Test knobs for [StopControlFactory]. They live in their own class on purpose: the factory and its slice are copied
/// into the slice jar so the slice's class loader DEFINES them, and this class is not copied, so the jar's copy of the
/// factory reaches the same instance the test sets (through the parent loader).
public final class StopControl {
    public static volatile Supplier<Promise<Unit>> stop = Promise::unitPromise;
    public static final AtomicInteger stopCalls = new AtomicInteger();

    private StopControl() {}
}
