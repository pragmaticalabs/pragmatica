// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.dht.holder;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;
import java.util.stream.Collectors;

import org.pragmatica.consensus.NodeId;
import org.pragmatica.dht.api.DelSeq;
import org.pragmatica.dht.api.GcStamp;
import org.pragmatica.dht.api.RingId;
import org.pragmatica.dht.api.RingView;
import org.pragmatica.dht.api.RingViewStore;
import org.pragmatica.dht.holder.Digest.LiveBlock;
import org.pragmatica.dht.holder.HolderError.OutcomeUnknown;
import org.pragmatica.dht.holder.HolderError.PutStaleGcEpoch;
import org.pragmatica.dht.holder.StorageMutation.Collect;
import org.pragmatica.dht.holder.StorageMutation.Delete;
import org.pragmatica.dht.holder.StorageMutation.IncarnationClose;
import org.pragmatica.dht.holder.StorageMutation.Put;
import org.pragmatica.dht.holder.StorageMutation.Repair;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Functions.Fn0;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.storage.BlockId;

import static org.pragmatica.dht.api.DelSeq.delSeq;
import static org.pragmatica.dht.holder.Digest.LiveBlock.liveBlock;
import static org.pragmatica.dht.holder.HolderError.CollectNotEnabled.collectNotEnabled;
import static org.pragmatica.dht.holder.HolderError.ContentHashMismatch.contentHashMismatch;
import static org.pragmatica.dht.holder.HolderError.DeleteOutOfOrder.deleteOutOfOrder;
import static org.pragmatica.dht.holder.HolderError.DigestRefused.digestRefused;
import static org.pragmatica.dht.holder.HolderError.General.HOLDER_DOWN;
import static org.pragmatica.dht.holder.HolderError.General.HOLDER_UP;
import static org.pragmatica.dht.holder.HolderError.IncarnationNotClosable.incarnationNotClosable;
import static org.pragmatica.dht.holder.HolderError.NotInWriteView.notInWriteView;
import static org.pragmatica.dht.holder.HolderError.PutStaleGcEpoch.putStaleGcEpoch;
import static org.pragmatica.dht.holder.HolderError.RepairChangedNothing.repairChangedNothing;
import static org.pragmatica.dht.holder.HolderError.WrongEpoch.wrongEpoch;
import static org.pragmatica.dht.holder.HolderError.WrongRing.wrongRing;
import static org.pragmatica.dht.holder.StorageOutcome.Collected.collected;
import static org.pragmatica.dht.holder.StorageOutcome.DeleteApplied.deleteApplied;
import static org.pragmatica.dht.holder.StorageOutcome.IncarnationCrossed.incarnationCrossed;
import static org.pragmatica.dht.holder.StorageOutcome.PutAck.putAck;
import static org.pragmatica.dht.holder.StorageOutcome.Repaired.repaired;
import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;
import static org.pragmatica.lang.Result.success;
import static org.pragmatica.lang.Result.unitResult;
import static org.pragmatica.lang.Unit.unit;


/// The holder of one partition of the global ring: the DHT data plane of the redesign (DHT spec D-I8 content integrity,
/// D-I2b no resurrection and stamp monotonicity, D-I4 responsibility for puts). Its spec is `DhtDataPlane.tla`: each of
/// the model's nine `Holder*` actions is one private method here, one atomic region under this holder's monitor, named
/// after the action. Stored data changes only through [#applyStorageMutation]; the ring view through [#applyRingView];
/// [#sendDigest], [#crash] and [#restart] are the remaining actions.
///
/// A region runs its guards, then its block store effects, then replaces the [HolderState] whole. Invariant, after every
/// region returns (success, refusal or failure): the block store holds a payload for block b iff the committed state
/// lists b live, at the same stamp. A refused or failed region leaves state and store as they were, except after an unknown outcome (below). Each [BlockStore]
/// call is taken as atomic per block (a failed call leaves its block as before), so a region with one store call needs
/// no repair of the store; the one region with several, a repair, undoes its earlier writes when a later one fails
/// ([#storeAdopted]).
///
/// That per-call atomicity is D9's to provide, in [GlobalBlockStore], not an assumption about any [BlockStore]: a call
/// that may or may not have taken effect (a timeout, or a failure of an operation the tier does not document as
/// all-or-nothing) fails with [HolderError.OutcomeUnknown] (C-D9-PORT-1). Invariant: if any [BlockStore] call in a
/// region returns [HolderError.OutcomeUnknown], the holder is AWAITING_REPLAY before that region returns, whatever the
/// shape of the failure the region returns. One seam enforces it: the holder holds its store only as [WatchedStore], which
/// sets AWAITING_REPLAY at the moment a call returns that outcome, so no region inspects a cause and no store call can
/// bypass it. Every action is then refused until [#restart], which replays the state from the disk.
///
/// **Durability (D9b-1).** Every region whose result is visible writes its [StateRecord] to the partition's one ordered
/// journal and forces it before it returns success (G1, G11): PUT, BUMP, DELETE, INC_CLOSE, COLLECT, VIEW and the repair
/// undo's DROP; a repair's PEER rides unforced on the next forced record (G4 (b)). A crash keeps the durable state, as the
/// model's crash keeps every `h*` variable (DP:497-515): not by keeping this object's memory, but because the journal
/// holds every acknowledged change. Boot ([#globalHolder]) and every [#restart], from DOWN and from AWAITING_REPLAY alike,
/// re-derive the state from the journal ([HolderReplay]) over a newly opened store; the in-memory state is never resumed.
/// A DELETE or DROP removes the block file only after its record is forced (#4188). When that unlink fails in a way the
/// tier contract does not list as all-or-nothing (timeout, interrupt, cancellation, executor rejection, any unlisted
/// exception), the tier may still remove the file later, after a re-put of the same block, so the region ends
/// [HolderError.OutcomeUnknown] and the holder awaits replay before it returns (C-D9B-UNLINK, am2). A listed unlink
/// failure leaves an orphan file that no replay reads, and the holder stays up.
///
/// **Compaction and bounded state (D9b-2; C-D9B-2, C-D9B-MECH G10).** After a successful region, under the same monitor,
/// the store compacts when its trigger says so ([BlockStore#compactionDue]): the state is written as the next
/// generation's snapshot and committed by the partition's checkpoint anchor ([GlobalBlockStore]), and replay starts from
/// the newest anchor and its snapshot. A compaction failure is of unknown outcome, so the holder awaits replay; the region
/// that triggered it keeps its result, its record having been forced first. A view change keeps the peer prefixes of the
/// write view and of this holder only, and a collection drops the delete stamps up to its floor (G7, [HolderState]).
public final class GlobalHolder {
    private static final String APPLY_RING_VIEW = "HolderApplyRingView";
    private static final String APPLY_INCARNATION_CLOSE = "HolderApplyIncarnationClose";
    private static final String RECEIVE_PUT = "HolderReceivePut";
    private static final String APPLY_DELETE = "HolderApplyDelete";
    private static final String SEND_DIGEST = "HolderSendDigest";
    private static final String APPLY_REPAIR = "HolderApplyRepair";
    private static final String COLLECT_TOMBSTONES = "HolderCollectTombstones";
    private static final String CRASH = "HolderCrash";
    private static final String RESTART = "HolderRestart";

