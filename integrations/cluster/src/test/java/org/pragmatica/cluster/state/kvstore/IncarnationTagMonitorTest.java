// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.cluster.state.kvstore;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

import org.pragmatica.cluster.state.kvstore.RingFixtures.Key;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.messaging.MessageRouter;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.pragmatica.cluster.state.kvstore.IncarnationTag.incarnationTag;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.assertj.core.api.Assertions.assertThat;


/// #4334: the content and its incarnation tag change under one monitor, so no reader pairs the new content with the old tag. Every change
/// here writes the content first and the incarnation key second; storing that key computes its hash, and at that moment, on the writing
/// thread, the content is new and the tag is still old. Both readers start there.
class IncarnationTagMonitorTest {
    private static final Key CONTENT = new Key("a");
    private static final IncarnationTag OLD_TAG = incarnationTag(1, "A", RingFixtures.LINEAGE);
    private static final IncarnationTag NEW_TAG = incarnationTag(2, "B", RingFixtures.LINEAGE);
    private static final Seen NEW_STATE = new Seen("new", NEW_TAG);

    private final AtomicBoolean started = new AtomicBoolean();
    private final Promise<Seen> midChange = Promise.promise();
    private final Promise<Seen> contentThenTag = Promise.promise();
    private final Promise<IncarnationTag> tagOnly = Promise.promise();
    private final HookedKey incarnationKey = new HookedKey(this::onKeyHashed);
    private KVStore<StructuredKey, Object> store;

    private record Seen(Object content, IncarnationTag tag) {}

    @BeforeEach
    void setUp() {
        store = new KVStore<>(MessageRouter.mutable(),
                              RingFixtures.TEXT,
                              RingFixtures.deserializerReturning(newContent()),
                              ReplicaKeyFilter.includeAll(),
                              new HookedSource(incarnationKey),
                              CommitRing.DEFAULT_BUDGET_BYTES,
                              ValueSizeTable.valueSizeTable(),
                              Runnable::run);
        RingFixtures.commit(store, 0, put(CONTENT, "old"), put(incarnationKey, OLD_TAG));
    }

    @Test
    void processCommitted_readerDuringTheChange_seesTheNewTagWithTheNewContent() {
        RingFixtures.commit(store, 1, put(CONTENT, "new"), put(incarnationKey, NEW_TAG));
        assertReadersSawTheNewState();
    }

    @Test
    void process_readerDuringTheChange_seesTheNewTagWithTheNewContent() {
        store.process(store.createBatch(List.of(put(CONTENT, "new"), put(incarnationKey, NEW_TAG))));
        assertReadersSawTheNewState();
    }

    @Test
    void applyEffects_readerDuringTheChange_seesTheNewTagWithTheNewContent() {
        var entry = new ReplicaEntry(NEW_TAG, 1, 1, "b1", List.of(put(CONTENT, "new"), put(incarnationKey, NEW_TAG)));

        assertThat(store.applyEffects(entry).isSuccess()).isTrue();
        assertReadersSawTheNewState();
    }

    @Test
    void restoreCommittedSnapshot_readerDuringTheChange_seesTheNewTagWithTheNewContent() {
        assertThat(store.restoreCommittedSnapshot(new byte[]{1}, 5).isSuccess()).isTrue();
        assertReadersSawTheNewState();
    }

    private void assertReadersSawTheNewState() {
        assertThat(answerOf(midChange)).as("control: the readers started between the two writes")
                  .isEqualTo(Result.success(new Seen("new", OLD_TAG)));
        assertThat(answerOf(contentThenTag)).isEqualTo(Result.success(NEW_STATE));
        assertThat(answerOf(tagOnly)).isEqualTo(Result.success(NEW_TAG));
    }

    private static <T> Result<T> answerOf(Promise<T> read) {
        return read.await(timeSpan(10).seconds());
    }

    private void onKeyHashed() {
        if (store == null || started.get() || !"new".equals(contentNow())) {
            return;
        }

        started.set(true);
        midChange.succeed(seenNow());
        runUntilBlockedOrDone(() -> contentThenTag.succeed(seenNow()));
        runUntilBlockedOrDone(() -> tagOnly.succeed(store.incarnationTag()));
    }

    private Seen seenNow() {
        var content = contentNow();

        return new Seen(content, store.incarnationTag());
    }

    private Object contentNow() {
        return store.get(CONTENT)
                    .or("none");
    }

    /// Returns when the reader has its answer or waits for the monitor the writing thread holds.
    private static void runUntilBlockedOrDone(Runnable read) {
        var reader = Thread.ofPlatform().daemon().start(read);
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);

        while (reader.getState() != Thread.State.BLOCKED && reader.isAlive() && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
    }

    private Map<StructuredKey, Object> newContent() {
        var content = new LinkedHashMap<StructuredKey, Object>();

        content.put(CONTENT, "new");
        content.put(incarnationKey, NEW_TAG);

        return content;
    }

    private static KVCommand<StructuredKey> put(StructuredKey key, Object value) {
        return new KVCommand.Put<>(key, value);
    }

    /// Equal by identity; tells the test each time a map computes its hash.
    private static final class HookedKey implements StructuredKey {
        private final Runnable onHash;

        private HookedKey(Runnable onHash) {
            this.onHash = onHash;
        }

        @Override
        public int hashCode() {
            onHash.run();

            return 1;
        }

        @Override
        public boolean equals(Object other) {
            return this == other;
        }

        @Override
        public String toString() {
            return "incarnation";
        }
    }

    private record HookedSource(HookedKey key) implements IncarnationSource {
        @Override
        public IncarnationTag read(Function<StructuredKey, Object> lookup) {
            return lookup.apply(key) instanceof IncarnationTag tag
                   ? tag
                   : IncarnationTag.NONE;
        }

        @Override
        public boolean isIncarnationKey(StructuredKey candidate) {
            return candidate == key;
        }
    }
}
