// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.dht.holder;

import java.util.Map;
import java.util.stream.Collectors;

import org.pragmatica.consensus.NodeId;
import org.pragmatica.dht.api.GcStamp;
import org.pragmatica.dht.api.RingView;
import org.pragmatica.dht.holder.Digest.LiveBlock;
import org.pragmatica.dht.holder.StorageMutation.Collect;
import org.pragmatica.dht.holder.StorageMutation.Delete;
import org.pragmatica.dht.holder.StorageMutation.IncarnationClose;
import org.pragmatica.dht.holder.StorageMutation.Put;
import org.pragmatica.dht.holder.StorageMutation.Repair;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.storage.BlockId;

import static org.pragmatica.dht.holder.Digest.LiveBlock.liveBlock;
import static org.pragmatica.dht.holder.StorageOutcome.Collected.collected;
import static org.pragmatica.dht.holder.StorageOutcome.DeleteApplied.deleteApplied;
import static org.pragmatica.dht.holder.StorageOutcome.IncarnationCrossed.incarnationCrossed;
import static org.pragmatica.dht.holder.StorageOutcome.PutAck.putAck;
import static org.pragmatica.dht.holder.StorageOutcome.Repaired.repaired;
import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;
import static org.pragmatica.lang.Result.success;
import static org.pragmatica.lang.Unit.unit;


/// RED-FIRST STUB of the holder (lane d4hold1a): the public surface of the real holder, every mutation accepted and
/// applied with no guard at all (no payload hash check, no eligibility, no order, stale or gcFloor check, no up check, no
/// view fence). It exists so each guard test is red for the right reason; lane B replaces it with the real holder.
public final class GlobalHolder {
    private final NodeId self;
    private final BlockStore store;
    private HolderState state;
    private boolean up = true;
    private volatile Option<TraceSink> trace = none();

    private GlobalHolder(NodeId self, BlockStore store, HolderState state) {
        this.self = self;
        this.store = store;
        this.state = state;
    }

    public static Result<GlobalHolder> globalHolder(NodeId self, RingView genesis, BlockStore store) {
        return success(new GlobalHolder(self, store, HolderState.genesis(genesis)));
    }

    /// Test-only trace hook; the stub records `(actionName, self)` for every call that returns a success.
    public interface TraceSink {
        Unit event(Object... event);
    }

    public Unit traceTo(TraceSink sink) {
        trace = some(sink);

        return unit();
    }

    public synchronized HolderState state() {
        return state;
    }

    public synchronized boolean isUp() {
        return up;
    }

    public synchronized Result<StorageOutcome> applyStorageMutation(StorageMutation mutation) {
        return switch (mutation) {
            case Put put -> traced("HolderReceivePut", receivePut(put));
            case Delete delete -> traced("HolderApplyDelete", applyDelete(delete));
            case IncarnationClose close -> traced("HolderApplyIncarnationClose", applyIncarnationClose(close));
            case Repair repair -> traced("HolderApplyRepair", applyRepair(repair));
            case Collect collect -> traced("HolderCollectTombstones", collectTombstones(collect));
        };
    }

    public synchronized Result<RingView> applyRingView(RingView view) {
        state = state.withView(view);

        return traced("HolderApplyRingView", success(view));
    }

    public synchronized Result<Digest> sendDigest() {
        return traced("HolderSendDigest",
                      Result.allOf(state.live()
                                        .entrySet()
                                        .stream()
                                        .map(entry -> readLive(entry.getKey(),
                                                               entry.getValue()))
                                        .toList())
                            .map(entries -> entries.stream()
                                                   .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue)))
                            .map(live -> Digest.digest(self,
                                                       state.ringVersion(),
                                                       state.appliedDelPrefix(),
                                                       live)));
    }

    public synchronized Result<Unit> crash() {
        up = false;

        return traced("HolderCrash", Result.unitResult());
    }

    public synchronized Result<Unit> restart() {
        up = true;

        return traced("HolderRestart", Result.unitResult());
    }

    /// Stub: accepts every payload.
    public static Result<Unit> verifyBlockPayload(BlockId blockId, byte[] payload) {
        return Result.unitResult();
    }

    private Result<StorageOutcome> receivePut(Put put) {
        var effStamp = put.gcStamp().compareTo(state.currGcStamp()) >= 0
                       ? put.gcStamp()
                       : state.currGcStamp();

        return state.liveStamp(put.blockId())
                    .isPresent()
               ? success(putAck(put.blockId(), put.gcStamp(), effStamp))
               : storeNew(put, effStamp);
    }

    /// Stub: a put of a block already live is acknowledged as it is, without raising the stored stamp (no D2-N1 bump).
    private Result<StorageOutcome> storeNew(Put put, GcStamp effStamp) {
        return store.put(put.blockId(),
                         put.payload(),
                         effStamp)
                    .map(_ -> {
                             state = state.withLive(put.blockId(),
                                                    effStamp);

                             return putAck(put.blockId(),
                                           put.gcStamp(),
                                           effStamp);
                         });
    }

    private Result<StorageOutcome> applyDelete(Delete delete) {
        var covered = state.coveredBy(delete);

        state = state.withDelete(self, delete);

        return (covered
                ? store.drop(delete.blockId())
                : Result.unitResult()).map(_ -> deleteApplied(delete.delSeq()));
    }

    private Result<StorageOutcome> applyIncarnationClose(IncarnationClose close) {
        state = state.withIncarnation(self, close.nextInc());

        return success(incarnationCrossed(close.nextInc()));
    }

    private Result<StorageOutcome> applyRepair(Repair repair) {
        var digest = repair.digest();
        var adopted = digest.live()
                            .entrySet()
                            .stream()
                            .filter(entry -> state.liveStamp(entry.getKey())
                                                  .isEmpty())
                            .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));

        return Result.allOf(adopted.entrySet()
                                   .stream()
                                   .map(entry -> store.put(entry.getKey(),
                                                           entry.getValue().payload(),
                                                           entry.getValue().stamp()))
                                   .toList()).map(_ -> {
            state = state.withPeerPrefix(digest.from(),
                                         digest.delSeq())
                         .withLive(adopted.entrySet()
                                          .stream()
                                          .collect(Collectors.toMap(Map.Entry::getKey,
                                                                    entry -> entry.getValue()
                                                                                  .stamp())));

            return repaired(digest.from(), digest.delSeq(), adopted.keySet());
        });
    }

    private Result<StorageOutcome> collectTombstones(Collect collect) {
        try {
            state = state.withCollected(collect.target());
        } catch (IndexOutOfBoundsException unappliedTarget) {
        // stub only: a target beyond the delete log is accepted without effect (the real holder refuses it)
        }

        return success(collected(collect.target()));
    }

    private Result<Map.Entry<BlockId, LiveBlock>> readLive(BlockId blockId, GcStamp stamp) {
        return store.read(blockId)
                    .map(payload -> Map.entry(blockId,
                                              liveBlock(stamp, payload)));
    }

    private <R> Result<R> traced(String action, Result<R> result) {
        result.onSuccess(_ -> trace.onPresent(sink -> sink.event(action, self)));

        return result;
    }
}