    /// Whether the holder takes actions. DOWN is the model's crash (DP:497-505); AWAITING_REPLAY is the down after a block
    /// store call of unknown outcome, or after a replay that failed. Both are left only by a replay from the disk
    /// ([#restart]).
    private enum Liveness {
        UP,
        DOWN,
        AWAITING_REPLAY
    }

    private final NodeId self;
    private BlockStore store;
    private RingViewStore views;
    private HolderState state;
    private Liveness liveness = Liveness.UP;
    private volatile Option<TraceSink> trace = none();

    private GlobalHolder(NodeId self, BlockStore store, RingViewStore views, HolderState state) {
        this.self = self;
        this.store = new WatchedStore(store);
        this.views = views;
        this.state = state;
    }

    /// The holder `self` booted from `store`'s checkpoint and journal ([HolderReplay]): a checkpoint or a journal with
    /// records is replayed and its views win over `genesis`; an empty journal without a checkpoint starts at `genesis`,
    /// recorded forced. Refused when the genesis view is refused (D-I9, [RingViewStore#applyView]), when the journal or
    /// checkpoint is damaged, or when a live block's file is missing ([HolderError.BlockFileMissing]).
    public static Result<GlobalHolder> globalHolder(NodeId self, RingView genesis, BlockStore store) {
        return HolderReplay.replayed(self, some(genesis), store).map(replayed -> new GlobalHolder(self,
                                                                                                  store,
                                                                                                  replayed.views(),
                                                                                                  replayed.state()));
    }

