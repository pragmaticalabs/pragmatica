// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
/// The DHT redesign's global holder data plane (DHT Wave 1 D4): one partition's holder state, the one mutation entry
/// point over it, and the block store port it writes through. The spec of this package is the model
/// `DhtDataPlane.tla` (its nine `Holder*` actions); each action is one atomic region of [GlobalHolder].
///
/// The TLA+ model `DhtDataPlane` lives in doc-comment fragments, embedded verbatim, operator by operator, from the design's
/// `DhtDataPlane.tla` (Round 009, md5 c8d12814af34215ff8497eda6507c479). This skeleton carries the constants, the stamp and
/// sequence helpers, the variables and `Init` (`head`), and the parked actions, `Next`, `Spec`, `FairSpec`, the invariants,
/// the liveness properties and the reach probes (`tail`). Each of the nine holder actions sits on the [GlobalHolder] region
/// that implements it, and that region's trace event ([GlobalHolder#traceTo]) carries the action's name.
/// `tools/tla/check.sh DhtDataPlane <variant> integrations/dht/src/main/java` extracts and checks one config;
/// `tools/tla/run.sh small DhtDataPlane` runs every config with its expected verdict (`tools/tla/models.tsv`). Results are
/// bounds, not proofs: a passing config says no violation exists within its constants.
///
/// Parked in `tail` until their code lands, each marked with the lane that moves it:
/// - `AuthorityReleaseRoot`, `AuthorityAttachRoot`, `AuthorityStartSweep`, `AuthorityCommitDelete`,
///   `AuthorityRestoreIncarnation`: DHT Wave 1 D5 (the GC authority).
/// - `AuthorityRemoveCrashedHolder`: DHT wave 2 (the ring authority).
/// - `ClientApplyRingView`, `ClientStartPut`, `ClientCollectPutAck`, `ClientAbortOnStale`: DHT wave 2 (`GlobalClient`).
/// - `EnvTriggerCrash`, `EnvInjectCorruptPut`: the environment; they stay in the skeleton.
///
/// Where the code does what the model does not, so a pass says nothing about it:
/// - **Block store failures.** The model's store never fails. A region whose store call fails is no step and leaves state
///   and store as they were; a call of unknown outcome takes the holder down (AWAITING_REPLAY), which the model reaches
///   only as `HolderCrash`.
/// - **Restart.** `HolderRestart` keeps every `h*` variable; the code re-derives the state from the journal. A repair's PEER
///   record is appended unforced (G4 (b)), so a crash can lower a peer's recorded prefix to an earlier value. A lower peer
///   prefix only holds a collection back (DP:480 asks every write-view member for a prefix at or above the target) until
///   the peer's next digest raises it again (DP:449 takes the max).
/// - **Bounded state (G7, C-D9B-DP480).** A view change drops the peer prefixes outside the write view, and a collection
///   folds the delete stamps at or below its floor into the collected stamp; the model keeps both. No guard reads a dropped
///   entry ([HolderState]). The model's write view only shrinks, so it never reaches a re-added peer.
/// - **Repair hash check (D-I8).** A repair verifies every adopted payload against its block id; the model adopts the
///   digest's payload as sent. In every clean config `ContentIntegrity` holds on the sender, so the check drops no block
///   the model adopts.
/// - **Choices the model makes by `\E`.** The collection target is the caller's ([StorageMutation.Collect]); the model's
///   `msgs` channel, `DigestSlots` and the `CrashTrigger` message are the environment's; `hHasCollected` is a ghost of the
///   liveness properties with no field in the code; the model has one ring, the code also refuses a view of another ring.
///
/// ```tla DhtDataPlane:head
/// (*
///  * Strictly two-sided TLA+ model of the redesigned Global DHT Data Plane
///  * (oss/internal/ground-up-redesign/dht/dht.md §§4.2–4.5, Round 009 — Model phase).
///  *
///  * Bounds (named multipliers, set per cfg; see README "Bounds"): MaxPuts, DigestSlots, SYMMETRY HolderSym.
///  *
///  * Addresses reviews/dht-review-003..005.md (D3-N1..D3-N4, D4-N1, D4-N3, D4-N4, D5-N2, D5-N3):
///  *   - D3-N1 (HIGH): AuthorityStartSweep atomically bumps gcEpoch AND captures
///  *            authMarked' = authRoots; AuthorityCommitDelete checks
///  *            `b \notin authMarked` (stale mark snapshot, NOT live authRoots!);
///  *            redundant delete-log guard deleted from AuthorityAttachRoot so
///  *            `m.putGcStamp >= authSweepStart` is the SOLE unmasked guard
///  *            (DhtDataPlane_bad_stale_root_commit.cfg turns NoAckedWriteLost RED!).
///  *   - D3-N2 (MEDIUM, STRUCTURAL): Unified gap-free (authInc, delIdx) delete log
///  *            with explicit IncarnationClose(prevInc, lastIdx, nextInc); holders
///  *            never skip unapplied earlier-incarnation deletes on RingView and
///  *            advance strictly through DeleteEvent + IncarnationClose;
///  *            NoResurrection holds universally over the lexicographic prefix
///  *            `DelSeq(hAppliedInc[h], hAppliedIdx[h]) >= d.delSeq`.
///  *   - D2-N7: Enforces `ASSUME 2 * W > Cardinality(Holders)`.
///  *   - D3-N4: Spec and model both test `effStamp = max(putGcStamp, hCurrGcStamp)`.
///  *   - Explicit single-site mutant flags (ALL FALSE in clean cfgs; NEVER read
///  *     by any invariant) backed by DhtDataPlane_bad_*.cfg.
///  *
///  * Checked by hardened side-check-dht.py (m1..m9) and tlc-lint.py.
///  *)
/// EXTENDS Integers, FiniteSets, TLC
///
/// CONSTANTS
///     Clients,                   \* Set of client IDs (e.g., {1, 2})
///     Holders,                   \* Set of Global holder IDs (e.g., {1, 2, 3})
///     Blocks,                    \* Set of content-addressed BlockIds (e.g., {1, 2})
///     W,                         \* Write quorum (e.g., 2, with RF = Cardinality(Holders) = 3)
///     MaxDelPerInc,              \* Bound on per-incarnation delete index (e.g., 1 or 2)
///     MaxGcEpoch,                \* Bound on gcEpoch per incarnation (e.g., 2)
///     AllowDelete,               \* TRUE enables root release/attach + sweep + P8 delete
///     AllowCrashRestart,         \* TRUE enables holder crash/restart + view removal
///     AllowRestoreInc,           \* TRUE enables whole-cluster restore authInc 1 -> 2
///     AllowCorruptInject,        \* TRUE enables EnvInjectCorruptPut (tests ContentIntegrity)
///     PartialPutOnly,            \* TRUE sends put to strictly W < RF holders (exercises repair)
///     \* State-space bounds (R9 convergence; each is a named multiplier, see README "Bounds"):
///     MaxPuts,                   \* Bound on ClientStartPut per client (multiplier: repeated puts x target subsets x stamps)
///     DigestSlots,               \* Bound on coexisting undelivered Digest snapshots per sender (multiplier: 2^snapshots per holder).
///                                \*   0 = no digest gossip in this scenario (no repair, no tombstone collection).
///                                \*   A new snapshot beyond the bound supersedes one older snapshot of the same sender (gossip loss).
///                                \*   1 = any single stale snapshot; 2 = stale + fresh from one sender (needed by MutDropGcFloorCheck).
///     \* Single-site mutant flags (ALL FALSE in every clean cfg; NEVER read by any invariant!)
///     MutDropRootCommitGuard,    \* D3-N1(d): drop m.putGcStamp >= authSweepStart -> NoAckedWriteLost RED
///     MutSkipAlreadyPresentBump, \* D2-N1: skip AlreadyPresent stamp bump -> NoAckedWriteLost RED
///     MutDropHashCheck,          \* D1-12: drop m.payload = m.b -> ContentIntegrity RED
///     MutSkipIncClose,           \* D3-N2: reset hAppliedInc on RingView without IncarnationClose -> NoResurrection RED
///     MutStrictEqIncClose,       \* D4-N1: require hAppliedIdx = m.lastIdx instead of >= -> stalls CollectionAfterRestore RED
///     MutDeleteMarked,           \* R9 (Obl 7): drop b \notin authMarked -> DeleteOnlyUnreferenced RED
///     MutSkipRepair,             \* R9 (Obl 7): disable HolderApplyRepair -> RepairRestoresRF RED
///     MutSkipCollect,            \* R9 (Obl 7): disable HolderCollectTombstones -> CollectionEventuallyReclaims RED
///     MutDropGcFloorCheck        \* R9 (A-05c): drop sender.appliedDelPrefix >= local gcFloor on repair -> NoResurrection RED
///
/// ASSUME 2 * W > Cardinality(Holders)
/// ASSUME MaxPuts \in Nat /\ DigestSlots \in Nat
///
/// \* Holders are interchangeable (no action orders or names a specific holder), so safety cfgs
/// \* declare SYMMETRY HolderSym. Liveness cfgs (FairSpec) never declare it: TLC symmetry is unsound for liveness.
/// HolderSym == Permutations(Holders)
///
/// GcStamp(inc, ge) == inc * 10 + ge
/// RingVer(inc, ep) == inc * 10 + ep
/// DelSeq(inc, idx) == inc * 10 + idx
///
/// NoTomb == [delSeq |-> 0, gcStamp |-> 0]
///
/// VARIABLES
///     \* ---- Client-owned local state (indexed by [c]) ----
///     cRingVer,           \* [Clients -> Nat]
///     cGcStamp,           \* [Clients -> Nat]
///     cWriteView,         \* [Clients -> SUBSET Holders]
///     cPending,           \* [Clients -> SUBSET [b: Blocks, gcStamp: Nat, acks: SUBSET Holders, minEff: Nat]]
///     cAcked,             \* [Clients -> SUBSET [b: Blocks, gcStamp: Nat, ackers: SUBSET Holders]]
///     cPuts,              \* [Clients -> 0..MaxPuts] (count of started puts; bound only)
///     \* ---- Holder-owned local state (indexed by [h]) ----
///     hUp,                \* [Holders -> BOOLEAN]
///     hRingVer,           \* [Holders -> Nat]
///     hCurrGcStamp,       \* [Holders -> Nat]
///     hWriteView,         \* [Holders -> SUBSET Holders]
///     hLive,              \* [Holders -> [Blocks -> Nat]] (0 = absent, >0 = durable GcStamp)
///     hPayload,           \* [Holders -> [Blocks -> 0..9]] (0 = absent, must equal b when live)
///     hTombs,             \* [Holders -> [Blocks -> [delSeq: Nat, gcStamp: Nat]]]
///     hAppliedInc,        \* [Holders -> 1..2]
///     hAppliedIdx,        \* [Holders -> 0..MaxDelPerInc] (advances strictly through DeleteEvent + IncarnationClose)
///     hDelLogStamp,       \* [Holders -> [1..MaxDelPerInc -> Nat]]
///     hPeerDelSeq,        \* [Holders -> [Holders -> Nat]]
///     hGcFloor,           \* [Holders -> Nat] (DelSeq of collected prefix)
///     hCollectedGcStamp,  \* [Holders -> Nat]
///     hHasCollected,      \* [Holders -> BOOLEAN]
///     \* ---- Authority-owned state (SIDE: authority) ----
///     authInc,            \* 1..2
///     authRingEp,         \* 1..2
///     authGcEpoch,        \* 1..MaxGcEpoch
///     authSweepStart,     \* Nat (GcStamp of current sweep start; blocks < this are sweep-eligible)
///     authWriteView,      \* SUBSET Holders
///     authRoots,          \* SUBSET Blocks (live committed Core KV roots; grows & shrinks)
///     authMarked,         \* SUBSET Blocks (mark snapshot captured atomically with gcEpoch bump, D3-N1!)
///     authDelIdx,         \* 0..MaxDelPerInc
///     authDeleted,        \* SUBSET [delSeq: Nat, inc: 1..2, idx: 1..MaxDelPerInc, b: Blocks, gcStamp: Nat]
///     \* ---- Environment-owned state (SIDE: env) ----
///     envCrashed,         \* SUBSET Holders
///     envCorruptSent,     \* BOOLEAN
///     \* ---- Channel (sole cross-side coupling) ----
///     msgs
///
/// clientVars == <<cRingVer, cGcStamp, cWriteView, cPending, cAcked, cPuts>>
/// holderVars == <<hUp, hRingVer, hCurrGcStamp, hWriteView, hLive, hPayload, hTombs,
///                 hAppliedInc, hAppliedIdx, hDelLogStamp, hPeerDelSeq, hGcFloor,
///                 hCollectedGcStamp, hHasCollected>>
/// authVars   == <<authInc, authRingEp, authGcEpoch, authSweepStart, authWriteView,
///                 authRoots, authMarked, authDelIdx, authDeleted>>
/// envVars    == <<envCrashed, envCorruptSent>>
/// vars       == <<clientVars, holderVars, authVars, envVars, msgs>>
///
/// Init ==
///     LET initRv == RingVer(1, 1)
///         initGs == GcStamp(1, 1)
///     IN
///     /\ cRingVer          = [c \in Clients |-> initRv]
///     /\ cGcStamp          = [c \in Clients |-> initGs]
///     /\ cWriteView        = [c \in Clients |-> Holders]
///     /\ cPending          = [c \in Clients |-> {}]
///     /\ cAcked            = [c \in Clients |-> {}]
///     /\ cPuts             = [c \in Clients |-> 0]
///     /\ hUp               = [h \in Holders |-> TRUE]
///     /\ hRingVer          = [h \in Holders |-> initRv]
///     /\ hCurrGcStamp      = [h \in Holders |-> initGs]
///     /\ hWriteView        = [h \in Holders |-> Holders]
///     /\ hLive             = [h \in Holders |-> [b \in Blocks |-> 0]]
///     /\ hPayload          = [h \in Holders |-> [b \in Blocks |-> 0]]
///     /\ hTombs            = [h \in Holders |-> [b \in Blocks |-> NoTomb]]
///     /\ hAppliedInc       = [h \in Holders |-> 1]
///     /\ hAppliedIdx       = [h \in Holders |-> 0]
///     /\ hDelLogStamp      = [h \in Holders |-> [i \in 1..MaxDelPerInc |-> 0]]
///     /\ hPeerDelSeq       = [h \in Holders |-> [q \in Holders |-> DelSeq(1, 0)]]
///     /\ hGcFloor          = [h \in Holders |-> DelSeq(1, 0)]
///     /\ hCollectedGcStamp = [h \in Holders |-> 0]
///     /\ hHasCollected     = [h \in Holders |-> FALSE]
///     /\ authInc           = 1
///     /\ authRingEp        = 1
///     /\ authGcEpoch       = 1
///     /\ authSweepStart    = initGs
///     /\ authWriteView     = Holders
///     /\ authRoots         = Blocks
///     /\ authMarked        = Blocks
///     /\ authDelIdx        = 0
///     /\ authDeleted       = {}
///     /\ envCrashed        = {}
///     /\ envCorruptSent    = FALSE
///     /\ msgs              = {}
/// ```
///
/// ```tla DhtDataPlane:tail
/// \* ============================================================================
/// \* CLIENT ACTIONS (SIDE: client)
/// \* ============================================================================
///
/// \* PARKED: moves onto code in DHT wave 2 (GlobalClient).
/// \* SIDE: client | Refresh cached RingView (D2-N6: explicit IF instead of OR-GUARD)
/// ClientApplyRingView(c) ==
///     /\ \E m \in msgs :
///         /\ m.type \in {"RingView", "PutStaleGcEpoch"}
///         /\ (IF m.type = "RingView" THEN TRUE ELSE m.to = c)
///         /\ (m.ringVer > cRingVer[c] \/ (m.ringVer = cRingVer[c] /\ m.gcStamp > cGcStamp[c]))
///         /\ cRingVer'   = [cRingVer EXCEPT ![c] = m.ringVer]
///         /\ cGcStamp'   = [cGcStamp EXCEPT ![c] = m.gcStamp]
///         /\ cWriteView' = [cWriteView EXCEPT ![c] = m.writeView]
///     /\ UNCHANGED <<cPending, cAcked, cPuts, holderVars, authVars, envVars, msgs>>
///
/// \* PARKED: moves onto code in DHT wave 2 (GlobalClient).
/// \* SIDE: client | Start PutBlock(b) to a target subset of cWriteView (size >= W)
/// ClientStartPut(c, b) ==
///     /\ b \in Blocks
///     /\ cPending[c] = {}
///     /\ cPuts[c] < MaxPuts
///     /\ cPuts' = [cPuts EXCEPT ![c] = @ + 1]
///     /\ \A a \in cAcked[c] : ~(a.b = b /\ a.gcStamp = cGcStamp[c])
///     /\ \E targets \in SUBSET cWriteView[c] :
///         /\ Cardinality(targets) >= W
///         /\ (~PartialPutOnly \/ Cardinality(targets) = W)
///         /\ cPending' = [cPending EXCEPT ![c] =
///                 { [b |-> b, gcStamp |-> cGcStamp[c], acks |-> {}, minEff |-> 999] }]
///         /\ msgs' = msgs \union
///             { [type |-> "PutBlock", from |-> c, to |-> h, ringVer |-> cRingVer[c],
///                gcStamp |-> cGcStamp[c], b |-> b, payload |-> b] : h \in targets }
///     /\ UNCHANGED <<cRingVer, cGcStamp, cWriteView, cAcked, holderVars, authVars, envVars>>
///
/// \* PARKED: moves onto code in DHT wave 2 (GlobalClient).
/// \* SIDE: client | Collect addressed PutAck; on >= W acks record acked & emit RootCommitReq
/// ClientCollectPutAck(c) ==
///     /\ cPending[c] # {}
///     /\ \E p \in cPending[c], m \in msgs :
///         /\ m.type = "PutAck"
///         /\ m.to = c
///         /\ m.b = p.b
///         /\ m.reqGcStamp = p.gcStamp
///         /\ m.from \in cWriteView[c]
///         /\ m.from \notin p.acks
///         /\ LET newAcks == p.acks \union {m.from}
///                newMin  == IF m.effStamp < p.minEff THEN m.effStamp ELSE p.minEff
///            IN
///            IF Cardinality(newAcks) >= W
///            THEN /\ cPending' = [cPending EXCEPT ![c] = {}]
///                 /\ cAcked'   = [cAcked EXCEPT ![c] = @ \union
///                                     { [b |-> p.b, gcStamp |-> newMin, ackers |-> newAcks] }]
///                 /\ msgs'     = msgs \union
///                                     { [type |-> "RootCommitReq", from |-> c, b |-> p.b, putGcStamp |-> newMin] }
///            ELSE /\ cPending' = [cPending EXCEPT ![c] = { [p EXCEPT !.acks = newAcks, !.minEff = newMin] }]
///                 /\ UNCHANGED <<cAcked, msgs>>
///     /\ UNCHANGED <<cRingVer, cGcStamp, cWriteView, cPuts, holderVars, authVars, envVars>>
///
/// \* PARKED: moves onto code in DHT wave 2 (GlobalClient).
/// \* SIDE: client | Abort pending put on PutStaleGcEpoch and refresh cached view
/// ClientAbortOnStale(c) ==
///     /\ cPending[c] # {}
///     /\ \E p \in cPending[c], m \in msgs :
///         /\ m.type = "PutStaleGcEpoch"
///         /\ m.to = c
///         /\ m.b = p.b
///         /\ m.reqGcStamp = p.gcStamp
///         /\ cPending'   = [cPending EXCEPT ![c] = {}]
///         /\ cRingVer'   = [cRingVer EXCEPT ![c] = IF m.ringVer > @ THEN m.ringVer ELSE @]
///         /\ cGcStamp'   = [cGcStamp EXCEPT ![c] = IF m.gcStamp > @ THEN m.gcStamp ELSE @]
///         /\ cWriteView' = [cWriteView EXCEPT ![c] = IF m.ringVer >= cRingVer[c] THEN m.writeView ELSE @]
///     /\ UNCHANGED <<cAcked, cPuts, holderVars, authVars, envVars, msgs>>
///
/// \* ============================================================================
/// \* AUTHORITY ACTIONS (SIDE: authority)
/// \* ============================================================================
///
/// \* PARKED: moves onto code in DHT Wave 1 D5 (the GC authority).
/// \* SIDE: authority | Release live Core KV root for b
/// AuthorityReleaseRoot(b) ==
///     /\ AllowDelete
///     /\ b \in authRoots
///     /\ authRoots' = authRoots \ {b}
///     /\ UNCHANGED <<clientVars, holderVars, authInc, authRingEp, authGcEpoch,
///                    authSweepStart, authWriteView, authMarked, authDelIdx, authDeleted, envVars, msgs>>
///
/// \* PARKED: moves onto code in DHT Wave 1 D5 (the GC authority).
/// \* SIDE: authority | Commit new Core KV root — SOLE guard is putGcStamp >= authSweepStart (D3-N1!)
/// AuthorityAttachRoot(b) ==
///     /\ AllowDelete
///     /\ b \in Blocks
///     /\ b \notin authRoots
///     /\ \E m \in msgs :
///         /\ m.type = "RootCommitReq"
///         /\ m.b = b
///         /\ (MutDropRootCommitGuard \/ m.putGcStamp >= authSweepStart)
///     /\ authRoots' = authRoots \union {b}
///     /\ UNCHANGED <<clientVars, holderVars, authInc, authRingEp, authGcEpoch,
///                    authSweepStart, authWriteView, authMarked, authDelIdx, authDeleted, envVars, msgs>>
///
/// \* PARKED: moves onto code in DHT Wave 1 D5 (the GC authority).
/// \* SIDE: authority | Atomic sweep start: bumps gcEpoch AND captures mark snapshot authMarked (D3-N1!)
/// AuthorityStartSweep ==
///     /\ AllowDelete
///     /\ authGcEpoch < MaxGcEpoch
///     /\ LET nge == authGcEpoch + 1
///            rv  == RingVer(authInc, authRingEp)
///            gs  == GcStamp(authInc, nge)
///        IN
///        /\ authGcEpoch'    = nge
///        /\ authSweepStart' = gs
///        /\ authMarked'     = authRoots
///        /\ msgs' = msgs \union
///             { [type |-> "RingView", ringVer |-> rv, gcStamp |-> gs, writeView |-> authWriteView] }
///     /\ UNCHANGED <<clientVars, holderVars, authInc, authRingEp, authWriteView,
///                    authRoots, authDelIdx, authDeleted, envVars>>
///
/// \* PARKED: moves onto code in DHT Wave 1 D5 (the GC authority).
/// \* SIDE: authority | Commit P8 DeleteEvent for b \notin authMarked at authSweepStart - 1 (D3-N1!)
/// AuthorityCommitDelete(b) ==
///     /\ AllowDelete
///     /\ b \in Blocks
///     /\ (MutDeleteMarked \/ b \notin authMarked)
///     /\ authDelIdx < MaxDelPerInc
///     /\ authSweepStart > GcStamp(authInc, 1)
///     /\ \A d \in authDeleted : ~(d.inc = authInc /\ d.b = b /\ d.gcStamp = authSweepStart - 1)
///     /\ LET idx == authDelIdx + 1
///            ds  == DelSeq(authInc, idx)
///            gs  == authSweepStart - 1
///        IN
///        /\ authDelIdx'  = idx
///        /\ authDeleted' = authDeleted \union
///             { [delSeq |-> ds, inc |-> authInc, idx |-> idx, b |-> b, gcStamp |-> gs, retained |-> TRUE] }
///        /\ msgs' = msgs \union
///             { [type |-> "DeleteEvent", authInc |-> authInc, idx |-> idx,
///                delSeq |-> ds, b |-> b, gcStamp |-> gs] }
///     /\ UNCHANGED <<clientVars, holderVars, authInc, authRingEp, authGcEpoch,
///                    authSweepStart, authWriteView, authRoots, authMarked, envVars>>
///
/// \* PARKED: moves onto code in DHT wave 2 (the ring authority).
/// \* SIDE: authority | Remove crashed holder from authWriteView at ringEp+1 (unblocks gcFloor)
/// AuthorityRemoveCrashedHolder(h) ==
///     /\ AllowCrashRestart
///     /\ authRingEp < 2
///     /\ h \in authWriteView
///     /\ Cardinality(authWriteView \ {h}) >= W
///     /\ \E m \in msgs : m.type = "FailureNotice" /\ m.node = h
///     /\ LET nep == authRingEp + 1
///            nwv == authWriteView \ {h}
///            rv  == RingVer(authInc, nep)
///            gs  == GcStamp(authInc, authGcEpoch)
///        IN
///        /\ authRingEp'    = nep
///        /\ authWriteView' = nwv
///        /\ msgs' = msgs \union
///             { [type |-> "RingView", ringVer |-> rv, gcStamp |-> gs, writeView |-> nwv] }
///     /\ UNCHANGED <<clientVars, holderVars, authInc, authGcEpoch, authSweepStart,
///                    authRoots, authMarked, authDelIdx, authDeleted, envVars>>
///
/// \* PARKED: moves onto code in DHT Wave 1 D5 (the GC authority).
/// \* SIDE: authority | Whole-cluster restore bumps authInc 1 -> 2, optionally truncates post-backup deletes, and emits IncarnationClose (D4-N1!)
/// AuthorityRestoreIncarnation ==
///     /\ AllowRestoreInc
///     /\ authInc = 1
///     /\ \E lastIdx \in 0..authDelIdx :
///         LET ninc == 2
///             rv   == RingVer(ninc, 1)
///             gs   == GcStamp(ninc, 1)
///             nextDel == { IF d.inc = authInc /\ d.idx > lastIdx
///                          THEN [d EXCEPT !.retained = FALSE]
///                          ELSE d : d \in authDeleted }
///         IN
///         /\ authInc'        = ninc
///         /\ authRingEp'     = 1
///         /\ authGcEpoch'    = 1
///         /\ authSweepStart' = gs
///         /\ authMarked'     = authRoots
///         /\ authDelIdx'     = 0
///         /\ authDeleted'    = nextDel
///         /\ msgs' = msgs \union
///              { [type |-> "RingView", ringVer |-> rv, gcStamp |-> gs, writeView |-> authWriteView],
///                [type |-> "IncarnationClose", prevInc |-> authInc, lastIdx |-> lastIdx, nextInc |-> ninc] }
///     /\ UNCHANGED <<clientVars, holderVars, authWriteView, authRoots, envVars>>
/// \* ============================================================================
/// \* ENVIRONMENT ACTIONS (SIDE: env)
/// \* ============================================================================
///
/// \* PARKED: environment; stays in the skeleton.
/// \* SIDE: env | Environment injects crash + failure notice (at most W - 1 crashes)
/// EnvTriggerCrash(h) ==
///     /\ AllowCrashRestart
///     /\ h \in Holders
///     /\ h \notin envCrashed
///     /\ Cardinality(envCrashed) + 1 < W
///     /\ envCrashed' = envCrashed \union {h}
///     /\ msgs' = msgs \union { [type |-> "CrashTrigger", to |-> h],
///                              [type |-> "FailureNotice", node |-> h] }
///     /\ UNCHANGED <<clientVars, holderVars, authVars, envCorruptSent>>
///
/// \* PARKED: environment; stays in the skeleton.
/// \* SIDE: env | Inject corrupt PutBlock (payload = 0 # b)
/// EnvInjectCorruptPut ==
///     /\ AllowCorruptInject
///     /\ ~envCorruptSent
///     /\ envCorruptSent' = TRUE
///     /\ msgs' = msgs \union
///         { [type |-> "PutBlock", from |-> 1, to |-> h, ringVer |-> RingVer(1, 1),
///            gcStamp |-> GcStamp(1, 1), b |-> 1, payload |-> 0] : h \in Holders }
///     /\ UNCHANGED <<clientVars, holderVars, authVars, envCrashed>>
///
/// \* ============================================================================
/// \* Next-State Relation & Fairness
/// \* ============================================================================
/// Next ==
///     \/ \E c \in Clients :
///         \/ ClientApplyRingView(c)
///         \/ \E b \in Blocks : ClientStartPut(c, b)
///         \/ ClientCollectPutAck(c)
///         \/ ClientAbortOnStale(c)
///     \/ \E b \in Blocks : AuthorityReleaseRoot(b)
///     \/ \E b \in Blocks : AuthorityAttachRoot(b)
///     \/ AuthorityStartSweep
///     \/ \E b \in Blocks : AuthorityCommitDelete(b)
///     \/ \E h \in Holders : AuthorityRemoveCrashedHolder(h)
///     \/ AuthorityRestoreIncarnation
///     \/ \E h \in Holders :
///         \/ HolderApplyRingView(h)
///         \/ HolderApplyIncarnationClose(h)
///         \/ HolderReceivePut(h)
///         \/ HolderApplyDelete(h)
///         \/ HolderSendDigest(h)
///         \/ HolderApplyRepair(h)
///         \/ HolderCollectTombstones(h)
///         \/ HolderCrash(h)
///         \/ HolderRestart(h)
///     \/ \E h \in Holders : EnvTriggerCrash(h)
///     \/ EnvInjectCorruptPut
///
/// Spec == Init /\ [][Next]_vars
///
/// FairSpec ==
///     /\ Spec
///     /\ WF_vars(AuthorityStartSweep)
///     /\ \A c \in Clients :
///         /\ WF_vars(ClientApplyRingView(c))
///         /\ WF_vars(ClientCollectPutAck(c))
///         /\ WF_vars(ClientAbortOnStale(c))
///     /\ \A h \in Holders :
///         /\ WF_vars(HolderApplyRingView(h))
///         /\ WF_vars(HolderApplyIncarnationClose(h))
///         /\ WF_vars(HolderReceivePut(h))
///         /\ WF_vars(HolderApplyDelete(h))
///         /\ WF_vars(HolderSendDigest(h))
///         /\ WF_vars(HolderApplyRepair(h))
///         /\ WF_vars(HolderCollectTombstones(h))
///
/// \* ============================================================================
/// \* Non-Vacuous Harm Invariants (ZERO mutant flags read!)
/// \* ============================================================================
///
/// \* R9 (Obl 1 / D6-01): hUp antecedent removed — a down holder keeps LocalDiskTier blocks (unavailable, not lost).
/// NoAckedWriteLost ==
///     \A c \in Clients :
///         \A a \in cAcked[c] :
///             LET deletedAtOrAfter == \E d \in authDeleted : d.b = a.b /\ d.gcStamp >= a.gcStamp IN
///             (a.b \in authRoots \/ ~deletedAtOrAfter)
///                 => \E h \in Holders : hLive[h][a.b] > 0
///
/// DeleteOnlyUnreferenced ==
///     \A d \in authDeleted :
///         d.b \in authRoots =>
///             \E c \in Clients : \E a \in cAcked[c] : a.b = d.b /\ a.gcStamp > d.gcStamp
///
/// \* D3-N2 / D4-N1: Universal lexicographic applied prefix across ALL incarnations for retained deletes!
/// NoResurrection ==
///     \A d \in authDeleted, h \in Holders :
///         (d.retained /\ DelSeq(hAppliedInc[h], hAppliedIdx[h]) >= d.delSeq) =>
///             (hLive[h][d.b] = 0 \/ hLive[h][d.b] > d.gcStamp)
///
/// ContentIntegrity ==
///     \A h \in Holders, b \in Blocks :
///         hLive[h][b] > 0 => hPayload[h][b] = b
///
/// \* ============================================================================
/// \* Non-Vacuous Liveness Properties & Reachability Probes
/// \* ============================================================================
///
/// RepairRestoresRF ==
///     \A c \in Clients, b \in Blocks :
///         (\E a \in cAcked[c] : a.b = b) ~>
///             (\A h \in Holders : hLive[h][b] > 0)
///
/// CollectionEventuallyReclaims ==
///     (authDelIdx >= 1) ~> (\A h \in Holders : hHasCollected[h] /\ hGcFloor[h] >= DelSeq(1, 1))
///
/// \* D4-N1: Even after a lossy restore truncating inc=1 deletes, collection completes in inc=2 (stalls under MutStrictEqIncClose!)
/// CollectionAfterRestore ==
///     (authInc = 2 /\ authDelIdx >= 1) ~>
///         (\A h \in Holders : hHasCollected[h] /\ hGcFloor[h] >= DelSeq(2, 1))
///
/// ProbeNeverAcked ==
///     \A c \in Clients : cAcked[c] = {}
///
/// ProbeNeverCollected ==
///     \A h \in Holders : ~hHasCollected[h]
///
/// ProbeNeverCollectedAfterRestore ==
///     \A h \in Holders : ~(hHasCollected[h] /\ hGcFloor[h] >= DelSeq(2, 1))
///
/// ProbeNeverRepairedAllRF ==
///     \A b \in Blocks : ~(\A h \in Holders : hLive[h][b] > 0)
///
/// \* R9 convergence: reach probes proving each code_* scenario is reached (red = reached)
/// ProbeNeverLossyRestore ==
///     \A d \in authDeleted : d.retained
///
/// ProbeNeverSecondDelete ==
///     authDelIdx < 2
///
/// \* R9 convergence (code_deep_inc): a restore truncated incarnation 1 partially (delete 1 retained, a later one not),
/// \* and a holder that had applied the truncated delete crossed IncarnationClose (hAppliedIdx > lastIdx, the D4-N1 ">=" case).
/// ProbeNeverPartialTruncation ==
///     ~(\E d1, d2 \in authDeleted, h \in Holders :
///         /\ d1.inc = 1 /\ d2.inc = 1 /\ d1.retained /\ ~d2.retained
///         /\ hAppliedInc[h] = 2 /\ hTombs[h][d2.b].delSeq = d2.delSeq)
///
/// ProbeNeverViewRemoval ==
///     authWriteView = Holders
///
/// ProbeNeverCollectedWithReducedView ==
///     ~(authWriteView # Holders /\ \E h \in Holders : hHasCollected[h])
///
/// ProbeNeverCrashedAcrossRestore ==
///     ~(authInc = 2 /\ \E h \in Holders : ~hUp[h])
/// ```
///
/// ```tlacfg DhtDataPlane:bad_delete_marked
/// \* base: code_gc_roots
/// \* expect: RED DeleteOnlyUnreferenced
/// \* mutant: MutDeleteMarked=TRUE (the only difference from the base)
/// SPECIFICATION Spec
/// CONSTANTS
///     Clients = {1, 2}
///     Holders = {h1, h2, h3}
///     Blocks = {1}
///     W = 2
///     MaxDelPerInc = 1
///     MaxGcEpoch = 2
///     AllowDelete = TRUE
///     AllowCrashRestart = FALSE
///     AllowRestoreInc = FALSE
///     AllowCorruptInject = TRUE
///     PartialPutOnly = TRUE
///     MaxPuts = 1
///     DigestSlots = 0
///     MutDropRootCommitGuard = FALSE
///     MutSkipAlreadyPresentBump = FALSE
///     MutDropHashCheck = FALSE
///     MutSkipIncClose = FALSE
///     MutStrictEqIncClose = FALSE
///     MutDeleteMarked = TRUE
///     MutSkipRepair = FALSE
///     MutSkipCollect = FALSE
///     MutDropGcFloorCheck = FALSE
/// SYMMETRY HolderSym
/// INVARIANTS
///     DeleteOnlyUnreferenced
/// ```
///
/// ```tlacfg DhtDataPlane:bad_eq_inc_close
/// \* base: live_restore_collect
/// \* expect: RED CollectionAfterRestore
/// \* mutant: MutStrictEqIncClose=TRUE (the only difference from the base)
/// SPECIFICATION FairSpec
/// CONSTANTS
///     Clients = {1}
///     Holders = {h1, h2}
///     Blocks = {1}
///     W = 2
///     MaxDelPerInc = 1
///     MaxGcEpoch = 2
///     AllowDelete = TRUE
///     AllowCrashRestart = FALSE
///     AllowRestoreInc = TRUE
///     AllowCorruptInject = FALSE
///     PartialPutOnly = FALSE
///     MaxPuts = 0
///     DigestSlots = 1
///     MutDropRootCommitGuard = FALSE
///     MutSkipAlreadyPresentBump = FALSE
///     MutDropHashCheck = FALSE
///     MutSkipIncClose = FALSE
///     MutStrictEqIncClose = TRUE
///     MutDeleteMarked = FALSE
///     MutSkipRepair = FALSE
///     MutSkipCollect = FALSE
///     MutDropGcFloorCheck = FALSE
/// PROPERTIES
///     CollectionAfterRestore
/// ```
///
/// ```tlacfg DhtDataPlane:bad_no_already_present_bump
/// \* base: code_gc_roots
/// \* expect: RED NoAckedWriteLost
/// \* mutant: MutSkipAlreadyPresentBump=TRUE (the only difference from the base)
/// SPECIFICATION Spec
/// CONSTANTS
///     Clients = {1, 2}
///     Holders = {h1, h2, h3}
///     Blocks = {1}
///     W = 2
///     MaxDelPerInc = 1
///     MaxGcEpoch = 2
///     AllowDelete = TRUE
///     AllowCrashRestart = FALSE
///     AllowRestoreInc = FALSE
///     AllowCorruptInject = TRUE
///     PartialPutOnly = TRUE
///     MaxPuts = 1
///     DigestSlots = 0
///     MutDropRootCommitGuard = FALSE
///     MutSkipAlreadyPresentBump = TRUE
///     MutDropHashCheck = FALSE
///     MutSkipIncClose = FALSE
///     MutStrictEqIncClose = FALSE
///     MutDeleteMarked = FALSE
///     MutSkipRepair = FALSE
///     MutSkipCollect = FALSE
///     MutDropGcFloorCheck = FALSE
/// SYMMETRY HolderSym
/// INVARIANTS
///     NoAckedWriteLost
/// ```
///
/// ```tlacfg DhtDataPlane:bad_no_gcfloor_check
/// \* base: code_stale_digest
/// \* expect: RED NoResurrection
/// \* mutant: MutDropGcFloorCheck=TRUE (the only difference from the base)
/// SPECIFICATION Spec
/// CONSTANTS
///     Clients = {1}
///     Holders = {h1, h2}
///     Blocks = {1}
///     W = 2
///     MaxDelPerInc = 1
///     MaxGcEpoch = 2
///     AllowDelete = TRUE
///     AllowCrashRestart = FALSE
///     AllowRestoreInc = FALSE
///     AllowCorruptInject = FALSE
///     PartialPutOnly = FALSE
///     MaxPuts = 2
///     DigestSlots = 2
///     MutDropRootCommitGuard = FALSE
///     MutSkipAlreadyPresentBump = FALSE
///     MutDropHashCheck = FALSE
///     MutSkipIncClose = FALSE
///     MutStrictEqIncClose = FALSE
///     MutDeleteMarked = FALSE
///     MutSkipRepair = FALSE
///     MutSkipCollect = FALSE
///     MutDropGcFloorCheck = TRUE
/// SYMMETRY HolderSym
/// INVARIANTS
///     NoResurrection
/// ```
///
/// ```tlacfg DhtDataPlane:bad_no_hash_check
/// \* base: code_gc_roots
/// \* expect: RED ContentIntegrity
/// \* mutant: MutDropHashCheck=TRUE (the only difference from the base)
/// SPECIFICATION Spec
/// CONSTANTS
///     Clients = {1, 2}
///     Holders = {h1, h2, h3}
///     Blocks = {1}
///     W = 2
///     MaxDelPerInc = 1
///     MaxGcEpoch = 2
///     AllowDelete = TRUE
///     AllowCrashRestart = FALSE
///     AllowRestoreInc = FALSE
///     AllowCorruptInject = TRUE
///     PartialPutOnly = TRUE
///     MaxPuts = 1
///     DigestSlots = 0
///     MutDropRootCommitGuard = FALSE
///     MutSkipAlreadyPresentBump = FALSE
///     MutDropHashCheck = TRUE
///     MutSkipIncClose = FALSE
///     MutStrictEqIncClose = FALSE
///     MutDeleteMarked = FALSE
///     MutSkipRepair = FALSE
///     MutSkipCollect = FALSE
///     MutDropGcFloorCheck = FALSE
/// SYMMETRY HolderSym
/// INVARIANTS
///     ContentIntegrity
/// ```
///
/// ```tlacfg DhtDataPlane:bad_skip_collect
/// \* base: live_collect
/// \* expect: RED CollectionEventuallyReclaims
/// \* mutant: MutSkipCollect=TRUE (the only difference from the base)
/// SPECIFICATION FairSpec
/// CONSTANTS
///     Clients = {1}
///     Holders = {h1, h2, h3}
///     Blocks = {1}
///     W = 2
///     MaxDelPerInc = 1
///     MaxGcEpoch = 2
///     AllowDelete = TRUE
///     AllowCrashRestart = FALSE
///     AllowRestoreInc = FALSE
///     AllowCorruptInject = FALSE
///     PartialPutOnly = TRUE
///     MaxPuts = 0
///     DigestSlots = 1
///     MutDropRootCommitGuard = FALSE
///     MutSkipAlreadyPresentBump = FALSE
///     MutDropHashCheck = FALSE
///     MutSkipIncClose = FALSE
///     MutStrictEqIncClose = FALSE
///     MutDeleteMarked = FALSE
///     MutSkipRepair = FALSE
///     MutSkipCollect = TRUE
///     MutDropGcFloorCheck = FALSE
/// PROPERTIES
///     CollectionEventuallyReclaims
/// ```
///
/// ```tlacfg DhtDataPlane:bad_skip_inc_close
/// \* base: code_incarnation
/// \* expect: RED NoResurrection
/// \* mutant: MutSkipIncClose=TRUE (the only difference from the base)
/// SPECIFICATION Spec
/// CONSTANTS
///     Clients = {1}
///     Holders = {h1, h2}
///     Blocks = {1}
///     W = 2
///     MaxDelPerInc = 1
///     MaxGcEpoch = 2
///     AllowDelete = TRUE
///     AllowCrashRestart = FALSE
///     AllowRestoreInc = TRUE
///     AllowCorruptInject = FALSE
///     PartialPutOnly = FALSE
///     MaxPuts = 2
///     DigestSlots = 0
///     MutDropRootCommitGuard = FALSE
///     MutSkipAlreadyPresentBump = FALSE
///     MutDropHashCheck = FALSE
///     MutSkipIncClose = TRUE
///     MutStrictEqIncClose = FALSE
///     MutDeleteMarked = FALSE
///     MutSkipRepair = FALSE
///     MutSkipCollect = FALSE
///     MutDropGcFloorCheck = FALSE
/// SYMMETRY HolderSym
/// INVARIANTS
///     NoResurrection
/// ```
///
/// ```tlacfg DhtDataPlane:bad_skip_repair
/// \* base: live_repair
/// \* expect: RED RepairRestoresRF
/// \* mutant: MutSkipRepair=TRUE (the only difference from the base)
/// SPECIFICATION FairSpec
/// CONSTANTS
///     Clients = {1}
///     Holders = {h1, h2, h3}
///     Blocks = {1}
///     W = 2
///     MaxDelPerInc = 1
///     MaxGcEpoch = 2
///     AllowDelete = FALSE
///     AllowCrashRestart = FALSE
///     AllowRestoreInc = FALSE
///     AllowCorruptInject = FALSE
///     PartialPutOnly = TRUE
///     MaxPuts = 1
///     DigestSlots = 1
///     MutDropRootCommitGuard = FALSE
///     MutSkipAlreadyPresentBump = FALSE
///     MutDropHashCheck = FALSE
///     MutSkipIncClose = FALSE
///     MutStrictEqIncClose = FALSE
///     MutDeleteMarked = FALSE
///     MutSkipRepair = TRUE
///     MutSkipCollect = FALSE
///     MutDropGcFloorCheck = FALSE
/// PROPERTIES
///     RepairRestoresRF
/// ```
///
/// ```tlacfg DhtDataPlane:bad_stale_root_commit
/// \* base: code_gc_roots
/// \* expect: RED NoAckedWriteLost
/// \* mutant: MutDropRootCommitGuard=TRUE (the only difference from the base)
/// SPECIFICATION Spec
/// CONSTANTS
///     Clients = {1, 2}
///     Holders = {h1, h2, h3}
///     Blocks = {1}
///     W = 2
///     MaxDelPerInc = 1
///     MaxGcEpoch = 2
///     AllowDelete = TRUE
///     AllowCrashRestart = FALSE
///     AllowRestoreInc = FALSE
///     AllowCorruptInject = TRUE
///     PartialPutOnly = TRUE
///     MaxPuts = 1
///     DigestSlots = 0
///     MutDropRootCommitGuard = TRUE
///     MutSkipAlreadyPresentBump = FALSE
///     MutDropHashCheck = FALSE
///     MutSkipIncClose = FALSE
///     MutStrictEqIncClose = FALSE
///     MutDeleteMarked = FALSE
///     MutSkipRepair = FALSE
///     MutSkipCollect = FALSE
///     MutDropGcFloorCheck = FALSE
/// SYMMETRY HolderSym
/// INVARIANTS
///     NoAckedWriteLost
/// ```
///
/// ```tlacfg DhtDataPlane:code_crash_collect
/// \* base: -
/// \* expect: PASS
/// \* scenario: removing a crashed holder from the write view unblocks tombstone collection (RF=3, no puts)
/// SPECIFICATION Spec
/// CONSTANTS
///     Clients = {1}
///     Holders = {h1, h2, h3}
///     Blocks = {1}
///     W = 2
///     MaxDelPerInc = 1
///     MaxGcEpoch = 2
///     AllowDelete = TRUE
///     AllowCrashRestart = TRUE
///     AllowRestoreInc = FALSE
///     AllowCorruptInject = FALSE
///     PartialPutOnly = TRUE
///     MaxPuts = 0
///     DigestSlots = 1
///     MutDropRootCommitGuard = FALSE
///     MutSkipAlreadyPresentBump = FALSE
///     MutDropHashCheck = FALSE
///     MutSkipIncClose = FALSE
///     MutStrictEqIncClose = FALSE
///     MutDeleteMarked = FALSE
///     MutSkipRepair = FALSE
///     MutSkipCollect = FALSE
///     MutDropGcFloorCheck = FALSE
/// SYMMETRY HolderSym
/// INVARIANTS
///     NoAckedWriteLost
///     DeleteOnlyUnreferenced
///     NoResurrection
///     ContentIntegrity
/// ```
///
/// ```tlacfg DhtDataPlane:code_crash_restore
/// \* base: -
/// \* expect: PASS
/// \* scenario: holder crash combined with incarnation restore (obligation 8), RF=W=2; no digest gossip
/// SPECIFICATION Spec
/// CONSTANTS
///     Clients = {1}
///     Holders = {h1, h2}
///     Blocks = {1}
///     W = 2
///     MaxDelPerInc = 1
///     MaxGcEpoch = 2
///     AllowDelete = TRUE
///     AllowCrashRestart = TRUE
///     AllowRestoreInc = TRUE
///     AllowCorruptInject = FALSE
///     PartialPutOnly = FALSE
///     MaxPuts = 1
///     DigestSlots = 0
///     MutDropRootCommitGuard = FALSE
///     MutSkipAlreadyPresentBump = FALSE
///     MutDropHashCheck = FALSE
///     MutSkipIncClose = FALSE
///     MutStrictEqIncClose = FALSE
///     MutDeleteMarked = FALSE
///     MutSkipRepair = FALSE
///     MutSkipCollect = FALSE
///     MutDropGcFloorCheck = FALSE
/// SYMMETRY HolderSym
/// INVARIANTS
///     NoAckedWriteLost
///     DeleteOnlyUnreferenced
///     NoResurrection
///     ContentIntegrity
/// ```
///
/// ```tlacfg DhtDataPlane:code_crash_view
/// \* base: -
/// \* expect: PASS
/// \* scenario: holder crash/restart and removal from the write view on RF=3, W=2; no digest gossip
/// SPECIFICATION Spec
/// CONSTANTS
///     Clients = {1}
///     Holders = {h1, h2, h3}
///     Blocks = {1}
///     W = 2
///     MaxDelPerInc = 1
///     MaxGcEpoch = 2
///     AllowDelete = TRUE
///     AllowCrashRestart = TRUE
///     AllowRestoreInc = FALSE
///     AllowCorruptInject = FALSE
///     PartialPutOnly = TRUE
///     MaxPuts = 1
///     DigestSlots = 0
///     MutDropRootCommitGuard = FALSE
///     MutSkipAlreadyPresentBump = FALSE
///     MutDropHashCheck = FALSE
///     MutSkipIncClose = FALSE
///     MutStrictEqIncClose = FALSE
///     MutDeleteMarked = FALSE
///     MutSkipRepair = FALSE
///     MutSkipCollect = FALSE
///     MutDropGcFloorCheck = FALSE
/// SYMMETRY HolderSym
/// INVARIANTS
///     NoAckedWriteLost
///     DeleteOnlyUnreferenced
///     NoResurrection
///     ContentIntegrity
/// ```
///
/// ```tlacfg DhtDataPlane:code_deep_inc
/// \* base: -
/// \* expect: PASS
/// \* scenario: two deletes per incarnation, two sweeps, partial truncation (1 of 2) on restore crossed by a holder that applied the truncated delete, re-put; one holder (RF=W=1: with DigestSlots=0 holders never read each other); no digest gossip
/// SPECIFICATION Spec
/// CONSTANTS
///     Clients = {1}
///     Holders = {h1}
///     Blocks = {1}
///     W = 1
///     MaxDelPerInc = 2
///     MaxGcEpoch = 3
///     AllowDelete = TRUE
///     AllowCrashRestart = FALSE
///     AllowRestoreInc = TRUE
///     AllowCorruptInject = FALSE
///     PartialPutOnly = FALSE
///     MaxPuts = 2
///     DigestSlots = 0
///     MutDropRootCommitGuard = FALSE
///     MutSkipAlreadyPresentBump = FALSE
///     MutDropHashCheck = FALSE
///     MutSkipIncClose = FALSE
///     MutStrictEqIncClose = FALSE
///     MutDeleteMarked = FALSE
///     MutSkipRepair = FALSE
///     MutSkipCollect = FALSE
///     MutDropGcFloorCheck = FALSE
/// SYMMETRY HolderSym
/// INVARIANTS
///     NoAckedWriteLost
///     DeleteOnlyUnreferenced
///     NoResurrection
///     ContentIntegrity
/// ```
///
/// ```tlacfg DhtDataPlane:code_gc_roots
/// \* base: -
/// \* expect: PASS
/// \* scenario: two clients race one block against one sweep and delete on RF=3, W=2; corrupt put injected; no digest gossip
/// SPECIFICATION Spec
/// CONSTANTS
///     Clients = {1, 2}
///     Holders = {h1, h2, h3}
///     Blocks = {1}
///     W = 2
///     MaxDelPerInc = 1
///     MaxGcEpoch = 2
///     AllowDelete = TRUE
///     AllowCrashRestart = FALSE
///     AllowRestoreInc = FALSE
///     AllowCorruptInject = TRUE
///     PartialPutOnly = TRUE
///     MaxPuts = 1
///     DigestSlots = 0
///     MutDropRootCommitGuard = FALSE
///     MutSkipAlreadyPresentBump = FALSE
///     MutDropHashCheck = FALSE
///     MutSkipIncClose = FALSE
///     MutStrictEqIncClose = FALSE
///     MutDeleteMarked = FALSE
///     MutSkipRepair = FALSE
///     MutSkipCollect = FALSE
///     MutDropGcFloorCheck = FALSE
/// SYMMETRY HolderSym
/// INVARIANTS
///     NoAckedWriteLost
///     DeleteOnlyUnreferenced
///     NoResurrection
///     ContentIntegrity
/// ```
///
/// ```tlacfg DhtDataPlane:code_inc_blocks
/// \* base: -
/// \* expect: PASS
/// \* scenario: lossless and lossy restore across IncarnationClose with two blocks on RF=W=2; no digest gossip
/// SPECIFICATION Spec
/// CONSTANTS
///     Clients = {1}
///     Holders = {h1, h2}
///     Blocks = {1, 2}
///     W = 2
///     MaxDelPerInc = 1
///     MaxGcEpoch = 2
///     AllowDelete = TRUE
///     AllowCrashRestart = FALSE
///     AllowRestoreInc = TRUE
///     AllowCorruptInject = FALSE
///     PartialPutOnly = FALSE
///     MaxPuts = 1
///     DigestSlots = 0
///     MutDropRootCommitGuard = FALSE
///     MutSkipAlreadyPresentBump = FALSE
///     MutDropHashCheck = FALSE
///     MutSkipIncClose = FALSE
///     MutStrictEqIncClose = FALSE
///     MutDeleteMarked = FALSE
///     MutSkipRepair = FALSE
///     MutSkipCollect = FALSE
///     MutDropGcFloorCheck = FALSE
/// SYMMETRY HolderSym
/// INVARIANTS
///     NoAckedWriteLost
///     DeleteOnlyUnreferenced
///     NoResurrection
///     ContentIntegrity
/// ```
///
/// ```tlacfg DhtDataPlane:code_incarnation
/// \* base: -
/// \* expect: PASS
/// \* scenario: lossless and lossy restore across IncarnationClose on RF=W=2, two puts (re-put after delete or restore); no digest gossip
/// SPECIFICATION Spec
/// CONSTANTS
///     Clients = {1}
///     Holders = {h1, h2}
///     Blocks = {1}
///     W = 2
///     MaxDelPerInc = 1
///     MaxGcEpoch = 2
///     AllowDelete = TRUE
///     AllowCrashRestart = FALSE
///     AllowRestoreInc = TRUE
///     AllowCorruptInject = FALSE
///     PartialPutOnly = FALSE
///     MaxPuts = 2
///     DigestSlots = 0
///     MutDropRootCommitGuard = FALSE
///     MutSkipAlreadyPresentBump = FALSE
///     MutDropHashCheck = FALSE
///     MutSkipIncClose = FALSE
///     MutStrictEqIncClose = FALSE
///     MutDeleteMarked = FALSE
///     MutSkipRepair = FALSE
///     MutSkipCollect = FALSE
///     MutDropGcFloorCheck = FALSE
/// SYMMETRY HolderSym
/// INVARIANTS
///     NoAckedWriteLost
///     DeleteOnlyUnreferenced
///     NoResurrection
///     ContentIntegrity
/// ```
///
/// ```tlacfg DhtDataPlane:code_repair_gc
/// \* base: -
/// \* expect: PASS
/// \* scenario: digest repair of a partial put against sweep, delete and tombstone collection on RF=3, W=2
/// SPECIFICATION Spec
/// CONSTANTS
///     Clients = {1}
///     Holders = {h1, h2, h3}
///     Blocks = {1}
///     W = 2
///     MaxDelPerInc = 1
///     MaxGcEpoch = 2
///     AllowDelete = TRUE
///     AllowCrashRestart = FALSE
///     AllowRestoreInc = FALSE
///     AllowCorruptInject = FALSE
///     PartialPutOnly = TRUE
///     MaxPuts = 1
///     DigestSlots = 1
///     MutDropRootCommitGuard = FALSE
///     MutSkipAlreadyPresentBump = FALSE
///     MutDropHashCheck = FALSE
///     MutSkipIncClose = FALSE
///     MutStrictEqIncClose = FALSE
///     MutDeleteMarked = FALSE
///     MutSkipRepair = FALSE
///     MutSkipCollect = FALSE
///     MutDropGcFloorCheck = FALSE
/// SYMMETRY HolderSym
/// INVARIANTS
///     NoAckedWriteLost
///     DeleteOnlyUnreferenced
///     NoResurrection
///     ContentIntegrity
/// ```
///
/// ```tlacfg DhtDataPlane:code_stale_digest
/// \* base: -
/// \* expect: PASS
/// \* scenario: a stale and a fresh digest of one sender coexist (DigestSlots=2, RF=W=2): collect, then stale digest; re-put
/// SPECIFICATION Spec
/// CONSTANTS
///     Clients = {1}
///     Holders = {h1, h2}
///     Blocks = {1}
///     W = 2
///     MaxDelPerInc = 1
///     MaxGcEpoch = 2
///     AllowDelete = TRUE
///     AllowCrashRestart = FALSE
///     AllowRestoreInc = FALSE
///     AllowCorruptInject = FALSE
///     PartialPutOnly = FALSE
///     MaxPuts = 2
///     DigestSlots = 2
///     MutDropRootCommitGuard = FALSE
///     MutSkipAlreadyPresentBump = FALSE
///     MutDropHashCheck = FALSE
///     MutSkipIncClose = FALSE
///     MutStrictEqIncClose = FALSE
///     MutDeleteMarked = FALSE
///     MutSkipRepair = FALSE
///     MutSkipCollect = FALSE
///     MutDropGcFloorCheck = FALSE
/// SYMMETRY HolderSym
/// INVARIANTS
///     NoAckedWriteLost
///     DeleteOnlyUnreferenced
///     NoResurrection
///     ContentIntegrity
/// ```
///
/// ```tlacfg DhtDataPlane:live_collect
/// \* base: -
/// \* expect: PASS
/// \* scenario: committed delete collected by every holder (RF=3, no puts)
/// SPECIFICATION FairSpec
/// CONSTANTS
///     Clients = {1}
///     Holders = {h1, h2, h3}
///     Blocks = {1}
///     W = 2
///     MaxDelPerInc = 1
///     MaxGcEpoch = 2
///     AllowDelete = TRUE
///     AllowCrashRestart = FALSE
///     AllowRestoreInc = FALSE
///     AllowCorruptInject = FALSE
///     PartialPutOnly = TRUE
///     MaxPuts = 0
///     DigestSlots = 1
///     MutDropRootCommitGuard = FALSE
///     MutSkipAlreadyPresentBump = FALSE
///     MutDropHashCheck = FALSE
///     MutSkipIncClose = FALSE
///     MutStrictEqIncClose = FALSE
///     MutDeleteMarked = FALSE
///     MutSkipRepair = FALSE
///     MutSkipCollect = FALSE
///     MutDropGcFloorCheck = FALSE
/// PROPERTIES
///     CollectionEventuallyReclaims
/// ```
///
/// ```tlacfg DhtDataPlane:live_repair
/// \* base: -
/// \* expect: PASS
/// \* scenario: partial put repaired to all RF holders
/// SPECIFICATION FairSpec
/// CONSTANTS
///     Clients = {1}
///     Holders = {h1, h2, h3}
///     Blocks = {1}
///     W = 2
///     MaxDelPerInc = 1
///     MaxGcEpoch = 2
///     AllowDelete = FALSE
///     AllowCrashRestart = FALSE
///     AllowRestoreInc = FALSE
///     AllowCorruptInject = FALSE
///     PartialPutOnly = TRUE
///     MaxPuts = 1
///     DigestSlots = 1
///     MutDropRootCommitGuard = FALSE
///     MutSkipAlreadyPresentBump = FALSE
///     MutDropHashCheck = FALSE
///     MutSkipIncClose = FALSE
///     MutStrictEqIncClose = FALSE
///     MutDeleteMarked = FALSE
///     MutSkipRepair = FALSE
///     MutSkipCollect = FALSE
///     MutDropGcFloorCheck = FALSE
/// PROPERTIES
///     RepairRestoresRF
/// ```
///
/// ```tlacfg DhtDataPlane:live_restore_collect
/// \* base: -
/// \* expect: PASS
/// \* scenario: collection completes in incarnation 2 after a lossless or lossy restore (RF=W=2, no puts)
/// SPECIFICATION FairSpec
/// CONSTANTS
///     Clients = {1}
///     Holders = {h1, h2}
///     Blocks = {1}
///     W = 2
///     MaxDelPerInc = 1
///     MaxGcEpoch = 2
///     AllowDelete = TRUE
///     AllowCrashRestart = FALSE
///     AllowRestoreInc = TRUE
///     AllowCorruptInject = FALSE
///     PartialPutOnly = FALSE
///     MaxPuts = 0
///     DigestSlots = 1
///     MutDropRootCommitGuard = FALSE
///     MutSkipAlreadyPresentBump = FALSE
///     MutDropHashCheck = FALSE
///     MutSkipIncClose = FALSE
///     MutStrictEqIncClose = FALSE
///     MutDeleteMarked = FALSE
///     MutSkipRepair = FALSE
///     MutSkipCollect = FALSE
///     MutDropGcFloorCheck = FALSE
/// PROPERTIES
///     CollectionAfterRestore
/// ```
///
/// ```tlacfg DhtDataPlane:reach_acked
/// \* base: code_gc_roots
/// \* expect: RED ProbeNeverAcked
/// \* reach probe: red proves the base cfg reaches the scenario
/// SPECIFICATION Spec
/// CONSTANTS
///     Clients = {1, 2}
///     Holders = {h1, h2, h3}
///     Blocks = {1}
///     W = 2
///     MaxDelPerInc = 1
///     MaxGcEpoch = 2
///     AllowDelete = TRUE
///     AllowCrashRestart = FALSE
///     AllowRestoreInc = FALSE
///     AllowCorruptInject = TRUE
///     PartialPutOnly = TRUE
///     MaxPuts = 1
///     DigestSlots = 0
///     MutDropRootCommitGuard = FALSE
///     MutSkipAlreadyPresentBump = FALSE
///     MutDropHashCheck = FALSE
///     MutSkipIncClose = FALSE
///     MutStrictEqIncClose = FALSE
///     MutDeleteMarked = FALSE
///     MutSkipRepair = FALSE
///     MutSkipCollect = FALSE
///     MutDropGcFloorCheck = FALSE
/// SYMMETRY HolderSym
/// INVARIANTS
///     ProbeNeverAcked
/// ```
///
/// ```tlacfg DhtDataPlane:reach_collect
/// \* base: live_collect
/// \* expect: RED ProbeNeverCollected
/// \* reach probe: red proves the base cfg reaches the scenario
/// SPECIFICATION Spec
/// CONSTANTS
///     Clients = {1}
///     Holders = {h1, h2, h3}
///     Blocks = {1}
///     W = 2
///     MaxDelPerInc = 1
///     MaxGcEpoch = 2
///     AllowDelete = TRUE
///     AllowCrashRestart = FALSE
///     AllowRestoreInc = FALSE
///     AllowCorruptInject = FALSE
///     PartialPutOnly = TRUE
///     MaxPuts = 0
///     DigestSlots = 1
///     MutDropRootCommitGuard = FALSE
///     MutSkipAlreadyPresentBump = FALSE
///     MutDropHashCheck = FALSE
///     MutSkipIncClose = FALSE
///     MutStrictEqIncClose = FALSE
///     MutDeleteMarked = FALSE
///     MutSkipRepair = FALSE
///     MutSkipCollect = FALSE
///     MutDropGcFloorCheck = FALSE
/// INVARIANTS
///     ProbeNeverCollected
/// ```
///
/// ```tlacfg DhtDataPlane:reach_crash_collect
/// \* base: code_crash_collect
/// \* expect: RED ProbeNeverCollectedWithReducedView
/// \* reach probe: red proves the base cfg reaches the scenario
/// SPECIFICATION Spec
/// CONSTANTS
///     Clients = {1}
///     Holders = {h1, h2, h3}
///     Blocks = {1}
///     W = 2
///     MaxDelPerInc = 1
///     MaxGcEpoch = 2
///     AllowDelete = TRUE
///     AllowCrashRestart = TRUE
///     AllowRestoreInc = FALSE
///     AllowCorruptInject = FALSE
///     PartialPutOnly = TRUE
///     MaxPuts = 0
///     DigestSlots = 1
///     MutDropRootCommitGuard = FALSE
///     MutSkipAlreadyPresentBump = FALSE
///     MutDropHashCheck = FALSE
///     MutSkipIncClose = FALSE
///     MutStrictEqIncClose = FALSE
///     MutDeleteMarked = FALSE
///     MutSkipRepair = FALSE
///     MutSkipCollect = FALSE
///     MutDropGcFloorCheck = FALSE
/// SYMMETRY HolderSym
/// INVARIANTS
///     ProbeNeverCollectedWithReducedView
/// ```
///
/// ```tlacfg DhtDataPlane:reach_crash_restore
/// \* base: code_crash_restore
/// \* expect: RED ProbeNeverCrashedAcrossRestore
/// \* reach probe: red proves the base cfg reaches the scenario
/// SPECIFICATION Spec
/// CONSTANTS
///     Clients = {1}
///     Holders = {h1, h2}
///     Blocks = {1}
///     W = 2
///     MaxDelPerInc = 1
///     MaxGcEpoch = 2
///     AllowDelete = TRUE
///     AllowCrashRestart = TRUE
///     AllowRestoreInc = TRUE
///     AllowCorruptInject = FALSE
///     PartialPutOnly = FALSE
///     MaxPuts = 1
///     DigestSlots = 0
///     MutDropRootCommitGuard = FALSE
///     MutSkipAlreadyPresentBump = FALSE
///     MutDropHashCheck = FALSE
///     MutSkipIncClose = FALSE
///     MutStrictEqIncClose = FALSE
///     MutDeleteMarked = FALSE
///     MutSkipRepair = FALSE
///     MutSkipCollect = FALSE
///     MutDropGcFloorCheck = FALSE
/// SYMMETRY HolderSym
/// INVARIANTS
///     ProbeNeverCrashedAcrossRestore
/// ```
///
/// ```tlacfg DhtDataPlane:reach_crash_view
/// \* base: code_crash_view
/// \* expect: RED ProbeNeverViewRemoval
/// \* reach probe: red proves the base cfg reaches the scenario
/// SPECIFICATION Spec
/// CONSTANTS
///     Clients = {1}
///     Holders = {h1, h2, h3}
///     Blocks = {1}
///     W = 2
///     MaxDelPerInc = 1
///     MaxGcEpoch = 2
///     AllowDelete = TRUE
///     AllowCrashRestart = TRUE
///     AllowRestoreInc = FALSE
///     AllowCorruptInject = FALSE
///     PartialPutOnly = TRUE
///     MaxPuts = 1
///     DigestSlots = 0
///     MutDropRootCommitGuard = FALSE
///     MutSkipAlreadyPresentBump = FALSE
///     MutDropHashCheck = FALSE
///     MutSkipIncClose = FALSE
///     MutStrictEqIncClose = FALSE
///     MutDeleteMarked = FALSE
///     MutSkipRepair = FALSE
///     MutSkipCollect = FALSE
///     MutDropGcFloorCheck = FALSE
/// SYMMETRY HolderSym
/// INVARIANTS
///     ProbeNeverViewRemoval
/// ```
///
/// ```tlacfg DhtDataPlane:reach_deep_inc
/// \* base: code_deep_inc
/// \* expect: RED ProbeNeverPartialTruncation
/// \* reach probe: red proves the base cfg reaches the scenario
/// SPECIFICATION Spec
/// CONSTANTS
///     Clients = {1}
///     Holders = {h1}
///     Blocks = {1}
///     W = 1
///     MaxDelPerInc = 2
///     MaxGcEpoch = 3
///     AllowDelete = TRUE
///     AllowCrashRestart = FALSE
///     AllowRestoreInc = TRUE
///     AllowCorruptInject = FALSE
///     PartialPutOnly = FALSE
///     MaxPuts = 2
///     DigestSlots = 0
///     MutDropRootCommitGuard = FALSE
///     MutSkipAlreadyPresentBump = FALSE
///     MutDropHashCheck = FALSE
///     MutSkipIncClose = FALSE
///     MutStrictEqIncClose = FALSE
///     MutDeleteMarked = FALSE
///     MutSkipRepair = FALSE
///     MutSkipCollect = FALSE
///     MutDropGcFloorCheck = FALSE
/// SYMMETRY HolderSym
/// INVARIANTS
///     ProbeNeverPartialTruncation
/// ```
///
/// ```tlacfg DhtDataPlane:reach_inc_blocks
/// \* base: code_inc_blocks
/// \* expect: RED ProbeNeverLossyRestore
/// \* reach probe: red proves the base cfg reaches the scenario
/// SPECIFICATION Spec
/// CONSTANTS
///     Clients = {1}
///     Holders = {h1, h2}
///     Blocks = {1, 2}
///     W = 2
///     MaxDelPerInc = 1
///     MaxGcEpoch = 2
///     AllowDelete = TRUE
///     AllowCrashRestart = FALSE
///     AllowRestoreInc = TRUE
///     AllowCorruptInject = FALSE
///     PartialPutOnly = FALSE
///     MaxPuts = 1
///     DigestSlots = 0
///     MutDropRootCommitGuard = FALSE
///     MutSkipAlreadyPresentBump = FALSE
///     MutDropHashCheck = FALSE
///     MutSkipIncClose = FALSE
///     MutStrictEqIncClose = FALSE
///     MutDeleteMarked = FALSE
///     MutSkipRepair = FALSE
///     MutSkipCollect = FALSE
///     MutDropGcFloorCheck = FALSE
/// SYMMETRY HolderSym
/// INVARIANTS
///     ProbeNeverLossyRestore
/// ```
///
/// ```tlacfg DhtDataPlane:reach_lossy_restore
/// \* base: code_incarnation
/// \* expect: RED ProbeNeverLossyRestore
/// \* reach probe: red proves the base cfg reaches the scenario
/// SPECIFICATION Spec
/// CONSTANTS
///     Clients = {1}
///     Holders = {h1, h2}
///     Blocks = {1}
///     W = 2
///     MaxDelPerInc = 1
///     MaxGcEpoch = 2
///     AllowDelete = TRUE
///     AllowCrashRestart = FALSE
///     AllowRestoreInc = TRUE
///     AllowCorruptInject = FALSE
///     PartialPutOnly = FALSE
///     MaxPuts = 2
///     DigestSlots = 0
///     MutDropRootCommitGuard = FALSE
///     MutSkipAlreadyPresentBump = FALSE
///     MutDropHashCheck = FALSE
///     MutSkipIncClose = FALSE
///     MutStrictEqIncClose = FALSE
///     MutDeleteMarked = FALSE
///     MutSkipRepair = FALSE
///     MutSkipCollect = FALSE
///     MutDropGcFloorCheck = FALSE
/// SYMMETRY HolderSym
/// INVARIANTS
///     ProbeNeverLossyRestore
/// ```
///
/// ```tlacfg DhtDataPlane:reach_repair
/// \* base: live_repair
/// \* expect: RED ProbeNeverRepairedAllRF
/// \* reach probe: red proves the base cfg reaches the scenario
/// SPECIFICATION Spec
/// CONSTANTS
///     Clients = {1}
///     Holders = {h1, h2, h3}
///     Blocks = {1}
///     W = 2
///     MaxDelPerInc = 1
///     MaxGcEpoch = 2
///     AllowDelete = FALSE
///     AllowCrashRestart = FALSE
///     AllowRestoreInc = FALSE
///     AllowCorruptInject = FALSE
///     PartialPutOnly = TRUE
///     MaxPuts = 1
///     DigestSlots = 1
///     MutDropRootCommitGuard = FALSE
///     MutSkipAlreadyPresentBump = FALSE
///     MutDropHashCheck = FALSE
///     MutSkipIncClose = FALSE
///     MutStrictEqIncClose = FALSE
///     MutDeleteMarked = FALSE
///     MutSkipRepair = FALSE
///     MutSkipCollect = FALSE
///     MutDropGcFloorCheck = FALSE
/// INVARIANTS
///     ProbeNeverRepairedAllRF
/// ```
///
/// ```tlacfg DhtDataPlane:reach_repair_gc
/// \* base: code_repair_gc
/// \* expect: RED ProbeNeverRepairedAllRF
/// \* reach probe: red proves the base cfg reaches the scenario
/// SPECIFICATION Spec
/// CONSTANTS
///     Clients = {1}
///     Holders = {h1, h2, h3}
///     Blocks = {1}
///     W = 2
///     MaxDelPerInc = 1
///     MaxGcEpoch = 2
///     AllowDelete = TRUE
///     AllowCrashRestart = FALSE
///     AllowRestoreInc = FALSE
///     AllowCorruptInject = FALSE
///     PartialPutOnly = TRUE
///     MaxPuts = 1
///     DigestSlots = 1
///     MutDropRootCommitGuard = FALSE
///     MutSkipAlreadyPresentBump = FALSE
///     MutDropHashCheck = FALSE
///     MutSkipIncClose = FALSE
///     MutStrictEqIncClose = FALSE
///     MutDeleteMarked = FALSE
///     MutSkipRepair = FALSE
///     MutSkipCollect = FALSE
///     MutDropGcFloorCheck = FALSE
/// SYMMETRY HolderSym
/// INVARIANTS
///     ProbeNeverRepairedAllRF
/// ```
///
/// ```tlacfg DhtDataPlane:reach_restore_collect
/// \* base: live_restore_collect
/// \* expect: RED ProbeNeverCollectedAfterRestore
/// \* reach probe: red proves the base cfg reaches the scenario
/// SPECIFICATION Spec
/// CONSTANTS
///     Clients = {1}
///     Holders = {h1, h2}
///     Blocks = {1}
///     W = 2
///     MaxDelPerInc = 1
///     MaxGcEpoch = 2
///     AllowDelete = TRUE
///     AllowCrashRestart = FALSE
///     AllowRestoreInc = TRUE
///     AllowCorruptInject = FALSE
///     PartialPutOnly = FALSE
///     MaxPuts = 0
///     DigestSlots = 1
///     MutDropRootCommitGuard = FALSE
///     MutSkipAlreadyPresentBump = FALSE
///     MutDropHashCheck = FALSE
///     MutSkipIncClose = FALSE
///     MutStrictEqIncClose = FALSE
///     MutDeleteMarked = FALSE
///     MutSkipRepair = FALSE
///     MutSkipCollect = FALSE
///     MutDropGcFloorCheck = FALSE
/// INVARIANTS
///     ProbeNeverCollectedAfterRestore
/// ```
///
/// ```tlacfg DhtDataPlane:reach_stale_digest
/// \* base: code_stale_digest
/// \* expect: RED ProbeNeverCollected
/// \* reach probe: red proves the base cfg reaches the scenario
/// SPECIFICATION Spec
/// CONSTANTS
///     Clients = {1}
///     Holders = {h1, h2}
///     Blocks = {1}
///     W = 2
///     MaxDelPerInc = 1
///     MaxGcEpoch = 2
///     AllowDelete = TRUE
///     AllowCrashRestart = FALSE
///     AllowRestoreInc = FALSE
///     AllowCorruptInject = FALSE
///     PartialPutOnly = FALSE
///     MaxPuts = 2
///     DigestSlots = 2
///     MutDropRootCommitGuard = FALSE
///     MutSkipAlreadyPresentBump = FALSE
///     MutDropHashCheck = FALSE
///     MutSkipIncClose = FALSE
///     MutStrictEqIncClose = FALSE
///     MutDeleteMarked = FALSE
///     MutSkipRepair = FALSE
///     MutSkipCollect = FALSE
///     MutDropGcFloorCheck = FALSE
/// SYMMETRY HolderSym
/// INVARIANTS
///     ProbeNeverCollected
/// ```
package org.pragmatica.dht.holder;
