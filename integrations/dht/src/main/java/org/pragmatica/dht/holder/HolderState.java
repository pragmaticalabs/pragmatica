// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.dht.holder;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.pragmatica.consensus.NodeId;
import org.pragmatica.dht.api.DelSeq;
import org.pragmatica.dht.api.GcStamp;
import org.pragmatica.dht.api.RingVersion;
import org.pragmatica.dht.api.RingView;
import org.pragmatica.dht.holder.StorageMutation.Delete;
import org.pragmatica.lang.Option;
import org.pragmatica.storage.BlockId;

import static org.pragmatica.dht.api.DelSeq.delSeq;
import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.option;


/// One partition's holder state (the model's `h*` variables of one holder, DhtDataPlane.tla): the current ring view
/// (ring version, `currGcStamp`, write view), the live blocks and their stamps, the tombstones, the applied delete prefix
/// with the stamps of this incarnation's applied deletes, the peers' reported prefixes, the GC floor and the highest
/// collected delete stamp. Immutable: [GlobalHolder] replaces it whole, once per atomic region, after the region's
/// block store effects succeeded. Replay ([HolderReplay]) builds it through the same transitions, one per journal record.
///
/// Every `with*` transition copies the map it changes, O(size). That is the price of an all-or-nothing region over a
/// plain record; the D9 durable store owns the representation at scale.
public record HolderState(RingView view,
                          Map<BlockId, GcStamp> live,
                          Map<BlockId, Tombstone> tombstones,
                          DelSeq appliedDelPrefix,
                          List<GcStamp> delLogStamps,
                          Map<NodeId, DelSeq> peerPrefixes,
                          DelSeq gcFloor,
                          Option<GcStamp> collectedGcStamp) {
    /// The prefix assumed for a write-view member that never reported one: below every real prefix, so it holds a
    /// collection back until that member reports (DP:480 asks every write-view member).
    private static final DelSeq NO_PREFIX = delSeq(0, 0);

    public HolderState {
        live = Map.copyOf(live);
        tombstones = Map.copyOf(tombstones);
        delLogStamps = List.copyOf(delLogStamps);
        peerPrefixes = Map.copyOf(peerPrefixes);
    }

    public static HolderState holderState(RingView view,
                                          Map<BlockId, GcStamp> live,
                                          Map<BlockId, Tombstone> tombstones,
                                          DelSeq appliedDelPrefix,
                                          List<GcStamp> delLogStamps,
                                          Map<NodeId, DelSeq> peerPrefixes,
                                          DelSeq gcFloor,
                                          Option<GcStamp> collectedGcStamp) {
        return new HolderState(view,
                               live,
                               tombstones,
                               appliedDelPrefix,
                               delLogStamps,
                               peerPrefixes,
                               gcFloor,
                               collectedGcStamp);
    }

    /// The state of a holder at the ring's genesis view (the model's `Init`): nothing live, nothing deleted, every
    /// write-view member at prefix `(authInc, 0)`.
    public static HolderState genesis(RingView view) {
        var start = delSeq(view.authInc(), 0);

        return holderState(view,
                           Map.of(),
                           Map.of(),
                           start,
                           List.of(),
                           view.writeView().stream().collect(Collectors.toMap(node -> node, _ -> start)),
                           start,
                           none());
    }

    public RingVersion ringVersion() {
        return view.version();
    }

    public GcStamp currGcStamp() {
        return view.gcStamp();
    }

    public Set<NodeId> writeView() {
        return view.writeView();
    }

    public Option<GcStamp> liveStamp(BlockId blockId) {
        return option(live.get(blockId));
    }

    public Option<Tombstone> tombstone(BlockId blockId) {
        return option(tombstones.get(blockId));
    }

    public DelSeq peerPrefix(NodeId node) {
        return option(peerPrefixes.get(node)).or(NO_PREFIX);
    }

    /// Whether applying `delete` drops the block's live copy: it is live at a stamp not above the delete's (DP:418).
    public boolean coveredBy(Delete delete) {
        return liveStamp(delete.blockId()).filter(StateRecord.Delete.delete(delete)::covers)
                        .isPresent();
    }

    HolderState withView(RingView newView) {
        return holderState(newView,
                           live,
                           tombstones,
                           appliedDelPrefix,
                           delLogStamps,
                           peerPrefixes,
                           gcFloor,
                           collectedGcStamp);
    }

    HolderState withLive(BlockId blockId, GcStamp stamp) {
        return withLive(Map.of(blockId, stamp));
    }

    HolderState withLive(Map<BlockId, GcStamp> added) {
        return holderState(view,
                           merged(live, added),
                           tombstones,
                           appliedDelPrefix,
                           delLogStamps,
                           peerPrefixes,
                           gcFloor,
                           collectedGcStamp);
    }

    /// The block is no longer live: the replay of a DROP, which only the repair undo writes, for a block its region had
    /// just stored and never committed live.
    HolderState withDropped(BlockId blockId) {
        return holderState(view,
                           without(live, blockId),
                           tombstones,
                           appliedDelPrefix,
                           delLogStamps,
                           peerPrefixes,
                           gcFloor,
                           collectedGcStamp);
    }

    HolderState withPeerPrefix(NodeId node, DelSeq prefix) {
        return holderState(view,
                           live,
                           tombstones,
                           appliedDelPrefix,
                           delLogStamps,
                           merged(peerPrefixes, Map.of(node, prefix)),
                           gcFloor,
                           collectedGcStamp);
    }

    /// DP:411-420: the delete becomes the applied prefix and this holder's own reported prefix, its stamp is logged at
    /// its index, its tombstone replaces a tombstone not newer than it, and a live copy it covers is dropped.
    HolderState withDelete(NodeId self, Delete delete) {
        return holderState(view,
                           coveredBy(delete)
                           ? without(live, delete.blockId())
                           : live,
                           withTombstone(delete),
                           delete.delSeq(),
                           Stream.concat(delLogStamps.stream(),
                                         Stream.of(delete.gcStamp())).toList(),
                           merged(peerPrefixes,
                                  Map.of(self, delete.delSeq())),
                           gcFloor,
                           collectedGcStamp);
    }

    /// DP:360-363: the next incarnation starts at index 0 with an empty delete log; this holder reports `(nextInc, 0)`.
    HolderState withIncarnation(NodeId self, long nextInc) {
        var start = delSeq(nextInc, 0);

        return holderState(view,
                           live,
                           tombstones,
                           start,
                           List.of(),
                           merged(peerPrefixes, Map.of(self, start)),
                           gcFloor,
                           collectedGcStamp);
    }

    /// DP:485-491: the floor moves to `target`, the collected stamp rises to the highest delete stamp up to it, and every
    /// tombstone at or below `target` is dropped. Live blocks are not touched.
    HolderState withCollected(DelSeq target) {
        return holderState(view,
                           live,
                           tombstonesAbove(target),
                           appliedDelPrefix,
                           delLogStamps,
                           peerPrefixes,
                           target,
                           collectedAfter(target));
    }

    /// The highest of the collected stamp and the delete stamps up to `target`'s index (DP:482-487).
    Option<GcStamp> collectedAfter(DelSeq target) {
        return Option.from(Stream.concat(collectedGcStamp.stream(),
                                         delLogStamps.subList(0,
                                                              (int) target.delIdx()).stream())
                                 .max(GcStamp::compareTo));
    }

    private Map<BlockId, Tombstone> withTombstone(Delete delete) {
        return tombstone(delete.blockId()).filter(existing -> existing.gcStamp()
                                                                      .compareTo(delete.gcStamp()) > 0)
                        .isPresent()
               ? tombstones
               : merged(tombstones,
                        Map.of(delete.blockId(),
                               Tombstone.tombstone(delete.delSeq(), delete.gcStamp())));
    }

    private Map<BlockId, Tombstone> tombstonesAbove(DelSeq target) {
        return tombstones.entrySet()
                         .stream()
                         .filter(entry -> entry.getValue()
                                               .delSeq()
                                               .compareTo(target) > 0)
                         .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
    }

    private static <K, V> Map<K, V> merged(Map<K, V> base, Map<K, V> added) {
        var result = new HashMap<>(base);

        result.putAll(added);

        return result;
    }

    private static <K, V> Map<K, V> without(Map<K, V> base, K key) {
        var result = new HashMap<>(base);

        result.remove(key);

        return result;
    }
}
