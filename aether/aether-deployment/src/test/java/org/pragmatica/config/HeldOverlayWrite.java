// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.config;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.pragmatica.lang.Unit;

/// Test access to the overlay's write window: an overlay write that stays open, on its own thread, until [#close].
/// No key changes; every consistent read gives up while it is open.
public final class HeldOverlayWrite implements AutoCloseable {
    private final CountDownLatch release = new CountDownLatch(1);
    private final Thread writer;

    private HeldOverlayWrite(DynamicConfigurationProvider provider, CountDownLatch inside) {
        writer = Thread.ofPlatform().daemon().start(() -> provider.inWriteWindow(() -> hold(inside)));
    }

    public static HeldOverlayWrite heldOverlayWrite(DynamicConfigurationProvider provider) throws InterruptedException {
        var inside = new CountDownLatch(1);
        var held = new HeldOverlayWrite(provider, inside);

        if (!inside.await(5, TimeUnit.SECONDS)) {
            throw new AssertionError("the overlay write never started");
        }

        return held;
    }

    private Unit hold(CountDownLatch inside) {
        inside.countDown();
        try {
            release.await(30, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }

        return Unit.unit();
    }

    @Override
    public void close() throws InterruptedException {
        release.countDown();
        writer.join(5_000);
    }
}
