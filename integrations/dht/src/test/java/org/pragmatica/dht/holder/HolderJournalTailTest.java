// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.dht.holder;

import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.pragmatica.dht.Partition;
import org.pragmatica.dht.holder.HolderError.OutcomeUnknown;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.Causes;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.dht.holder.FakeTier.fakeTier;
import static org.pragmatica.dht.holder.HolderError.General.HOLDER_DOWN;
import static org.pragmatica.dht.holder.HolderFixtures.A;
import static org.pragmatica.dht.holder.HolderFixtures.B;
import static org.pragmatica.dht.holder.HolderFixtures.C;
import static org.pragmatica.dht.holder.HolderFixtures.assertRefused;
import static org.pragmatica.dht.holder.HolderFixtures.block;
import static org.pragmatica.dht.holder.HolderFixtures.putOf;
import static org.pragmatica.dht.holder.HolderFixtures.refusal;
import static org.pragmatica.dht.holder.HolderFixtures.succeeded;
import static org.pragmatica.dht.holder.HolderFixtures.view;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// A put whose record landed in the journal but was never forced is acknowledged to nobody. The holder may acknowledge a
/// retry of it from the replayed state alone, so the replay must have made the record durable: while it cannot, the holder
/// stays down and answers nothing.
class HolderJournalTailTest {
    /// 10 s because a real forced journal write has taken over 300 ms on a loaded runner.
    private static final TimeSpan CALL_TIMEOUT = timeSpan(10).seconds();
    private static final Partition PARTITION = Partition.partition(7).unwrap();

    @TempDir
    Path dir;

    private final AtomicBoolean deviceFails = new AtomicBoolean(false);

    private Result<Unit> forced(FileChannel channel) {
        return deviceFails.get()
               ? Causes.cause("journal force failed").result()
               : StampJournal.forcing().apply(channel);
    }

    private Result<GlobalBlockStore> store(FakeTier tier) {
        return GlobalBlockStore.globalBlockStore(PARTITION, dir.resolve("journal"), tier, CALL_TIMEOUT, this::forced);
    }

    private GlobalHolder holderWithAnUnforcedPut(FakeTier tier) {
        var holder = GlobalHolder.globalHolder(A, view(1, 3, Set.of(A, B, C)), store(tier).unwrap()).unwrap();

        deviceFails.set(true);
        assertThat(refusal(holder.applyStorageMutation(putOf("x", 1, 1)))).isInstanceOf(OutcomeUnknown.class);

        return holder;
    }

    @Test
    void restart_whoseTailForceFails_leavesTheHolderDown_andTheRetriedPutIsNotAcknowledged() {
        var holder = holderWithAnUnforcedPut(fakeTier());

        assertThat(holder.restart().isFailure()).as("the replayed record is not known to be on the device").isTrue();
        assertThat(holder.isUp()).isFalse();
        assertRefused(holder.applyStorageMutation(putOf("x", 1, 1)), HOLDER_DOWN);

        deviceFails.set(false);
        succeeded(holder.restart());
        succeeded(holder.applyStorageMutation(putOf("x", 1, 1)));

        assertThat(holder.state().live().keySet()).isEqualTo(Set.of(block("x")));
    }

    @Test
    void boot_whoseTailForceFails_opensNoStore() {
        var tier = fakeTier();

        holderWithAnUnforcedPut(tier);

        assertThat(store(tier).isFailure()).isTrue();
        deviceFails.set(false);
        assertThat(store(tier).isSuccess()).isTrue();
    }
}
