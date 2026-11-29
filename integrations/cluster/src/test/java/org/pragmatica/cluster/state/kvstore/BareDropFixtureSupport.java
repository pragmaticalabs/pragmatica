// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.cluster.state.kvstore;

import java.util.List;
import java.util.Map;

import org.pragmatica.cluster.state.kvstore.KVCommand.Put;
import org.pragmatica.messaging.MessageRouter;

/// Shared by the witness fixtures (#3885 M1, Fwitness): a real [KVStore] that is handed a bare `Put` of a [FencedWriteOnly] key, so the REAL
/// process counter moves. Public because one fixture lives outside this package. Not a test class: surefire's includes do not match its name.
public final class BareDropFixtureSupport {
    /// A key only a fenced write may write.
    public record MarkedKey(String id) implements StructuredKey, FencedWriteOnly {}

    private BareDropFixtureSupport() {}

    /// Applies one bare `Put` of a marked key through `KVStore.process`; the applier drops it and counts the drop.
    public static void applyABareMarkedPut() {
        var store = new KVStore<StructuredKey, Object>(MessageRouter.mutable(),
                                                       RingFixtures.TEXT,
                                                       RingFixtures.deserializerReturning(Map.of()),
                                                       ReplicaKeyFilter.includeAll(),
                                                       RingFixtures.SOURCE,
                                                       CommitRing.DEFAULT_BUDGET_BYTES,
                                                       ValueSizeTable.valueSizeTable(),
                                                       Runnable::run);

        store.process(store.createBatch(List.<KVCommand<StructuredKey>>of(new Put<StructuredKey, Object>(new MarkedKey("m"), "bare"))));
    }
}
