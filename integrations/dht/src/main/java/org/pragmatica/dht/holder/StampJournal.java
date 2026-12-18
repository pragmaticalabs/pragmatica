// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.dht.holder;

import java.nio.channels.FileChannel;

import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Causes;


/// The durable per-partition stamp journal of the `dht-global` store (stub: the journal lands with the fix commit).
final class StampJournal {
    private StampJournal() {}

    /// The production forcer: the file's bytes and metadata to the device.
    static Forcer forcing() {
        return channel -> Result.lift(Causes::fromThrowable, () -> channel.force(true));
    }

    /// Makes what was written to the journal file durable: `FileChannel.force(true)` in production, a test seam otherwise.
    interface Forcer extends Fn1<Result<Unit>, FileChannel> {}
}
