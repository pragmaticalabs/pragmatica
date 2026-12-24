// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.dht.api;

/// The fixed shape of the global core ring. The ring has 1,024 partitions (dht.md:67), numbered `0` to `PARTITION_COUNT - 1`.
///
/// The one place the count is stated for code that cannot see `integrations/dht`: a key naming a partition outside the range
/// names a log the GC sweep never visits, so its writer's effect is silently never applied.
public interface GlobalRing {
    /// The number of partitions of the global ring.
    int PARTITION_COUNT = 1024;
}