    /// Test-only trace hook for TLA+ trace validation (`tools/tla/trace.py`, spec `DhtDataPlane`): absent in production,
    /// where no event is built and the sink's monitor is never taken. When set, each region that the model would take as
    /// a step records the event `(actionName, self)` under the sink's monitor, taken inside this holder's monitor (holder,
    /// then sink: the only order), so holders sharing one sink record a linearization of their regions. A refused region
    /// records nothing.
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
        return liveness == Liveness.UP;
    }

    /// The one entry point for changes to stored data: a put, a delete, an incarnation close, a repair from a peer's
    /// digest, or a tombstone collection, each applied as one atomic region, or refused with a [HolderError].
    public Result<StorageOutcome> applyStorageMutation(StorageMutation mutation) {
        return switch (mutation) {
            case Put put -> receivePut(put);
            case Delete delete -> applyDelete(delete);
            case IncarnationClose close -> applyIncarnationClose(close);
            case Repair repair -> applyRepair(repair);
            case Collect collect -> collectTombstones(collect);
        };
    }

    /// Adopt `view` as this holder's ring view (DP:336-351): only a view of this holder's ring, accepted by the D-I9
    /// view fence in `(authInc, ringEpoch, gcEpoch)` order ([RingViewStore#applyView], the model's guard DP:340).
    ///
    /// ```tla DhtDataPlane:HolderApplyRingView
    /// \* SIDE: holder | Apply strictly monotone RingView (D3-N2: NEVER skips unapplied earlier-inc deletes!)
    /// HolderApplyRingView(h) ==
    ///     /\ hUp[h]
    ///     /\ \E m \in msgs :
    ///         /\ m.type = "RingView"
    ///         /\ (m.ringVer > hRingVer[h] \/ (m.ringVer = hRingVer[h] /\ m.gcStamp > hCurrGcStamp[h]))
    ///         /\ LET newInc == m.ringVer \div 10 IN
    ///            /\ hRingVer'     = [hRingVer EXCEPT ![h] = m.ringVer]
    ///            /\ hCurrGcStamp' = [hCurrGcStamp EXCEPT ![h] = m.gcStamp]
    ///            /\ hWriteView'   = [hWriteView EXCEPT ![h] = m.writeView]
    ///            /\ IF MutSkipIncClose /\ newInc > hAppliedInc[h]
    ///               THEN /\ hAppliedInc' = [hAppliedInc EXCEPT ![h] = newInc]
    ///                    /\ hAppliedIdx' = [hAppliedIdx EXCEPT ![h] = 0]
    ///                    /\ hDelLogStamp' = [hDelLogStamp EXCEPT ![h] = [i \in 1..MaxDelPerInc |-> 0]]
    ///               ELSE UNCHANGED <<hAppliedInc, hAppliedIdx, hDelLogStamp>>
    ///     /\ UNCHANGED <<clientVars, hUp, hLive, hPayload, hTombs, hPeerDelSeq, hGcFloor,
    ///                    hCollectedGcStamp, hHasCollected, authVars, envVars, msgs>>
    /// ```
    public Result<RingView> applyRingView(RingView view) {
        return region(APPLY_RING_VIEW, () -> ringViewStep(view), Result::isSuccess);
    }

    /// This holder's digest for its write-view peers (DP:425-437).
    ///
    /// ```tla DhtDataPlane:HolderSendDigest
    /// \* SIDE: holder | Send partition digest + gap-free appliedDelSeq to peers in writeView
    /// HolderSendDigest(h) ==
    ///     /\ hUp[h]
    ///     /\ h \in hWriteView[h]
    ///     /\ LET ds  == DelSeq(hAppliedInc[h], hAppliedIdx[h])
    ///            msg == [type |-> "Digest", from |-> h, ringVer |-> hRingVer[h],
    ///                    delSeq |-> ds, live |-> hLive[h], payload |-> hPayload[h]]
    ///            mine == { d \in msgs : d.type = "Digest" /\ d.from = h }
    ///        IN /\ msg \notin msgs
    ///           /\ IF Cardinality(mine) < DigestSlots
    ///              THEN msgs' = msgs \union {msg}
    ///              ELSE \E old \in mine : msgs' = (msgs \ {old}) \union {msg}
    ///     /\ UNCHANGED <<clientVars, holderVars, authVars, envVars>>
    /// ```
    public Result<Digest> sendDigest() {
        return region(SEND_DIGEST, this::sendDigestStep, Result::isSuccess);
    }

    /// The holder goes down (DP:497-505): every action is refused until [#restart]; the state is kept.
    ///
    /// ```tla DhtDataPlane:HolderCrash
    /// \* SIDE: holder | Holder crashes — durable LocalDiskTier volume stays INTACT
    /// HolderCrash(h) ==
    ///     /\ AllowCrashRestart
    ///     /\ hUp[h]
    ///     /\ \E m \in msgs : m.type = "CrashTrigger" /\ m.to = h
    ///     /\ hUp' = [hUp EXCEPT ![h] = FALSE]
    ///     /\ UNCHANGED <<clientVars, hRingVer, hCurrGcStamp, hWriteView, hLive, hPayload,
    ///                    hTombs, hAppliedInc, hAppliedIdx, hDelLogStamp, hPeerDelSeq, hGcFloor,
    ///                    hCollectedGcStamp, hHasCollected, authVars, envVars, msgs>>
    /// ```
    public Result<Unit> crash() {
        return region(CRASH, this::crashStep, Result::isSuccess);
    }

    /// The holder comes back up (DP:508-515) with the state its journal holds: the store is closed and opened again, and
    /// the state replayed from it ([HolderReplay]), from DOWN and from AWAITING_REPLAY alike (G11). The replay runs only
    /// after the old store's tier calls settled (C-D9B-UNLINK.am1). A failed replay, or calls still in flight after the
    /// bound (retryable), leaves the holder down, AWAITING_REPLAY.
    ///
    /// ```tla DhtDataPlane:HolderRestart
    /// \* SIDE: holder | Holder restarts with surviving LocalDiskTier volume INTACT
    /// HolderRestart(h) ==
    ///     /\ AllowCrashRestart
    ///     /\ ~hUp[h]
    ///     /\ hUp' = [hUp EXCEPT ![h] = TRUE]
    ///     /\ UNCHANGED <<clientVars, hRingVer, hCurrGcStamp, hWriteView, hLive, hPayload,
    ///                    hTombs, hAppliedInc, hAppliedIdx, hDelLogStamp, hPeerDelSeq, hGcFloor,
    ///                    hCollectedGcStamp, hHasCollected, authVars, envVars, msgs>>
    /// ```
    public Result<Unit> restart() {
        return region(RESTART, this::restartStep, Result::isSuccess);
    }

    /// D-I8 content hash integrity, the one enforcer: `payload` is block `blockId` only when it hashes to it. Called for
    /// every put and for every block a repair adopts.
    public static Result<Unit> verifyBlockPayload(BlockId blockId, byte[] payload) {
        return BlockId.blockId(payload)
                      .filter(contentHashMismatch(blockId),
                              computed -> computed.equals(blockId))
                      .mapToUnit();
    }

    // --- HolderReceivePut (DP:368-400)
    /// A put, one region: refused, answered stale, acknowledged as present (its stamp raised first) or stored.
    ///
    /// ```tla DhtDataPlane:HolderReceivePut
    /// \* SIDE: holder | Handle PutBlock (D-I8 content hash, D2-N1 AlreadyPresent bump, D3-N4 effStamp check)
    /// HolderReceivePut(h) ==
    ///     /\ hUp[h]
    ///     /\ \E m \in msgs :
    ///         /\ m.type = "PutBlock"
    ///         /\ m.to = h
    ///         /\ m.ringVer = hRingVer[h]
    ///         /\ h \in hWriteView[h]
    ///         /\ (MutDropHashCheck \/ m.payload = m.b)
    ///         /\ LET effStamp == IF m.gcStamp > hCurrGcStamp[h] THEN m.gcStamp ELSE hCurrGcStamp[h]
    ///                stale    == (effStamp <= hCollectedGcStamp[h]) \/
    ///                            (hTombs[h][m.b].gcStamp > 0 /\ effStamp <= hTombs[h][m.b].gcStamp)
    ///            IN
    ///            IF stale
    ///            THEN /\ msgs' = msgs \union
    ///                     { [type |-> "PutStaleGcEpoch", to |-> m.from, from |-> h, b |-> m.b,
    ///                        reqGcStamp |-> m.gcStamp, ringVer |-> hRingVer[h],
    ///                        gcStamp |-> hCurrGcStamp[h], writeView |-> hWriteView[h]] }
    ///                 /\ UNCHANGED <<hLive, hPayload>>
    ///            ELSE IF hLive[h][m.b] > 0
    ///            THEN \* D2-N1: AlreadyPresent durably bumps GcStamp metadata >= effStamp
    ///                 /\ hLive' = IF ~MutSkipAlreadyPresentBump
    ///                             THEN [hLive EXCEPT ![h][m.b] = IF effStamp > @ THEN effStamp ELSE @]
    ///                             ELSE hLive
    ///                 /\ msgs'  = msgs \union
    ///                     { [type |-> "PutAck", to |-> m.from, from |-> h, b |-> m.b,
    ///                        reqGcStamp |-> m.gcStamp, effStamp |-> effStamp] }
    ///                 /\ UNCHANGED hPayload
    ///            ELSE /\ hLive'    = [hLive EXCEPT ![h][m.b] = effStamp]
    ///                 /\ hPayload' = [hPayload EXCEPT ![h][m.b] = m.payload]
    ///                 /\ msgs'     = msgs \union
    ///                     { [type |-> "PutAck", to |-> m.from, from |-> h, b |-> m.b,
    ///                        reqGcStamp |-> m.gcStamp, effStamp |-> effStamp] }
    ///     /\ UNCHANGED <<clientVars, hUp, hRingVer, hCurrGcStamp, hWriteView, hTombs,
    ///                    hAppliedInc, hAppliedIdx, hDelLogStamp, hPeerDelSeq, hGcFloor,
    ///                    hCollectedGcStamp, hHasCollected, authVars, envVars>>
    /// ```
    private Result<StorageOutcome> receivePut(Put put) {
        return region(RECEIVE_PUT, () -> receivePutStep(put), GlobalHolder::putFired);
    }

    private Result<StorageOutcome> receivePutStep(Put put) {
        return ensureUp().flatMap(_ -> checkEligibility(put))
                       .flatMap(GlobalHolder::verifyPut)
                       .flatMap(this::storePut);
    }

    /// D-I4 responsibility for puts, the one enforcer: a holder stores a put only at its own ring version and only while
    /// it is in its own write view (DP:373-374); otherwise it answers its view.
    private Result<Put> checkEligibility(Put put) {
        return put.ringVersion()
                  .equals(state.ringVersion()) && state.writeView()
                                                       .contains(self)
               ? success(put)
               : wrongEpoch(state.view()).result();
    }

    private static Result<Put> verifyPut(Put put) {
        return verifyBlockPayload(put.blockId(), put.payload()).map(_ -> put);
    }

    /// D-I2b, DP:376-399: a stale put is answered with the holder's view; a present block's stamp is raised to the
    /// effective stamp before the ack; a new block is stored at the effective stamp.
    private Result<StorageOutcome> storePut(Put put) {
        var effStamp = max(put.gcStamp(), state.currGcStamp());

        return isStale(put.blockId(), effStamp)
               ? putStaleGcEpoch(put.blockId(), put.gcStamp(), state.view()).result()
               : state.liveStamp(put.blockId())
                      .fold(() -> storeNew(put, effStamp),
                            stored -> alreadyPresent(put, stored, effStamp));
    }

    /// DP:377-378: at or below the collected stamp, or at or below the block's tombstone.
    private boolean isStale(BlockId blockId, GcStamp effStamp) {
        return atOrBelow(effStamp, state.collectedGcStamp()) || atOrBelow(effStamp,
                                                                          state.tombstone(blockId)
                                                                               .map(Tombstone::gcStamp));
    }

    private Result<StorageOutcome> storeNew(Put put, GcStamp effStamp) {
        return store.put(put.blockId(),
                         put.payload(),
                         effStamp)
                    .map(_ -> commit(state.withLive(put.blockId(),
                                                    effStamp)))
                    .map(_ -> putAck(put.blockId(),
                                     put.gcStamp(),
                                     effStamp));
    }

    /// D2-N1 (DP:386-394): an already present block keeps the higher of its stamp and the effective stamp, durably,
    /// before the ack.
    private Result<StorageOutcome> alreadyPresent(Put put, GcStamp stored, GcStamp effStamp) {
        return effStamp.compareTo(stored) > 0
               ? bumpThenAck(put, effStamp)
               : success(putAck(put.blockId(), put.gcStamp(), effStamp));
    }

    private Result<StorageOutcome> bumpThenAck(Put put, GcStamp effStamp) {
        return store.bump(put.blockId(),
                          effStamp)
                    .map(_ -> commit(state.withLive(put.blockId(),
                                                    effStamp)))
                    .map(_ -> putAck(put.blockId(),
                                     put.gcStamp(),
                                     effStamp));
    }

    /// The model takes a put as a step when it stores, acknowledges or answers stale; a put refused by a guard is no step.
    private static boolean putFired(Result<StorageOutcome> result) {
        return result.fold(cause -> cause instanceof PutStaleGcEpoch, _ -> true);
    }

    // --- HolderApplyDelete (DP:403-421)
    /// A delete, one region: applied in the gap-free order of the applied incarnation, or refused.
    ///
    /// ```tla DhtDataPlane:HolderApplyDelete
    /// \* SIDE: holder | Apply P8 DeleteEvent strictly in gap-free unified (authInc, idx) order (D3-N2)
    /// HolderApplyDelete(h) ==
    ///     /\ hUp[h]
    ///     /\ \E m \in msgs :
    ///         /\ m.type = "DeleteEvent"
    ///         /\ m.authInc = hAppliedInc[h]
    ///         /\ m.idx = hAppliedIdx[h] + 1
    ///         /\ hAppliedIdx'  = [hAppliedIdx EXCEPT ![h] = m.idx]
    ///         /\ hDelLogStamp' = [hDelLogStamp EXCEPT ![h][m.idx] = m.gcStamp]
    ///         /\ hPeerDelSeq'  = [hPeerDelSeq EXCEPT ![h][h] = m.delSeq]
    ///         /\ hTombs'       = [hTombs EXCEPT ![h][m.b] =
    ///                                 IF m.gcStamp >= @.gcStamp
    ///                                 THEN [delSeq |-> m.delSeq, gcStamp |-> m.gcStamp]
    ///                                 ELSE @]
    ///         /\ IF hLive[h][m.b] > 0 /\ hLive[h][m.b] <= m.gcStamp
    ///            THEN /\ hLive'    = [hLive EXCEPT ![h][m.b] = 0]
    ///                 /\ hPayload' = [hPayload EXCEPT ![h][m.b] = 0]
    ///            ELSE UNCHANGED <<hLive, hPayload>>
    ///     /\ UNCHANGED <<clientVars, hUp, hRingVer, hCurrGcStamp, hWriteView, hAppliedInc,
    ///                    hGcFloor, hCollectedGcStamp, hHasCollected, authVars, envVars, msgs>>
    /// ```
    private Result<StorageOutcome> applyDelete(Delete delete) {
        return region(APPLY_DELETE, () -> applyDeleteStep(delete), Result::isSuccess);
    }

    private Result<StorageOutcome> applyDeleteStep(Delete delete) {
        return ensureUp().flatMap(_ -> nextInOrder(delete))
                       .flatMap(this::recordDelete);
    }

    /// D-I2b, DP:409-410: deletes apply strictly in the gap-free `(authInc, idx)` order of the applied incarnation.
    private Result<Delete> nextInOrder(Delete delete) {
        var applied = state.appliedDelPrefix();

        return delete.delSeq()
                     .equals(delSeq(applied.authInc(),
                                    applied.delIdx() + 1))
               ? success(delete)
               : deleteOutOfOrder(applied, delete.delSeq()).result();
    }

    /// The DELETE record is forced before the region commits; it drops a block it covers (journal-first, #4188).
    private Result<StorageOutcome> recordDelete(Delete delete) {
        return store.journal(StateRecord.Delete.delete(delete))
                    .map(_ -> commit(state.withDelete(self, delete)))
                    .map(_ -> deleteApplied(delete.delSeq()));
    }

    // --- HolderApplyIncarnationClose (DP:353-366)
    /// An incarnation close, one region: crossed once every retained delete of the applied incarnation is applied.
    ///
    /// ```tla DhtDataPlane:HolderApplyIncarnationClose
    /// \* SIDE: holder | Cross IncarnationClose strictly after applying ALL retained deletes of prevInc (D4-N1: >=, never ==!)
    /// HolderApplyIncarnationClose(h) ==
    ///     /\ hUp[h]
    ///     /\ \E m \in msgs :
    ///         /\ m.type = "IncarnationClose"
    ///         /\ m.prevInc = hAppliedInc[h]
    ///         /\ (IF MutStrictEqIncClose THEN hAppliedIdx[h] = m.lastIdx ELSE hAppliedIdx[h] >= m.lastIdx)
    ///         /\ hAppliedInc'  = [hAppliedInc EXCEPT ![h] = m.nextInc]
    ///         /\ hAppliedIdx'  = [hAppliedIdx EXCEPT ![h] = 0]
    ///         /\ hDelLogStamp' = [hDelLogStamp EXCEPT ![h] = [i \in 1..MaxDelPerInc |-> 0]]
    ///         /\ hPeerDelSeq'  = [hPeerDelSeq EXCEPT ![h][h] = DelSeq(m.nextInc, 0)]
    ///     /\ UNCHANGED <<clientVars, hUp, hRingVer, hCurrGcStamp, hWriteView, hLive, hPayload,
    ///                    hTombs, hGcFloor, hCollectedGcStamp, hHasCollected, authVars, envVars, msgs>>
    /// ```
    private Result<StorageOutcome> applyIncarnationClose(IncarnationClose close) {
        return region(APPLY_INCARNATION_CLOSE, () -> incarnationCloseStep(close), Result::isSuccess);
    }

    private Result<StorageOutcome> incarnationCloseStep(IncarnationClose close) {
        return ensureUp().flatMap(_ -> closable(close))
                       .flatMap(_ -> store.journal(StateRecord.IncarnationClose.incarnationClose(close.nextInc())))
                       .map(_ -> commit(state.withIncarnation(self,
                                                              close.nextInc())))
                       .map(_ -> incarnationCrossed(close.nextInc()));
    }

    /// D-I2b, DP:358-359 (D4-N1): cross only from the applied incarnation and only once every retained delete of it is
    /// applied, `appliedIdx >= lastIdx`, never `==` alone.
    private Result<IncarnationClose> closable(IncarnationClose close) {
        var applied = state.appliedDelPrefix();

        return close.prevInc() == applied.authInc() && applied.delIdx() >= close.lastIdx()
               ? success(close)
               : incarnationNotClosable(applied, close).result();
    }

    // --- HolderApplyRingView (DP:336-351)
    /// The fence is asked first on a copy, the VIEW is forced, and only then the fence and the state move: a failed
    /// append never leaves the fence ahead of the state.
    private Result<RingView> ringViewStep(RingView view) {
        return ensureUp().flatMap(_ -> sameRing(view))
                       .flatMap(this::admittedByFence)
                       .flatMap(admitted -> store.journal(StateRecord.View.view(admitted)))
                       .flatMap(_ -> views.applyView(view))
                       .map(this::adoptView);
    }

    /// The D-I9 verdict on `view` without installing it: the same rule over a copy of the current view of its ring.
    private Result<RingView> admittedByFence(RingView view) {
        return trialFence(view).applyView(view);
    }

    private RingViewStore trialFence(RingView view) {
        var copy = new ConcurrentHashMap<RingId, RingView>();

        views.current(view.ringId()).onPresent(current -> copy.put(current.ringId(), current));

        return RingViewStore.ringViewStore(copy);
    }

    private Result<RingView> sameRing(RingView view) {
        return view.ringId()
                   .equals(state.view().ringId())
               ? success(view)
               : wrongRing(state.view().ringId(),
                           view.ringId()).result();
    }

    private RingView adoptView(RingView view) {
        commit(state.withView(self, view));

        return view;
    }

    // --- HolderSendDigest (DP:425-437)
    private Result<Digest> sendDigestStep() {
        return ensureUp().flatMap(_ -> ensureInWriteView())
                       .flatMap(_ -> liveBlocks())
                       .map(live -> Digest.digest(self,
                                                  state.ringVersion(),
                                                  state.appliedDelPrefix(),
                                                  live));
    }

    private Result<Map<BlockId, LiveBlock>> liveBlocks() {
        return Result.allOf(state.live()
                                 .entrySet()
                                 .stream()
                                 .map(entry -> readLive(entry.getKey(),
                                                        entry.getValue()))
                                 .toList()).map(entries -> entries.stream()
                                                                  .collect(Collectors.toMap(Map.Entry::getKey,
                                                                                            Map.Entry::getValue)));
    }

    private Result<Map.Entry<BlockId, LiveBlock>> readLive(BlockId blockId, GcStamp stamp) {
        return store.read(blockId)
                    .map(payload -> Map.entry(blockId,
                                              liveBlock(stamp, payload)));
    }

    // --- HolderApplyRepair (DP:440-468)
    /// A repair from a peer's digest, one region: the peer's prefix rises and the adoptable blocks are stored, or refused.
    ///
    /// ```tla DhtDataPlane:HolderApplyRepair
    /// \* SIDE: holder | Apply peer digest & repair missing live blocks (A-05c)
    /// HolderApplyRepair(h) ==
    ///     /\ ~MutSkipRepair
    ///     /\ hUp[h]
    ///     /\ h \in hWriteView[h]
    ///     /\ \E m \in msgs :
    ///         /\ m.type = "Digest"
    ///         /\ m.from # h
    ///         /\ m.from \in hWriteView[h]
    ///         /\ m.ringVer = hRingVer[h]
    ///         /\ LET newPeerDel == IF m.delSeq > hPeerDelSeq[h][m.from]
    ///                              THEN m.delSeq ELSE hPeerDelSeq[h][m.from]
    ///                canRepair  == MutDropGcFloorCheck \/ m.delSeq >= hGcFloor[h]
    ///                newLive    == [b \in Blocks |->
    ///                                 IF hLive[h][b] > 0 THEN hLive[h][b]
    ///                                 ELSE IF canRepair /\ m.live[b] > 0 /\
    ///                                         (hTombs[h][b].gcStamp = 0 \/ m.live[b] > hTombs[h][b].gcStamp)
    ///                                      THEN m.live[b]
    ///                                      ELSE 0]
    ///                newPay     == [b \in Blocks |->
    ///                                 IF hLive[h][b] > 0 THEN hPayload[h][b]
    ///                                 ELSE IF newLive[b] > 0 THEN m.payload[b]
    ///                                 ELSE 0]
    ///            IN
    ///            /\ (newPeerDel # hPeerDelSeq[h][m.from] \/ newLive # hLive[h])
    ///            /\ hPeerDelSeq' = [hPeerDelSeq EXCEPT ![h][m.from] = newPeerDel]
    ///            /\ hLive'       = [hLive EXCEPT ![h] = newLive]
    ///            /\ hPayload'    = [hPayload EXCEPT ![h] = newPay]
    ///     /\ UNCHANGED <<clientVars, hUp, hRingVer, hCurrGcStamp, hWriteView, hTombs,
    ///                    hAppliedInc, hAppliedIdx, hDelLogStamp, hGcFloor,
    ///                    hCollectedGcStamp, hHasCollected, authVars, envVars, msgs>>
    /// ```
    private Result<StorageOutcome> applyRepair(Repair repair) {
        return region(APPLY_REPAIR, () -> repairStep(repair.digest()), Result::isSuccess);
    }

    private Result<StorageOutcome> repairStep(Digest digest) {
        return ensureUp().flatMap(_ -> ensureInWriteView())
                       .flatMap(_ -> acceptDigest(digest))
                       .map(this::repairPlan)
                       .flatMap(this::applyRepairPlan);
    }

    /// DP:446-448: a digest of a write-view peer other than this holder, at this holder's ring version.
    private Result<Digest> acceptDigest(Digest digest) {
        return ! digest.from()
                       .equals(self) && state.writeView()
                                             .contains(digest.from()) && digest.ringVersion()
                                                                               .equals(state.ringVersion())
               ? success(digest)
               : digestRefused(digest.from(), digest.ringVersion(), state.view()).result();
    }

    /// What a digest changes (DP:449-462): the sender's recorded prefix rises to the digest's, and only when the digest's
    /// prefix is at or above this holder's GC floor (D-I2b) are its blocks adopted.
    private RepairPlan repairPlan(Digest digest) {
        var peerPrefix = max(digest.delSeq(),
                             state.peerPrefix(digest.from()));

        return RepairPlan.repairPlan(digest.from(),
                                     peerPrefix,
                                     digest.delSeq().compareTo(state.gcFloor()) >= 0
                                     ? adoptable(digest)
                                     : Map.of());
    }

    /// DP:452-458: a block not live here, live in the digest, with no tombstone at or above the digest's stamp, and
    /// whose payload hashes to it (D-I8).
    private Map<BlockId, LiveBlock> adoptable(Digest digest) {
        return digest.live()
                     .entrySet()
                     .stream()
                     .filter(entry -> state.liveStamp(entry.getKey())
                                           .isEmpty())
                     .filter(entry -> !atOrBelow(entry.getValue().stamp(),
                                                 state.tombstone(entry.getKey()).map(Tombstone::gcStamp)))
                     .filter(entry -> verifyBlockPayload(entry.getKey(),
                                                         entry.getValue().payload()).isSuccess())
                     .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
    }

    /// DP:463-466: a digest that changes nothing is no step.
    private Result<StorageOutcome> applyRepairPlan(RepairPlan plan) {
        return plan.peerPrefix()
                   .equals(state.peerPrefix(plan.from())) && plan.adopted()
                                                                 .isEmpty()
               ? repairChangedNothing(plan.from()).result()
               : storeAdopted(plan).flatMap(_ -> journaledPeer(plan))
                             .map(_ -> commit(state.withPeerPrefix(plan.from(),
                                                                   plan.peerPrefix())
                                                   .withLive(plan.stamps())))
                             .map(_ -> repaired(plan.from(),
                                                plan.peerPrefix(),
                                                plan.adopted().keySet()));
    }

    /// The peer's applied prefix, appended unforced (G4 b): a later forced record of this partition carries it to the
    /// disk, and a crash before one loses only a prefix the peer's next digest reports again.
    private Result<Unit> journaledPeer(RepairPlan plan) {
        return store.journal(StateRecord.Peer.peer(plan.from(), plan.peerPrefix()));
    }

    /// Every adopted block is stored, or none is: the state lists none of them live before the region, so a failed put
    /// is undone by dropping them all (BER, by the inverse of the writes; a drop of an absent block succeeds, so the
    /// compensation does not depend on which puts ran). A compensation that itself fails is reported with the put's cause.
    private Result<Unit> storeAdopted(RepairPlan plan) {
        return Result.allOf(plan.adopted()
                                .entrySet()
                                .stream()
                                .map(entry -> store.put(entry.getKey(),
                                                        entry.getValue().payload(),
                                                        entry.getValue().stamp()))
                                .toList())
                     .mapToUnit()
                     .fold(cause -> undoAdopted(plan, cause),
                           _ -> unitResult());
    }

    private Result<Unit> undoAdopted(RepairPlan plan, Cause cause) {
        return Result.allOf(List.of(cause.<Unit> result(), dropAdopted(plan))).mapToUnit();
    }

    private Result<Unit> dropAdopted(RepairPlan plan) {
        return Result.allOf(plan.adopted().keySet().stream().map(store::drop).toList()).mapToUnit();
    }

    /// One repair's effect, computed before any of it is applied.
    record RepairPlan(NodeId from, DelSeq peerPrefix, Map<BlockId, LiveBlock> adopted) {
        static RepairPlan repairPlan(NodeId from, DelSeq peerPrefix, Map<BlockId, LiveBlock> adopted) {
            return new RepairPlan(from, peerPrefix, adopted);
        }

        Map<BlockId, GcStamp> stamps() {
            return adopted.entrySet()
                          .stream()
                          .collect(Collectors.toMap(Map.Entry::getKey,
                                                    entry -> entry.getValue()
                                                                  .stamp()));
        }
    }

    // --- HolderCollectTombstones (DP:471-495)
    /// A tombstone collection, one region: the floor moves to the target, or refused.
    ///
    /// ```tla DhtDataPlane:HolderCollectTombstones
    /// \* SIDE: holder | Collect tombstones ONLY once ALL writeView holders applied prefix T
    /// HolderCollectTombstones(h) ==
    ///     /\ ~MutSkipCollect
    ///     /\ hUp[h]
    ///     /\ h \in hWriteView[h]
    ///     /\ \E idx \in 1..MaxDelPerInc :
    ///         LET T == DelSeq(hAppliedInc[h], idx) IN
    ///         /\ T > hGcFloor[h]
    ///         /\ hAppliedIdx[h] >= idx
    ///         /\ \A q \in hWriteView[h] : hPeerDelSeq[h][q] >= T
    ///         /\ \A i \in 1..idx : hDelLogStamp[h][i] < hCurrGcStamp[h]
    ///         /\ LET maxDelGs == CHOOSE gs \in { hDelLogStamp[h][i] : i \in 1..idx } :
    ///                                 \A i \in 1..idx : hDelLogStamp[h][i] <= gs
    ///            IN
    ///            /\ hGcFloor'          = [hGcFloor EXCEPT ![h] = T]
    ///            /\ hCollectedGcStamp' = [hCollectedGcStamp EXCEPT ![h] =
    ///                                         IF maxDelGs > @ THEN maxDelGs ELSE @]
    ///            /\ hHasCollected'     = [hHasCollected EXCEPT ![h] = TRUE]
    ///            /\ hTombs'            = [hTombs EXCEPT ![h] =
    ///                                         [b \in Blocks |->
    ///                                             IF hTombs[h][b].delSeq <= T
    ///                                             THEN NoTomb ELSE hTombs[h][b]]]
    ///     /\ UNCHANGED <<clientVars, hUp, hRingVer, hCurrGcStamp, hWriteView, hLive, hPayload,
    ///                    hAppliedInc, hAppliedIdx, hDelLogStamp, hPeerDelSeq, authVars, envVars, msgs>>
    /// ```
    private Result<StorageOutcome> collectTombstones(Collect collect) {
        return region(COLLECT_TOMBSTONES, () -> collectStep(collect.target()), Result::isSuccess);
    }

    private Result<StorageOutcome> collectStep(DelSeq target) {
        return ensureUp().flatMap(_ -> ensureInWriteView())
                       .flatMap(_ -> collectable(target))
                       .flatMap(_ -> store.journal(StateRecord.Collect.collect(target)))
                       .map(_ -> commit(state.withCollected(target)))
                       .map(_ -> collected(target));
    }

    /// D-L2, DP:476-481: `target` is a delete of the applied incarnation above the floor and applied here, every
    /// write-view member reported a prefix at or above it, and every delete up to it is of a sweep before the current one.
    private Result<DelSeq> collectable(DelSeq target) {
        return isCollectable(target)
               ? success(target)
               : collectNotEnabled(target, state.gcFloor(), state.appliedDelPrefix()).result();
    }

    private boolean isCollectable(DelSeq target) {
        var applied = state.appliedDelPrefix();

        return target.authInc() == applied.authInc()
               && target.delIdx() >= 1
               && target.compareTo(state.gcFloor()) > 0
               && applied.delIdx() >= target.delIdx()
               && reportedByWriteView(target)
               && sweptBeforeCurrent(target);
    }

    private boolean reportedByWriteView(DelSeq target) {
        return state.writeView()
                    .stream()
                    .allMatch(node -> state.peerPrefix(node)
                                           .compareTo(target) >= 0);
    }

    /// Stamps at or below the floor were below `currGcStamp` when collected and it only rises (G7), so only the stamps
    /// after the floor are asked.
    private boolean sweptBeforeCurrent(DelSeq target) {
        return state.delStampsUpTo(target)
                    .stream()
                    .allMatch(stamp -> stamp.compareTo(state.currGcStamp()) < 0);
    }

    // --- HolderCrash (DP:497-505), HolderRestart (DP:508-515)
    private Result<Unit> crashStep() {
        return ensureUp().map(_ -> setLiveness(Liveness.DOWN));
    }

    private Result<Unit> restartStep() {
        return switch (liveness) {
            case UP -> HOLDER_UP.result();
            case DOWN, AWAITING_REPLAY -> replayFromDisk();
        };
    }

    /// G11: never the memory. The old store is closed and a new one opened over the same files; the new store is kept even
    /// when its replay fails, so the next restart reopens the files again rather than a closed store. C-D9B-UNLINK.am1:
    /// the old store first quiesces, so no late tier call of it (a timed-out unlink) lands after the replay; when one is
    /// still in flight after the bound, restart fails retryable ([HolderError.StoreNotQuiesced]) and the old store stays.
    private Result<Unit> replayFromDisk() {
        return store.quiesced()
                    .flatMap(_ -> store.reopened())
                    .map(this::useStore)
                    .flatMap(fresh -> HolderReplay.replayed(self,
                                                            none(),
                                                            fresh))
                    .map(this::resumed)
                    .onFailure(_ -> setLiveness(Liveness.AWAITING_REPLAY));
    }

    private BlockStore useStore(BlockStore fresh) {
        store = new WatchedStore(fresh);

        return fresh;
    }

    private Unit resumed(HolderReplay.Replayed replayed) {
        views = replayed.views();
        commit(replayed.state());

        return setLiveness(Liveness.UP);
    }

    // --- shared guards and the region
    private Result<Unit> ensureUp() {
        return liveness == Liveness.UP
               ? unitResult()
               : HOLDER_DOWN.result();
    }

    private Result<Unit> ensureInWriteView() {
        return state.writeView()
                    .contains(self)
               ? unitResult()
               : notInWriteView(self, state.view()).result();
    }

    private Unit commit(HolderState next) {
        state = next;

        return unit();
    }

    private Unit setLiveness(Liveness next) {
        liveness = next;

        return unit();
    }

    /// The one seam for every block store call (C-D9-PORT-1): each call's result passes through [#watched] as the call
    /// returns, so a call of unknown outcome has taken the holder down before any region code sees the failure. The state
    /// and the store may differ then, so only a replay from the disk ([#restart]) brings the holder up. Calls run inside a
    /// region, under the holder's monitor, which is what guards the liveness write.
    private final class WatchedStore implements BlockStore {
        private final BlockStore delegate;

        private WatchedStore(BlockStore delegate) {
            this.delegate = delegate;
        }

        @Override
        public Result<Unit> put(BlockId blockId, byte[] payload, GcStamp stamp) {
            return watched(delegate.put(blockId, payload, stamp));
        }

        @Override
        public Result<Unit> bump(BlockId blockId, GcStamp stamp) {
            return watched(delegate.bump(blockId, stamp));
        }

        @Override
        public Result<Unit> drop(BlockId blockId) {
            return watched(delegate.drop(blockId));
        }

        @Override
        public Result<byte[]> read(BlockId blockId) {
            return watched(delegate.read(blockId));
        }

        @Override
        public Result<Unit> journal(StateRecord.Direct record) {
            return watched(delegate.journal(record));
        }

        @Override
        public List<StateRecord> replayed() {
            return delegate.replayed();
        }

        @Override
        public Result<Boolean> exists(BlockId blockId) {
            return watched(delegate.exists(blockId));
        }

        /// Opens the delegate again: the caller wraps the new store in a new seam.
        @Override
        public Result<BlockStore> reopened() {
            return delegate.reopened();
        }

        @Override
        public Result<Unit> quiesced() {
            return delegate.quiesced();
        }

        @Override
        public Option<Checkpoint> checkpoint() {
            return delegate.checkpoint();
        }

        @Override
        public boolean compactionDue() {
            return delegate.compactionDue();
        }

        @Override
        public Result<Unit> compacted(HolderState current) {
            return watched(delegate.compacted(current));
        }
    }

    private <T> Result<T> watched(Result<T> result) {
        return result.onFailure(this::awaitReplayWhenUnknown);
    }

    private Unit awaitReplayWhenUnknown(Cause cause) {
        return cause instanceof OutcomeUnknown
               ? setLiveness(Liveness.AWAITING_REPLAY)
               : unit();
    }

    /// One atomic region under this holder's monitor; recorded as `action` when `fired` says the model takes it as a step.
    /// A region that succeeded is followed, under the same monitor, by a compaction when the store says one is due
    /// (C-D9B-MECH G10: checked after each forced append, so after each region).
    private synchronized <R> Result<R> region(String action, Fn0<Result<R>> body, Predicate<Result<R>> fired) {
        return inRegion(action, body, fired).onSuccess(_ -> compactWhenDue());
    }

    /// FER after the region (map section 3): the region forced its records before it returned, so its result is honest
    /// whatever the compaction does, and the compaction's failure is absorbed here. Every compaction failure is
    /// [HolderError.OutcomeUnknown] ([GlobalBlockStore#compacted]), so the seam ([WatchedStore]) has already taken the
    /// holder to AWAITING_REPLAY, and the replay resolves the generation from the newest anchor. Pinned by
    /// `CheckpointCompactionTest` (an anchor write of unknown outcome keeps the triggering put and awaits replay).
    private Unit compactWhenDue() {
        return liveness == Liveness.UP && store.compactionDue()
               ? store.compacted(state)
                      .fold(_ -> unit(),
                            _ -> unit())
               : unit();
    }

    private <R> Result<R> inRegion(String action, Fn0<Result<R>> body, Predicate<Result<R>> fired) {
        return trace.fold(body::apply, sink -> recorded(sink, action, body, fired));
    }

    private <R> Result<R> recorded(TraceSink sink, String action, Fn0<Result<R>> body, Predicate<Result<R>> fired) {
        synchronized (sink) {
            var result = body.apply();

            return fired.test(result)
                   ? emitted(sink, action, result)
                   : result;
        }
    }

    private <R> Result<R> emitted(TraceSink sink, String action, Result<R> result) {
        sink.event(action, self);

        return result;
    }

    private static boolean atOrBelow(GcStamp stamp, Option<GcStamp> bound) {
        return bound.filter(limit -> stamp.compareTo(limit) <= 0)
                    .isPresent();
    }

    private static GcStamp max(GcStamp left, GcStamp right) {
        return left.compareTo(right) >= 0
               ? left
               : right;
    }

    private static DelSeq max(DelSeq left, DelSeq right) {
        return left.compareTo(right) >= 0
               ? left
               : right;
    }
}
