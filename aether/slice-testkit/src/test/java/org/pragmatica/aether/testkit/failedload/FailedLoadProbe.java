// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.testkit.failedload;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;


/// What the packaged slice reports to the test and how the test steers it. NOT packaged into the slice jar: the slice
/// loader then takes it from its parent, so the slice and the test see one class and one set of counters.
public final class FailedLoadProbe {
    private static final AtomicInteger OPENED = new AtomicInteger();
    private static final AtomicInteger CLOSED = new AtomicInteger();
    private static final AtomicBoolean CODEC_THROWS = new AtomicBoolean();

    private FailedLoadProbe() {}

    static void reset(boolean codecThrows) {
        OPENED.set(0);
        CLOSED.set(0);
        CODEC_THROWS.set(codecThrows);
    }

    static void codecThrowsFromNowOn() {
        CODEC_THROWS.set(true);
    }

    static int openedCount() {
        return OPENED.get();
    }

    static int closedCount() {
        return CLOSED.get();
    }

    public static void opened() {
        OPENED.incrementAndGet();
    }

    public static Promise<Unit> closed() {
        CLOSED.incrementAndGet();

        return Promise.unitPromise();
    }

    public static boolean codecThrows() {
        return CODEC_THROWS.get();
    }
}
