// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.http;

import java.util.concurrent.atomic.AtomicBoolean;

import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.storage.Anchor;
import org.pragmatica.storage.AnchorName;
import org.pragmatica.storage.BlockId;
import org.pragmatica.storage.BlockStat;
import org.pragmatica.storage.Cursor;
import org.pragmatica.storage.DegradeReporter;
import org.pragmatica.storage.KeyShard;
import org.pragmatica.storage.Page;
import org.pragmatica.storage.StorageTier;
import org.pragmatica.storage.TierLevel;


/// A tier that delegates everything and, once armed, finishes no delete of a stored object before the test releases it.
/// Deleting a stored object only reads its manifest from the tier and drops references (the blocks are collected later),
/// so the delete is held, or failed, at that read. The seam makes "the answer is observable before the delete has
/// finished" deterministic instead of a matter of scheduler luck (#2915).
final class DelayedDeleteTier implements StorageTier {
    private final StorageTier delegate;
    private final AtomicBoolean holdDeletes = new AtomicBoolean();
    private final AtomicBoolean failDeletes = new AtomicBoolean();
    private final AtomicBoolean failureHit = new AtomicBoolean();
    private final Promise<Unit> deleteEntered = Promise.promise();
    private final Promise<Unit> released = Promise.promise();

    DelayedDeleteTier(StorageTier delegate) {
        this.delegate = delegate;
    }

    /// Once armed, no delete ends before [#releaseDeletes].
    void holdDeletes() {
        holdDeletes.set(true);
    }

    /// Resolved when the first held delete arrives.
    Promise<Unit> deleteEntered() {
        return deleteEntered;
    }

    void releaseDeletes() {
        released.resolve(Result.unitResult());
    }

    /// Once armed, every delete ends in a failure instead of removing the object (#2921).
    void failDeletes() {
        failDeletes.set(true);
    }

    /// Whether any delete has met the armed failure: the control for tests of a failing delete.
    boolean failureHit() {
        return failureHit.get();
    }

    /// Back to plain delegation, so the test can inspect what is left.
    void disarm() {
        holdDeletes.set(false);
        failDeletes.set(false);
    }

    @Override
    public Promise<Option<byte[]>> get(BlockId id) {
        return holdDeletes.get()
               ? getOnceReleased(id)
               : getOutcome(id);
    }

    private Promise<Option<byte[]>> getOnceReleased(BlockId id) {
        deleteEntered.resolve(Result.unitResult());

        return released.flatMap(_ -> getOutcome(id));
    }

    private Promise<Option<byte[]>> getOutcome(BlockId id) {
        return failDeletes.get()
               ? failedRead()
               : delegate.get(id);
    }

    private Promise<Option<byte[]>> failedRead() {
        failureHit.set(true);

        return Causes.cause("the delete failed").promise();
    }

    @Override
    public Promise<Unit> delete(BlockId id) {
        return delegate.delete(id);
    }

    @Override
    public Promise<Unit> put(BlockId id, byte[] content) {
        return delegate.put(id, content);
    }

    @Override
    public Promise<Boolean> exists(BlockId id) {
        return delegate.exists(id);
    }

    @Override
    public TierLevel level() {
        return delegate.level();
    }

    @Override
    public long usedBytes() {
        return delegate.usedBytes();
    }

    @Override
    public long maxBytes() {
        return delegate.maxBytes();
    }

    @Override
    public boolean isShared() {
        return delegate.isShared();
    }

    @Override
    public boolean isDurable() {
        return delegate.isDurable();
    }

    @Override
    public Promise<Option<BlockStat>> stat(BlockId id) {
        return delegate.stat(id);
    }

    @Override
    public Promise<Page<BlockStat>> scan(KeyShard shard, Option<Cursor> after, int limit) {
        return delegate.scan(shard, after, limit);
    }

    @Override
    public Promise<Boolean> touch(BlockId id) {
        return delegate.touch(id);
    }

    @Override
    public Promise<Unit> putAnchor(AnchorName name, long version, byte[] value) {
        return delegate.putAnchor(name, version, value);
    }

    @Override
    public Promise<Option<Anchor>> latestAnchor(AnchorName name) {
        return delegate.latestAnchor(name);
    }

    @Override
    public Promise<Unit> pruneAnchors(AnchorName name, long below, int scanLimit) {
        return delegate.pruneAnchors(name, below, scanLimit);
    }

    @Override
    public Unit release() {
        return delegate.release();
    }

    @Override
    public Unit reportTo(DegradeReporter reporter) {
        return delegate.reportTo(reporter);
    }
}
