// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.dht.holder;

import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.atomic.AtomicInteger;

import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Functions.Fn2;
import org.pragmatica.lang.Functions.Fn3;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.storage.Anchor;
import org.pragmatica.storage.AnchorName;
import org.pragmatica.storage.BlockId;
import org.pragmatica.storage.MemoryTier;
import org.pragmatica.storage.StorageTier;
import org.pragmatica.storage.TierLevel;

/// A tier over memory whose put, delete and get a test can replace: to fail, to answer late, to run on a chosen thread.
/// It is a durable disk-role tier as far as the store can see, and it is neither of the three tiers a `dht-global` store
/// accepts, which makes it the stand-in for any other tier (a `DhtStorageTier` lives in `aether/aether-storage`, which
/// `integrations/dht` cannot see).
final class FakeTier implements StorageTier {
    private final MemoryTier inner = MemoryTier.memoryTier(1 << 24, TierLevel.LOCAL_DISK);
    private volatile Fn2<Promise<Unit>, BlockId, byte[]> onPut = (id, content) -> inner.put(id, content);
    private volatile Fn1<Promise<Unit>, BlockId> onDelete = inner::delete;
    private volatile Fn1<Promise<Option<byte[]>>, BlockId> onGet = inner::get;

    /// Anchor versions per anchor name, held as written: the tier's own frame is the real tier's concern.
    private final ConcurrentMap<String, ConcurrentSkipListMap<Long, byte[]>> anchors = new ConcurrentHashMap<>();
    private final AtomicInteger anchorWrites = new AtomicInteger();
    private volatile Fn3<Promise<Unit>, AnchorName, Long, byte[]> onPutAnchor = this::storeAnchor;
    private volatile Fn2<Promise<Unit>, AnchorName, Long> onPruneAnchors = this::pruneBelow;

    static FakeTier fakeTier() {
        return new FakeTier();
    }

    FakeTier whenPut(Fn2<Promise<Unit>, BlockId, byte[]> behavior) {
        onPut = behavior;

        return this;
    }

    FakeTier whenDelete(Fn1<Promise<Unit>, BlockId> behavior) {
        onDelete = behavior;

        return this;
    }

    FakeTier whenGet(Fn1<Promise<Option<byte[]>>, BlockId> behavior) {
        onGet = behavior;

        return this;
    }

    FakeTier whenPutAnchor(Fn3<Promise<Unit>, AnchorName, Long, byte[]> behavior) {
        onPutAnchor = behavior;

        return this;
    }

    FakeTier whenPruneAnchors(Fn2<Promise<Unit>, AnchorName, Long> behavior) {
        onPruneAnchors = behavior;

        return this;
    }

    /// The anchor write the tier really applies, for a behavior that lands it and then fails.
    Promise<Unit> storeAnchor(AnchorName name, Long version, byte[] value) {
        anchors.computeIfAbsent(name.value(), _ -> new ConcurrentSkipListMap<>()).put(version, value.clone());

        return Promise.unitPromise();
    }

    Promise<Unit> pruneBelow(AnchorName name, Long below) {
        Option.option(anchors.get(name.value())).onPresent(versions -> versions.headMap(below).clear());

        return Promise.unitPromise();
    }

    /// The versions of anchor `name` the tier holds, ascending.
    List<Long> anchorVersions(AnchorName name) {
        return Option.option(anchors.get(name.value())).map(versions -> List.copyOf(versions.keySet())).or(List.of());
    }

    Unit removeAnchor(AnchorName name, long version) {
        Option.option(anchors.get(name.value())).onPresent(versions -> versions.remove(version));

        return Unit.unit();
    }

    /// How many anchor writes were asked of the tier, whatever their behavior answered.
    int anchorWrites() {
        return anchorWrites.get();
    }

    /// What the tier really holds, whatever its behaviors answered.
    Promise<Boolean> holds(BlockId id) {
        return inner.exists(id);
    }

    /// The unlink the tier really applies, for a behavior that answers late.
    Promise<Unit> applyDelete(BlockId id) {
        return inner.delete(id);
    }

    /// The write the tier really applies, for a behavior that answers late.
    Promise<Unit> applyPut(BlockId id, byte[] content) {
        return inner.put(id, content);
    }

    @Override
    public Promise<Option<byte[]>> get(BlockId id) {
        return onGet.apply(id);
    }

    @Override
    public Promise<Unit> put(BlockId id, byte[] content) {
        return onPut.apply(id, content);
    }

    @Override
    public Promise<Unit> delete(BlockId id) {
        return onDelete.apply(id);
    }

    @Override
    public Promise<Boolean> exists(BlockId id) {
        return inner.exists(id);
    }

    @Override
    public Promise<Unit> putAnchor(AnchorName name, long version, byte[] value) {
        anchorWrites.incrementAndGet();

        return onPutAnchor.apply(name, version, value);
    }

    @Override
    public Promise<Option<Anchor>> latestAnchor(AnchorName name) {
        return Promise.success(Option.option(anchors.get(name.value()))
                                     .flatMap(versions -> Option.option(versions.lastEntry()))
                                     .map(entry -> Anchor.anchor(entry.getKey(), entry.getValue().clone())));
    }

    @Override
    public Promise<Unit> pruneAnchors(AnchorName name, long below, int scanLimit) {
        return onPruneAnchors.apply(name, below);
    }

    @Override
    public TierLevel level() {
        return TierLevel.LOCAL_DISK;
    }

    @Override
    public long usedBytes() {
        return inner.usedBytes();
    }

    @Override
    public long maxBytes() {
        return inner.maxBytes();
    }

    @Override
    public boolean isDurable() {
        return true;
    }
}
