// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
/// The per-partition stream engine: the state, events and effects of one partition on one node, and the owner's ack accounting ([AckTracker]).
/// It is model-checked as `StreamPartition`.
///
/// The TLA+ model `StreamPartition` covers one partition over its replicas: owner moves, promotion (fence, probe, commit), replication, the
/// two-phase ISR expand, leases, bounded reads, crashes and lost copies. It lives in doc-comment fragments. This skeleton carries the state,
/// the helpers, `Init`, the invariants, `Next`, the fairness and every action that has no code yet. The actions that have code sit on it:
/// - `OwnerAppend`, `OwnerReceiveAck`, `BeginIsrExpand`, `FinishIsrExpand` and `CheckLeaseForAck` on [AckTracker];
/// - `CommitEpochStart` on `PartitionMetaTransitions.isCommitEpochStart` (`aether/slice`);
/// - `FinishRead` on `AppendLog.checkCutGeneration` (`integrations/storage`).
///
/// The fragments span three modules, so the root of the model is the repository root: `tools/tla/check.sh StreamPartition <variant> .`
/// extracts and checks one config, and `tools/tla/run.sh` runs every config with its expected verdict (`tools/tla/models.tsv`). Results are
/// bounds, not proofs: a passing config says no violation exists within its constants.
///
/// What the model fixes:
/// - Only `RenewLease`, at the live end of the metadata history, grants or extends a lease.
/// - `role` and `localEp` change only by applying partition metadata. Fencing is a separate floor, `fencedAt`, that only refuses.
/// - The committed history is defined by `epochStarts` through `AgreedPrefixLen`. A follower aligns to it in one place, `FetchRange`.
/// - A restarted owner never resumes an epoch whose start is committed: `RestartEpochBump` gives it a fresh one.
/// - A copy whose log ends below its own promise is lost: it serves nothing, its removal from the in-sync set is committed, then it is
///   discarded and rebuilt.
/// - Every other metadata step leaves one history slot free, so `CommitEpochStart` is never blocked by the bound `MaxHist`.
/// - No invariant reads `Mut`: a mutant changes an action or the fairness, never the property that must catch it.
///
/// `PENDING-CODE Wave 2` marks an action, or the part of one, that a later step of the engine realises.
///
/// ```tla StreamPartition:head
/// EXTENDS Naturals, Sequences, FiniteSets, TLC
///
/// CONSTANTS Nodes,           \* StorageIds, e.g. {1, 2, 3}
///           CF,              \* Confirmation factor, 1..Cardinality(Nodes)
///           Vals,            \* Payloads, e.g. {1, 2}
///           MaxLog,          \* Bound on log length per life
///           MaxHist,         \* Bound on PartitionMeta commits
///           MaxCrash,        \* Bound on crashes
///           MaxDamage,       \* Bound on lost copies; 0 disables damage
///           AllowDestroy,    \* BOOLEAN: destroy + recreate under new StreamUid
///           AllowMove,       \* BOOLEAN: planned move
///           AllowFailover,   \* BOOLEAN: failover to live ISR member
///           AllowIsrChange,  \* BOOLEAN: ISR shrink & two-phase expand
///           AllowLeaseClock, \* BOOLEAN: global lease-floor clock progression
///           AllowReads,      \* BOOLEAN: StartRead/FinishRead actions
///           Mut              \* Mutant selector
///
/// ASSUME CF \in 1..Cardinality(Nodes)
/// ASSUME Mut \in {"none", "no_fence", "stale_append", "no_margin", "uncommitted_read",
///                 "no_invr", "no_cut_check", "no_uid", "cf1_nolease",
///                 "no_mono_ep", "expand_no_pending", "commit_no_owner_check",
///                 "stale_lease_grant", "resume_from_durable",
///                 "no_restart_fair", "no_restart_bump", "discard_before_isr_removal",
///                 "probe_trusts_candidate_view", "resolve_below_cf"}
/// ASSUME MaxDamage \in Nat
///
/// VARIABLES
///   streamUid,      \* Active StreamUid (1, 2)
///   hist,           \* Seq of PartitionMeta: [uid, owner, activeOwner, ep, isr, fenceTarget, epochStarts]
///   applied,        \* n \in Nodes -> index into hist applied locally
///   up,             \* n \in Nodes -> BOOLEAN
///   role,           \* n \in Nodes -> "Unproven" | "FollowerCatchup" | "FollowerInSync"
///                   \*                | "PromotingFence" | "PromotingProbe" | "PromotingCommit"
///                   \*                | "Owner" | "Closed"
///   localUid,       \* n \in Nodes -> StreamUid held locally
///   localEp,        \* n \in Nodes -> epoch of current role (or fenced probe epoch)
///   log,            \* n \in Nodes -> Seq([uid, v, ep]) in AHSE AppendLog
///   durable,        \* n \in Nodes -> highest fsync'd offset (0..Len(log[n]))
///   hw,             \* n \in Nodes -> high watermark (committed/readable bound)
///   cutGen,         \* n \in Nodes -> monotonic cutGeneration incremented on truncate
///   pendingIsr,     \* n \in Nodes -> caught-up candidates in two-phase ISR expand
///   pendingFrom,    \* o \in Nodes -> [c \in Nodes -> Len(log[o]) at BeginIsrExpand]
///   promoStart,     \* n \in Nodes -> startOffset staged in PromotingCommit
///   fencedAt,       \* n \in Nodes -> highest epoch fence floor (refusal-only)
///   leaseAnc,       \* n \in Nodes -> hist index of latest NodeLease renewal
///   floor,          \* Global lease-expiry watermark (fencer's view)
///   nodeFloor,      \* n \in Nodes -> local clock view (may lag floor by <= 1 for up nodes)
///   pend,           \* AckTracker waiters: [uid, owner, ep, off, v, reqPeers, checked, validAtCheck]
///   msgs,           \* In-flight StreamRpc messages
///   acked,          \* Set of [uid, ep, off, v, validAtCheck] acknowledged to client
///   readSnap,       \* n \in Nodes -> NoRead or [uid, off, v, cut]
///   servedReads,    \* Set of [uid, off, v] returned to clients
///   servedAfterCut, \* Ghost: TRUE if FinishRead served a snapshot whose cut # cutGen[n]
///   crashes,        \* Count of crashes
///   damaged,        \* n \in Nodes -> TRUE while n's copy is lost below its promise (survives crash)
///   damages         \* Count of DamageCopy events
///
/// vars == <<streamUid, hist, applied, up, role, localUid, localEp, log, durable,
///           hw, cutGen, pendingIsr, pendingFrom, promoStart, fencedAt, leaseAnc, floor,
///           nodeFloor, pend, msgs, acked, readSnap, servedReads, servedAfterCut,
///           crashes, damaged, damages>>
///
/// NoRead == [uid |-> 0, off |-> 0, v |-> 0, cut |-> 0]
///
/// LastMeta == hist[Len(hist)]
///
/// View(n) == hist[applied[n]]
///
/// Min2(a, b) == IF a <= b THEN a ELSE b
///
/// Max2(a, b) == IF a >= b THEN a ELSE b
///
/// MaxSet(S) == IF S = {} THEN 0 ELSE CHOOSE x \in S : \A y \in S : x >= y
///
/// LastEpOf(s) == IF Len(s) = 0 THEN 0 ELSE s[Len(s)].ep
///
/// TruncateTo(s, k) == IF k = 0 THEN << >> ELSE SubSeq(s, 1, k)
///
/// \* Whether epoch e already has a committed EpochStart in meta record m
/// HasEpochStart(m, e) == \E k \in 1..Len(m.epochStarts) : m.epochStarts[k].ep = e
///
/// \* Single committed-history prefix definition over PartitionMeta.epochStarts.
/// \* A record at offset i with epoch rec.ep agrees with committed history es iff no
/// \* later committed epoch in es started before offset i.
/// RecordValidUnderEpochStarts(rec, i, es) ==
///   \A k \in 1..Len(es) : es[k].ep > rec.ep => i <= es[k].off
///
/// AgreedPrefixLen(lg, es) ==
///   IF \E i \in 1..Len(lg) : ~RecordValidUnderEpochStarts(lg[i], i, es)
///   THEN (CHOOSE i \in 1..Len(lg) :
///           /\ ~RecordValidUnderEpochStarts(lg[i], i, es)
///           /\ \A j \in 1..(i - 1) : RecordValidUnderEpochStarts(lg[j], j, es)) - 1
///   ELSE Len(lg)
///
/// EffectiveLog(q, es) ==
///   LET durLog == TruncateTo(log[q], durable[q])
///   IN TruncateTo(durLog, AgreedPrefixLen(durLog, es))
///
/// \* Ground-truth lease validity (used by invariants & validAtCheck, NEVER reads Mut)
/// LeaseValid(n) == leaseAnc[n] > 0 /\ leaseAnc[n] >= floor
///
/// \* Holder-side guard (drift + pause margin)
/// HolderMargin == IF Mut = "no_margin" THEN 0 ELSE 1
///
/// HolderLeaseOk(n) ==
///   IF Mut = "cf1_nolease" /\ CF = 1 THEN TRUE
///   ELSE leaseAnc[n] > 0 /\ leaseAnc[n] >= nodeFloor[n] + HolderMargin
///
/// ReqPeers(n, isr, pIsr) == IF CF = 1 THEN {} ELSE (isr \cup pIsr) \ {n}
///
/// Init ==
///   /\ streamUid = 1
///   /\ hist = << [uid |-> 1, owner |-> 1, activeOwner |-> 1, ep |-> 1,
///                 isr |-> IF CF = 1 THEN {1} ELSE Nodes,
///                 fenceTarget |-> 0, epochStarts |-> << [ep |-> 1, off |-> 0] >>] >>
///   /\ applied = [n \in Nodes |-> 1]
///   /\ up = [n \in Nodes |-> TRUE]
///   /\ role = [n \in Nodes |-> IF n = 1 THEN "Owner" ELSE "FollowerInSync"]
///   /\ localUid = [n \in Nodes |-> 1]
///   /\ localEp = [n \in Nodes |-> 1]
///   /\ log = [n \in Nodes |-> << >>]
///   /\ durable = [n \in Nodes |-> 0]
///   /\ hw = [n \in Nodes |-> 0]
///   /\ cutGen = [n \in Nodes |-> 0]
///   /\ pendingIsr = [n \in Nodes |-> {}]
///   /\ pendingFrom = [n \in Nodes |-> [c \in Nodes |-> 0]]
///   /\ promoStart = [n \in Nodes |-> 0]
///   /\ fencedAt = [n \in Nodes |-> 0]
///   /\ leaseAnc = [n \in Nodes |-> IF n = 1 THEN 2 ELSE 0]
///   /\ floor = 1
///   /\ nodeFloor = [n \in Nodes |-> 1]
///   /\ pend = {}
///   /\ msgs = {}
///   /\ acked = {}
///   /\ readSnap = [n \in Nodes |-> NoRead]
///   /\ servedReads = {}
///   /\ servedAfterCut = FALSE
///   /\ crashes = 0
///   /\ damaged = [n \in Nodes |-> FALSE]
///   /\ damages = 0
///
/// TypeOK ==
///   /\ streamUid \in 1..2
///   /\ \A n \in Nodes : applied[n] \in 1..Len(hist)
///   /\ \A n \in Nodes : durable[n] \in 0..Len(log[n])
///   /\ \A n \in Nodes : hw[n] \in 0..durable[n]
///   /\ \A n \in Nodes : role[n] \in {"Unproven", "FollowerCatchup", "FollowerInSync",
///                                    "PromotingFence", "PromotingProbe", "PromotingCommit",
///                                    "Owner", "Closed", "Damaged"}
///
/// \* Active unfenced valid-lease Owner predicate (fenced owners cannot admit, ack, or serve owner-local reads)
/// CanAdmit(n) == up[n] /\ role[n] = "Owner" /\ LeaseValid(n) /\ localEp[n] >= fencedAt[n]
///
/// AckedNeverLost ==
///   \A a \in acked :
///     \A o \in Nodes :
///       (CanAdmit(o) /\ localUid[o] = a.uid) =>
///         (Len(log[o]) >= a.off /\ log[o][a.off].v = a.v /\ log[o][a.off].uid = a.uid)
///
/// \* Every undamaged member of the current committed ISR holds every acknowledged record of
/// \* this life. A lost copy is a fault awaiting RemoveLostCopy, not a holder.
/// IsrHoldsAcked ==
///   \A a \in acked :
///     \A q \in LastMeta.isr :
///       (a.uid = LastMeta.uid /\ localUid[q] = a.uid /\ ~damaged[q]) =>
///         (Len(log[q]) >= a.off /\ log[q][a.off].v = a.v /\ log[q][a.off].uid = a.uid)
///
/// AckedNeverLostSameEpoch ==
///   \A a \in acked :
///     \A o \in Nodes :
///       (CanAdmit(o) /\ localUid[o] = a.uid /\ localEp[o] = a.ep) =>
///         (Len(log[o]) >= a.off /\ log[o][a.off].v = a.v /\ log[o][a.off].uid = a.uid)
///
/// \* Every acknowledged write cleared CheckLeaseForAck under a ground-truth valid lease
/// AckedUnderValidLease ==
///   \A a \in acked : a.validAtCheck
///
/// \* |ISR at resolution| >= CF: every acknowledged write resolved while the
/// \* owner's applied ISR had >= CF members (ground-truth ghost cfAtCheck, never reads Mut)
/// AckedAtCF ==
///   \A a \in acked : a.cfAtCheck
///
/// \* Harm invariant: at most one Owner per StreamUid can admit writes (valid lease & not fenced)
/// LeaseExclusion ==
///   \A a, b \in Nodes :
///     (a # b /\ localUid[a] = localUid[b] /\ CanAdmit(a) /\ CanAdmit(b)) => FALSE
///
/// NoCrossLifeContamination ==
///   \A n \in Nodes : \A i \in 1..Len(log[n]) : log[n][i].uid = localUid[n]
///
/// \* Every served read agrees with every currently active unfenced valid-lease Owner of that StreamUid
/// InvariantR ==
///   \A r \in servedReads :
///     \A o \in Nodes :
///       (CanAdmit(o) /\ localUid[o] = r.uid) =>
///         (Len(log[o]) >= r.off /\ log[o][r.off].v = r.v /\ log[o][r.off].uid = r.uid)
///
/// \* Distinct cutGeneration read predicate (ground-truth cutGen comparison)
/// NoStaleCutRead == ~servedAfterCut
///
/// NonDecreasingEpochStarts ==
///   \A i \in 1..Len(hist) :
///     LET es == hist[i].epochStarts
///     IN \A k \in 1..(Len(es) - 1) : es[k].off <= es[k + 1].off
///
/// \* Under LiveSpec (which carries WF_vars(RestartNode(n)), WF_vars(ReconcileUnproven(n)),
/// \* WF_vars(RestartEpochBump(n))), a promoting candidate eventually reaches Owner once any crashed
/// \* CF=1 prior owner restarts, and a restarted owner of a committed epoch reaches Owner via RestartEpochBump.
/// PromotionCompletes ==
///   \A c \in Nodes :
///     (up[c] /\ role[c] \in {"PromotingFence", "PromotingProbe", "PromotingCommit"}) ~>
///       (role[c] = "Owner" \/ ~up[c] \/ LastMeta.owner # c)
///
/// RestartedOwnerReachesOwner ==
///   \A n \in Nodes :
///     (up[n] /\ role[n] = "Unproven" /\ LastMeta.owner = n /\ Len(hist) < MaxHist - 1) ~>
///       (role[n] = "Owner" \/ ~up[n] \/ LastMeta.owner # n \/ Len(hist) >= MaxHist - 1)
/// ```
///
/// RenewLease: PENDING-CODE Wave 2: the lease renewal of the owner.
///
/// ```tla StreamPartition:RenewLease
/// RenewLease(n) ==
///   /\ up[n]
///   /\ role[n] = "Owner"
///   /\ applied[n] = Len(hist)
///   /\ IF AllowLeaseClock THEN leaseAnc[n] <= Len(hist)
///      ELSE leaseAnc[n] < floor + HolderMargin
///   /\ leaseAnc' = [leaseAnc EXCEPT ![n] = Len(hist) + 1]
///   /\ UNCHANGED <<damaged, damages, streamUid, hist, applied, up, role, localUid, localEp, log,
///                  durable, hw, cutGen, pendingIsr, pendingFrom, promoStart, fencedAt, floor,
///                  nodeFloor, pend, msgs, acked, readSnap, servedReads,
///                  servedAfterCut, crashes>>
/// ```
///
/// AdvanceGlobalFloor: PENDING-CODE Wave 2: the clock is the environment; the code is the lease expiry a fencing candidate waits for.
///
/// ```tla StreamPartition:AdvanceGlobalFloor
/// AdvanceGlobalFloor ==
///   /\ AllowLeaseClock
///   /\ floor <= Len(hist) + 1
///   /\ \A n \in Nodes : up[n] => nodeFloor[n] >= floor
///   /\ floor' = floor + 1
///   /\ UNCHANGED <<damaged, damages, streamUid, hist, applied, up, role, localUid, localEp, log,
///                  durable, hw, cutGen, pendingIsr, pendingFrom, promoStart, fencedAt, leaseAnc,
///                  nodeFloor, pend, msgs, acked, readSnap, servedReads,
///                  servedAfterCut, crashes>>
/// ```
///
/// CatchUpNodeClock: PENDING-CODE Wave 2: the clock is the environment; the code is the tick that re-evaluates the parked appends.
///
/// ```tla StreamPartition:CatchUpNodeClock
/// CatchUpNodeClock(n) ==
///   /\ AllowLeaseClock
///   /\ up[n]
///   /\ nodeFloor[n] < floor
///   /\ nodeFloor' = [nodeFloor EXCEPT ![n] = floor]
///   /\ pend' = { p \in pend : p.owner # n \/ p.checked \/
///                             (Mut = "cf1_nolease" /\ CF = 1) \/
///                             leaseAnc[n] >= floor + HolderMargin }
///   /\ UNCHANGED <<damaged, damages, streamUid, hist, applied, up, role, localUid, localEp, log,
///                  durable, hw, cutGen, pendingIsr, pendingFrom, promoStart, fencedAt, leaseAnc,
///                  floor, msgs, acked, readSnap, servedReads, servedAfterCut,
///                  crashes>>
/// ```
///
/// PlannedMove: PENDING-CODE Wave 2: the leader step that proposes the move. The committed step is admitted by the owner move row of `PartitionMetaTransitions`.
///
/// ```tla StreamPartition:PlannedMove
/// PlannedMove(cand) ==
///   /\ AllowMove
///   /\ Len(hist) < MaxHist - 1
///   /\ up[cand] /\ ~damaged[cand]
///   /\ cand # LastMeta.owner
///   /\ LastMeta.uid = streamUid
///   /\ LET newEp == LastMeta.ep + 1
///          \* Fence the owner of the last COMMITTED EpochStart (activeOwner), never an uncommitted paper owner
///          fTarget == IF cand = LastMeta.activeOwner THEN 0 ELSE LastMeta.activeOwner
///          rec == [uid |-> streamUid, owner |-> cand, activeOwner |-> LastMeta.activeOwner,
///                  ep |-> newEp, isr |-> LastMeta.isr,
///                  fenceTarget |-> fTarget, epochStarts |-> LastMeta.epochStarts]
///      IN hist' = Append(hist, rec)
///   /\ UNCHANGED <<damaged, damages, streamUid, applied, up, role, localUid, localEp, log, durable,
///                  hw, cutGen, pendingIsr, pendingFrom, promoStart, fencedAt, leaseAnc, floor,
///                  nodeFloor, pend, msgs, acked, readSnap, servedReads,
///                  servedAfterCut, crashes>>
/// ```
///
/// FailoverMove: PENDING-CODE Wave 2: the leader step that proposes the move and picks an in-sync candidate. The committed step is admitted by the owner move row of `PartitionMetaTransitions`, which asks only for a member of `replicas`.
///
/// ```tla StreamPartition:FailoverMove
/// FailoverMove(cand) ==
///   /\ AllowFailover
///   /\ Len(hist) < MaxHist - 1
///   /\ up[cand] /\ ~damaged[cand]
///   /\ cand \in LastMeta.isr
///   /\ cand # LastMeta.owner
///   /\ LastMeta.uid = streamUid
///   /\ LET newEp == LastMeta.ep + 1
///          \* Fence the owner of the last COMMITTED EpochStart (activeOwner)
///          fTarget == IF cand = LastMeta.activeOwner THEN 0 ELSE LastMeta.activeOwner
///          rec == [uid |-> streamUid, owner |-> cand, activeOwner |-> LastMeta.activeOwner,
///                  ep |-> newEp, isr |-> LastMeta.isr,
///                  fenceTarget |-> fTarget, epochStarts |-> LastMeta.epochStarts]
///      IN hist' = Append(hist, rec)
///   /\ UNCHANGED <<damaged, damages, streamUid, applied, up, role, localUid, localEp, log, durable,
///                  hw, cutGen, pendingIsr, pendingFrom, promoStart, fencedAt, leaseAnc, floor,
///                  nodeFloor, pend, msgs, acked, readSnap, servedReads,
///                  servedAfterCut, crashes>>
/// ```
///
/// IsrShrink: PENDING-CODE Wave 2: the leader step that proposes the removal. The committed step is admitted by the shrink row of `PartitionMetaTransitions`; [AckTracker#reevaluate] stops waiting for the removed replica once the owner applied it.
///
/// ```tla StreamPartition:IsrShrink
/// IsrShrink(peer) ==
///   /\ AllowIsrChange
///   /\ Len(hist) < MaxHist - 1
///   /\ peer \in LastMeta.isr \ {LastMeta.owner}
///   /\ Cardinality(LastMeta.isr) > CF
///   /\ LastMeta.uid = streamUid
///   /\ LET rec == [LastMeta EXCEPT !.isr = @ \ {peer}]
///      IN /\ hist' = Append(hist, rec)
///         /\ pend' = { [p EXCEPT !.reqPeers = @ \ {peer}] : p \in pend }
///   /\ UNCHANGED <<damaged, damages, streamUid, applied, up, role, localUid, localEp, log, durable,
///                  hw, cutGen, pendingIsr, pendingFrom, promoStart, fencedAt, leaseAnc, floor,
///                  nodeFloor, msgs, acked, readSnap, servedReads, servedAfterCut,
///                  crashes>>
/// ```
///
/// FetchRange: PENDING-CODE Wave 2: the follower catch-up fetch and its alignment to the committed history.
///
/// ```tla StreamPartition:FetchRange
/// \* FetchRange is the single follower committed-history alignment site.
/// \* Aligns local log to AgreedPrefixLen(log[q], View(o).epochStarts) before fetching.
/// FetchRange(q, o) ==
///   /\ up[q] /\ up[o]
///   /\ role[o] = "Owner" /\ role[q] \in {"FollowerCatchup", "FollowerInSync"}
///   /\ localUid[q] = localUid[o] /\ localEp[q] = localEp[o]
///   /\ LET es         == View(o).epochStarts
///          agreedLen  == IF Mut = "resume_from_durable" THEN Len(log[q])
///                        ELSE AgreedPrefixLen(log[q], es)
///          alignedLog == TruncateTo(log[q], agreedLen)
///          alignedDur == Min2(durable[q], agreedLen)
///          alignedHw  == Min2(hw[q], alignedDur)
///          truncated  == agreedLen < Len(log[q])
///      IN /\ alignedDur < durable[o]
///         /\ LET nextOff     == alignedDur + 1
///                rec         == log[o][nextOff]
///                sameAlready == IF Len(alignedLog) >= nextOff THEN alignedLog[nextOff].ep = rec.ep ELSE FALSE
///                conflict    == truncated \/ (IF Len(alignedLog) >= nextOff THEN alignedLog[nextOff].ep # rec.ep ELSE FALSE)
///                nextLog     == IF sameAlready THEN alignedLog
///                               ELSE Append(TruncateTo(alignedLog, alignedDur), rec)
///                nextDur     == Max2(alignedDur, nextOff)
///            IN /\ log' = [log EXCEPT ![q] = nextLog]
///               /\ durable' = [durable EXCEPT ![q] = nextDur]
///               /\ hw' = [hw EXCEPT ![q] = Max2(alignedHw, Min2(hw[o], nextDur))]
///               /\ cutGen' = IF conflict THEN [cutGen EXCEPT ![q] = @ + 1] ELSE cutGen
///               /\ role' = [role EXCEPT ![q] = IF nextDur >= hw[o] THEN "FollowerInSync" ELSE "FollowerCatchup"]
///               /\ msgs' = msgs \cup { [type |-> "ReplicateAck", uid |-> localUid[q], ep |-> localEp[q],
///                                       from |-> q, to |-> o, off |-> nextDur] }
///   /\ UNCHANGED <<damaged, damages, streamUid, hist, applied, up, localUid, localEp, pendingIsr, pendingFrom,
///                  promoStart, fencedAt, leaseAnc, floor, nodeFloor, pend,
///                  acked, readSnap, servedReads, servedAfterCut, crashes>>
/// ```
///
/// DestroyAndRecreate: PENDING-CODE Wave 2: stream deletion and recreation under a new stream life.
///
/// ```tla StreamPartition:DestroyAndRecreate
/// DestroyAndRecreate(newOwner) ==
///   /\ AllowDestroy
///   /\ streamUid = 1
///   /\ Len(hist) < MaxHist - 1
///   /\ up[newOwner]
///   /\ LET u2 == streamUid + 1
///          rec == [uid |-> u2, owner |-> newOwner, activeOwner |-> newOwner, ep |-> 1,
///                  isr |-> IF CF = 1 THEN {newOwner} ELSE Nodes,
///                  fenceTarget |-> 0, epochStarts |-> << [ep |-> 1, off |-> 0] >>]
///      IN /\ streamUid' = u2
///         /\ hist' = Append(hist, rec)
///         /\ pend' = { p \in pend : p.uid = u2 }
///   /\ UNCHANGED <<damaged, damages, applied, up, role, localUid, localEp, log, durable, hw, cutGen,
///                  pendingIsr, pendingFrom, promoStart, fencedAt, leaseAnc, floor, nodeFloor,
///                  msgs, acked, readSnap, servedReads, servedAfterCut, crashes>>
/// ```
///
/// ApplyMeta: PENDING-CODE Wave 2: the transition function on applied partition metadata.
///
/// ```tla StreamPartition:ApplyMeta
/// ApplyMeta(n) ==
///   /\ up[n]
///   /\ applied[n] < Len(hist)
///   /\ LET idx == applied[n] + 1
///          m   == hist[idx]
///          uidChanged == m.uid # localUid[n]
///          epChanged  == uidChanged \/ (m.ep > localEp[n])
///      IN /\ applied' = [applied EXCEPT ![n] = idx]
///         /\ localUid' = [localUid EXCEPT ![n] = m.uid]
///         /\ log' = IF uidChanged THEN [log EXCEPT ![n] = << >>] ELSE log
///         /\ durable' = IF uidChanged THEN [durable EXCEPT ![n] = 0] ELSE durable
///         /\ hw' = IF uidChanged THEN [hw EXCEPT ![n] = 0] ELSE hw
///         /\ cutGen' = IF uidChanged THEN [cutGen EXCEPT ![n] = @ + 1] ELSE cutGen
///         /\ localEp' = [localEp EXCEPT ![n] = IF uidChanged THEN m.ep ELSE Max2(@, m.ep)]
///         /\ fencedAt' = IF uidChanged THEN [fencedAt EXCEPT ![n] = 0] ELSE fencedAt
///         /\ pendingIsr' = IF epChanged THEN [pendingIsr EXCEPT ![n] = {}] ELSE pendingIsr
///         /\ pendingFrom' = IF epChanged THEN [pendingFrom EXCEPT ![n] = [c \in Nodes |-> 0]] ELSE pendingFrom
///         /\ promoStart' = IF epChanged THEN [promoStart EXCEPT ![n] = 0] ELSE promoStart
///         /\ pend' = IF epChanged \/ m.owner # n THEN { p \in pend : p.owner # n } ELSE pend
///         /\ role' = [role EXCEPT ![n] =
///               IF damaged[n] THEN "Damaged"  \* a lost copy never materializes
///               ELSE IF uidChanged THEN
///                 IF m.owner = n THEN "Owner" ELSE "FollowerInSync"
///               ELSE IF epChanged THEN
///                 IF m.owner = n THEN
///                   IF m.fenceTarget = 0 \/ Mut = "no_fence" THEN "PromotingProbe"
///                   ELSE "PromotingFence"
///                 ELSE "FollowerCatchup"
///               ELSE @]
///         /\ leaseAnc' = IF Mut = "stale_lease_grant" /\ uidChanged /\ m.owner = n
///                        THEN [leaseAnc EXCEPT ![n] = idx + 1]
///                        ELSE leaseAnc
///   /\ UNCHANGED <<damaged, damages, streamUid, hist, up, floor, nodeFloor, msgs, acked,
///                  readSnap, servedReads, servedAfterCut, crashes>>
/// ```
///
/// PriorAnswersFence: PENDING-CODE Wave 2: the fence probe answered by the prior owner.
///
/// ```tla StreamPartition:PriorAnswersFence
/// PriorAnswersFence(prior, cand, u, targetEp) ==
///   /\ up[prior] /\ up[cand]
///   /\ role[cand] = "PromotingFence"
///   /\ localUid[cand] = u /\ localEp[cand] = targetEp
///   /\ View(cand).fenceTarget = prior
///   /\ localUid[prior] = u /\ localEp[prior] >= targetEp
///   /\ ~damaged[prior] \* a lost copy answers no FenceProbe
///   /\ fencedAt' = [fencedAt EXCEPT ![prior] = Max2(@, targetEp)]
///   /\ role' = [role EXCEPT ![cand] = "PromotingProbe"]
///   /\ UNCHANGED <<damaged, damages, streamUid, hist, applied, up, localUid, localEp, log, durable,
///                  hw, cutGen, pendingIsr, pendingFrom, promoStart, leaseAnc, floor, nodeFloor,
///                  pend, msgs, acked, readSnap, servedReads, servedAfterCut,
///                  crashes>>
/// ```
///
/// FenceExpiresByLease: PENDING-CODE Wave 2: the fence that ends by the expiry of the prior owner's lease.
///
/// ```tla StreamPartition:FenceExpiresByLease
/// FenceExpiresByLease(cand) ==
///   /\ up[cand]
///   /\ role[cand] = "PromotingFence"
///   /\ LET prior == View(cand).fenceTarget
///      IN /\ prior \in Nodes
///         /\ (~up[prior] \/ leaseAnc[prior] < floor)
///         /\ role' = [role EXCEPT ![cand] = "PromotingProbe"]
///   /\ UNCHANGED <<damaged, damages, streamUid, hist, applied, up, localUid, localEp, log, durable,
///                  hw, cutGen, pendingIsr, pendingFrom, promoStart, fencedAt, leaseAnc, floor,
///                  nodeFloor, pend, msgs, acked, readSnap, servedReads,
///                  servedAfterCut, crashes>>
/// ```
///
/// CompleteProbe: PENDING-CODE Wave 2: the in-sync set probe and the choice of the promotion start.
///
/// ```tla StreamPartition:CompleteProbe
/// \* Probe raises ONLY the refusal floor fencedAt[q] on probed quorum;
/// \* never writes localEp or role of peers! For CF >= 2, any probed quorum >= CF suffices.
/// CompleteProbe(cand, probed) ==
///   /\ up[cand]
///   /\ role[cand] = "PromotingProbe"
///   /\ LET m == View(cand)
///          tEp == localEp[cand]
///          \* a lost copy answers no probe, and a copy answers only while its OWN latest
///          \* applied meta lists it in the ISR (the candidate's view may predate its removal)
///          liveIsr == { q \in m.isr : up[q] /\ localUid[q] = m.uid /\ ~damaged[q] /\
///                                      (Mut = "probe_trusts_candidate_view" \/ q \in View(q).isr) }
///      IN /\ liveIsr # {}
///         /\ probed \subseteq liveIsr
///         /\ IF CF = 1 THEN probed = liveIsr
///            ELSE Cardinality(probed) >= CF \* Availability policy
///         /\ LET bestPeer == CHOOSE q \in probed :
///                              \A r \in probed :
///                                \/ LastEpOf(EffectiveLog(q, m.epochStarts)) > LastEpOf(EffectiveLog(r, m.epochStarts))
///                                \/ ( /\ LastEpOf(EffectiveLog(q, m.epochStarts)) = LastEpOf(EffectiveLog(r, m.epochStarts))
///                                     /\ Len(EffectiveLog(q, m.epochStarts)) >= Len(EffectiveLog(r, m.epochStarts)) )
///                bestLog == EffectiveLog(bestPeer, m.epochStarts)
///                bestHw  == Min2(Len(bestLog), MaxSet({ hw[q] : q \in probed }))
///            IN /\ log' = [log EXCEPT ![cand] = bestLog]
///               /\ durable' = [durable EXCEPT ![cand] = Len(bestLog)]
///               /\ hw' = [hw EXCEPT ![cand] = bestHw]
///               /\ cutGen' = [cutGen EXCEPT ![cand] = @ + 1]
///               /\ promoStart' = [promoStart EXCEPT ![cand] = Len(bestLog)]
///               /\ fencedAt' = [q \in Nodes |-> IF q \in probed THEN Max2(fencedAt[q], tEp) ELSE fencedAt[q]]
///               /\ role' = [role EXCEPT ![cand] = "PromotingCommit"]
///   /\ UNCHANGED <<damaged, damages, streamUid, hist, applied, up, localUid, localEp, pendingIsr,
///                  pendingFrom, leaseAnc, floor, nodeFloor, pend, msgs, acked,
///                  readSnap, servedReads, servedAfterCut, crashes>>
/// ```
///
/// LocalAhseSync: PENDING-CODE Wave 2: the owner's local log sync.
///
/// ```tla StreamPartition:LocalAhseSync
/// \* Only an active, unfenced Owner flushes its unsealed owner-append tail.
/// \* A fenced or demoted ex-owner never makes an uncommitted tail durable for a fenced epoch.
/// LocalAhseSync(n) ==
///   /\ up[n]
///   /\ role[n] = "Owner"
///   /\ localEp[n] >= fencedAt[n]
///   /\ durable[n] < Len(log[n])
///   /\ durable' = [durable EXCEPT ![n] = Len(log[n])]
///   /\ UNCHANGED <<damaged, damages, streamUid, hist, applied, up, role, localUid, localEp, log, hw,
///                  cutGen, pendingIsr, pendingFrom, promoStart, fencedAt, leaseAnc, floor,
///                  nodeFloor, pend, msgs, acked, readSnap, servedReads,
///                  servedAfterCut, crashes>>
/// ```
///
/// FollowerReceiveAppend: PENDING-CODE Wave 2: the follower side of a replicated append.
///
/// ```tla StreamPartition:FollowerReceiveAppend
/// FollowerReceiveAppend(q, msg) ==
///   /\ up[q]
///   /\ msg \in msgs /\ msg.type = "ReplicateAppend" /\ msg.to = q
///   /\ role[q] \in {"FollowerCatchup", "FollowerInSync"}
///   /\ (Mut = "no_uid" \/ msg.uid = localUid[q])
///   /\ msg.ep = localEp[q]
///   /\ msg.ep >= fencedAt[q] \* refuse appends older than probe fence floor
///   /\ IF Mut = "stale_append" THEN
///        /\ log' = [log EXCEPT ![q] = msg.prefix]
///        /\ durable' = [durable EXCEPT ![q] = Len(msg.prefix)]
///        /\ hw' = [hw EXCEPT ![q] = Min2(@, Len(msg.prefix))]
///        /\ cutGen' = [cutGen EXCEPT ![q] = @ + 1]
///        /\ role' = [role EXCEPT ![q] = "FollowerInSync"]
///        /\ msgs' = msgs \cup { [type |-> "ReplicateAck", uid |-> msg.uid, ep |-> msg.ep,
///                                from |-> q, to |-> msg.from, off |-> Len(msg.prefix)] }
///      ELSE
///        /\ Len(log[q]) >= msg.prevOff
///        /\ IF msg.prevOff = 0 THEN TRUE ELSE log[q][msg.prevOff].ep = msg.prevEp
///        /\ LET sameAlready == IF Len(log[q]) >= msg.off THEN log[q][msg.off].ep = msg.ep ELSE FALSE
///               conflict    == IF Len(log[q]) >= msg.off THEN log[q][msg.off].ep # msg.ep ELSE FALSE
///               nextLog     == IF sameAlready THEN log[q]
///                              ELSE Append(TruncateTo(log[q], msg.prevOff), msg.rec)
///               nextDur     == IF conflict THEN Len(nextLog)
///                              ELSE Max2(durable[q], Len(nextLog))
///               baseHw      == IF conflict THEN Min2(hw[q], msg.prevOff) ELSE hw[q]
///               nextHw      == Max2(baseHw, Min2(msg.leaderHw, nextDur))
///           IN /\ log' = [log EXCEPT ![q] = nextLog]
///              /\ durable' = [durable EXCEPT ![q] = nextDur]
///              /\ hw' = [hw EXCEPT ![q] = nextHw]
///              /\ cutGen' = IF conflict THEN [cutGen EXCEPT ![q] = @ + 1] ELSE cutGen
///              /\ role' = [role EXCEPT ![q] = "FollowerInSync"]
///              /\ msgs' = msgs \cup { [type |-> "ReplicateAck", uid |-> msg.uid, ep |-> msg.ep,
///                                      from |-> q, to |-> msg.from, off |-> nextDur] }
///   /\ UNCHANGED <<damaged, damages, streamUid, hist, applied, up, localUid, localEp, pendingIsr, pendingFrom,
///                  promoStart, fencedAt, leaseAnc, floor, nodeFloor, pend, acked,
///                  readSnap, servedReads, servedAfterCut, crashes>>
/// ```
///
/// SendAck: PENDING-CODE Wave 2: the effect that completes a published append. The decision is [AckTracker#tryResolve].
///
/// ```tla StreamPartition:SendAck
/// SendAck(p) ==
///   /\ p \in pend /\ p.checked
///   /\ up[p.owner]
///   /\ acked' = acked \cup { [uid |-> p.uid, ep |-> p.ep, off |-> p.off, v |-> p.v,
///                             validAtCheck |-> p.validAtCheck, cfAtCheck |-> p.cfAtCheck] }
///   /\ pend' = pend \ {p}
///   /\ UNCHANGED <<damaged, damages, streamUid, hist, applied, up, role, localUid, localEp, log,
///                  durable, hw, cutGen, pendingIsr, pendingFrom, promoStart, fencedAt,
///                  leaseAnc, floor, nodeFloor, msgs, readSnap, servedReads,
///                  servedAfterCut, crashes>>
/// ```
///
/// StartRead: PENDING-CODE Wave 2: the bounded read that takes its snapshot.
///
/// ```tla StreamPartition:StartRead
/// StartRead(n, off) ==
///   /\ AllowReads
///   /\ up[n]
///   /\ role[n] \in {"Owner", "FollowerInSync"}
///   \* A fenced Owner stops serving owner-local bounded-stale reads
///   /\ IF role[n] = "Owner" THEN localEp[n] >= fencedAt[n] ELSE TRUE
///   /\ readSnap[n] = NoRead
///   /\ LET readBound == IF Mut = "uncommitted_read" THEN durable[n]
///                       ELSE Min2(durable[n], hw[n])
///      IN off \in 1..readBound
///   /\ readSnap' = [readSnap EXCEPT ![n] =
///                     [uid |-> localUid[n], off |-> off, v |-> log[n][off].v, cut |-> cutGen[n]]]
///   /\ UNCHANGED <<damaged, damages, streamUid, hist, applied, up, role, localUid, localEp, log,
///                  durable, hw, cutGen, pendingIsr, pendingFrom, promoStart, fencedAt,
///                  leaseAnc, floor, nodeFloor, pend, msgs, acked, servedReads,
///                  servedAfterCut, crashes>>
/// ```
///
/// CrashNode: PENDING-CODE Wave 2: the crash is the environment; the code is what a restart finds: only the durable prefix.
///
/// ```tla StreamPartition:CrashNode
/// CrashNode(n) ==
///   /\ up[n]
///   /\ crashes < MaxCrash
///   /\ up' = [up EXCEPT ![n] = FALSE]
///   /\ crashes' = crashes + 1
///   /\ log' = [log EXCEPT ![n] = TruncateTo(log[n], durable[n])]
///   /\ hw' = [hw EXCEPT ![n] = Min2(@, durable[n])]
///   /\ role' = [role EXCEPT ![n] = "Closed"]
///   /\ leaseAnc' = [leaseAnc EXCEPT ![n] = 0]
///   /\ readSnap' = [readSnap EXCEPT ![n] = NoRead]
///   /\ pend' = { p \in pend : p.owner # n }
///   /\ UNCHANGED <<damaged, damages, streamUid, hist, applied, localUid, localEp, durable, cutGen,
///                  pendingIsr, pendingFrom, promoStart, fencedAt, floor, nodeFloor, msgs,
///                  acked, servedReads, servedAfterCut>>
/// ```
///
/// RestartNode: PENDING-CODE Wave 2: materialization of a partition after a restart.
///
/// ```tla StreamPartition:RestartNode
/// RestartNode(n) ==
///   /\ ~up[n]
///   /\ up' = [up EXCEPT ![n] = TRUE]
///   /\ nodeFloor' = [nodeFloor EXCEPT ![n] = floor]
///   /\ role' = [role EXCEPT ![n] =
///         IF damaged[n] THEN "Damaged"
///         ELSE IF Mut = "no_invr" /\ View(n).owner = n THEN "Owner" ELSE "Unproven"]
///   /\ leaseAnc' = [leaseAnc EXCEPT ![n] = 0]
///   /\ UNCHANGED <<damaged, damages, streamUid, hist, applied, localUid, localEp, log, durable, hw,
///                  cutGen, pendingIsr, pendingFrom, promoStart, fencedAt, floor, pend, msgs,
///                  acked, readSnap, servedReads, servedAfterCut, crashes>>
/// ```
///
/// ReconcileUnproven: PENDING-CODE Wave 2: the first transition of a restarted partition.
///
/// ```tla StreamPartition:ReconcileUnproven
/// \* A restarted node in Unproven enters FollowerCatchup if it is not the owner,
/// \* or enters Promoting* ONLY when its appointed epoch does NOT yet have a committed
/// \* EpochStart. An owner whose epoch is already committed stays Unproven (never
/// \* resuming or re-promoting that committed epoch) until RestartEpochBump or a move
/// \* commits a fresh epoch ep + 1.
/// ReconcileUnproven(n) ==
///   /\ up[n]
///   /\ role[n] = "Unproven"
///   /\ LET m == View(n)
///      IN /\ (m.owner # n \/ ~HasEpochStart(m, m.ep))
///         /\ role' = [role EXCEPT ![n] =
///               IF m.owner = n THEN
///                 IF m.fenceTarget = 0 \/ Mut = "no_fence" THEN "PromotingProbe"
///                 ELSE "PromotingFence"
///               ELSE "FollowerCatchup"]
///   /\ UNCHANGED <<damaged, damages, streamUid, hist, applied, up, localUid, localEp, log, durable,
///                  hw, cutGen, pendingIsr, pendingFrom, promoStart, fencedAt, leaseAnc, floor,
///                  nodeFloor, pend, msgs, acked, readSnap, servedReads,
///                  servedAfterCut, crashes>>
/// ```
///
/// RestartEpochBump: PENDING-CODE Wave 2: the leader step that proposes the bump. The committed step is admitted by the restart bump row of `PartitionMetaTransitions`.
///
/// ```tla StreamPartition:RestartEpochBump
/// \* Control plane bumps ep -> ep + 1 when the appointed owner restarted
/// \* into an already-committed epoch, forcing ISR probe + fresh EpochStart commit.
/// RestartEpochBump(n) ==
///   /\ Mut # "no_restart_bump" \* liveness mutant: the bump step removed
///   /\ up[n]
///   /\ role[n] = "Unproven"
///   /\ applied[n] = Len(hist)
///   /\ Len(hist) < MaxHist - 1
///   /\ LastMeta.uid = localUid[n]
///   /\ LastMeta.owner = n
///   /\ HasEpochStart(LastMeta, LastMeta.ep)
///   /\ LET fTarget == IF n = LastMeta.activeOwner THEN 0 ELSE LastMeta.activeOwner
///          rec == [LastMeta EXCEPT !.ep = @ + 1, !.fenceTarget = fTarget]
///      IN hist' = Append(hist, rec)
///   /\ UNCHANGED <<damaged, damages, streamUid, applied, up, role, localUid, localEp, log, durable,
///                  hw, cutGen, pendingIsr, pendingFrom, promoStart, fencedAt, leaseAnc, floor,
///                  nodeFloor, pend, msgs, acked, readSnap, servedReads,
///                  servedAfterCut, crashes>>
/// ```
///
/// DamageCopy: PENDING-CODE Wave 2: the damage is the environment; the code is the refusal to serve from such a copy and its report ([PartitionEffect.ReportCopyLost]).
///
/// ```tla StreamPartition:DamageCopy
/// \* The copy's WAL ends below its own promise: durable records are gone and the reader
/// \* refuses to materialize (LogDamaged). The node keeps its lease anchor (it expires).
/// DamageCopy(n) ==
///   /\ damages < MaxDamage
///   /\ up[n] /\ ~damaged[n]
///   /\ role[n] \in {"FollowerCatchup", "FollowerInSync", "Owner"}
///   /\ durable[n] >= 1
///   /\ \E k \in 0..(durable[n] - 1) :
///        /\ log' = [log EXCEPT ![n] = TruncateTo(@, k)]
///        /\ durable' = [durable EXCEPT ![n] = k]
///        /\ hw' = [hw EXCEPT ![n] = Min2(@, k)]
///   /\ cutGen' = [cutGen EXCEPT ![n] = @ + 1]
///   /\ damaged' = [damaged EXCEPT ![n] = TRUE]
///   /\ damages' = damages + 1
///   /\ role' = [role EXCEPT ![n] = "Damaged"]
///   /\ readSnap' = [readSnap EXCEPT ![n] = NoRead]
///   /\ pend' = { p \in pend : p.owner # n }
///   /\ UNCHANGED <<streamUid, hist, applied, up, localUid, localEp, pendingIsr, pendingFrom,
///                  promoStart, fencedAt, leaseAnc, floor, nodeFloor, msgs, acked,
///                  servedReads, servedAfterCut, crashes>>
/// ```
///
/// RemoveLostCopy: PENDING-CODE Wave 2: the leader step that records the lost copy. `PartitionMetaTransitions` has no row for it yet: its shrink row refuses a removal at `|isr| <= cf` and the removal of the owner, which this step allows.
///
/// ```tla StreamPartition:RemoveLostCopy
/// \* Control plane records the fault (CopyLost report). Not bound by the IsrShrink CF floor;
/// \* in-flight appends stop waiting for the lost copy only if the remaining ISR still meets CF,
/// \* otherwise they never resolve (OutcomeUnknown), so |ISR_at_resolution| >= CF still holds.
/// RemoveLostCopy(n) ==
///   /\ damaged[n]
///   /\ Len(hist) < MaxHist - 1
///   /\ n \in LastMeta.isr
///   /\ LastMeta.uid = localUid[n]
///   /\ LET newIsr == LastMeta.isr \ {n}
///      IN /\ hist' = Append(hist, [LastMeta EXCEPT !.isr = newIsr])
///         /\ pend' = IF Cardinality(newIsr) >= CF
///                    THEN { [p EXCEPT !.reqPeers = @ \ {n}] : p \in pend }
///                    ELSE pend
///   /\ UNCHANGED <<damaged, damages, streamUid, applied, up, role, localUid, localEp, log, durable,
///                  hw, cutGen, pendingIsr, pendingFrom, promoStart, fencedAt, leaseAnc, floor,
///                  nodeFloor, msgs, acked, readSnap, servedReads, servedAfterCut, crashes>>
/// ```
///
/// DiscardDamaged: PENDING-CODE Wave 2: the discard of a lost copy after its removal was applied.
///
/// ```tla StreamPartition:DiscardDamaged
/// \* The node discards the lost copy only once its removal from ISR is committed, then
/// \* re-enters through Unproven (follower catch-up via FetchRange, rejoin via two-phase expand).
/// DiscardDamaged(n) ==
///   /\ up[n] /\ damaged[n] /\ role[n] = "Damaged"
///   /\ LastMeta.uid = localUid[n]
///   /\ (Mut = "discard_before_isr_removal" \/ (applied[n] = Len(hist) /\ n \notin View(n).isr))
///   /\ damaged' = [damaged EXCEPT ![n] = FALSE]
///   /\ log' = [log EXCEPT ![n] = << >>]
///   /\ durable' = [durable EXCEPT ![n] = 0]
///   /\ hw' = [hw EXCEPT ![n] = 0]
///   /\ cutGen' = [cutGen EXCEPT ![n] = @ + 1]
///   /\ role' = [role EXCEPT ![n] = "Unproven"]
///   /\ UNCHANGED <<damages, streamUid, hist, applied, up, localUid, localEp, pendingIsr,
///                  pendingFrom, promoStart, fencedAt, leaseAnc, floor, nodeFloor, pend, msgs,
///                  acked, readSnap, servedReads, servedAfterCut, crashes>>
/// ```
///
/// ```tla StreamPartition:tail
/// Next ==
///   \/ \E n \in Nodes : RenewLease(n)
///   \/ AdvanceGlobalFloor
///   \/ \E n \in Nodes : CatchUpNodeClock(n)
///   \/ \E c \in Nodes : PlannedMove(c)
///   \/ \E c \in Nodes : FailoverMove(c)
///   \/ \E p \in Nodes : IsrShrink(p)
///   \/ \E q, o \in Nodes : FetchRange(q, o)
///   \/ \E o, c \in Nodes : BeginIsrExpand(o, c)
///   \/ \E o, c \in Nodes : FinishIsrExpand(o, c)
///   \/ \E o \in Nodes : DestroyAndRecreate(o)
///   \/ \E n \in Nodes : ApplyMeta(n)
///   \/ \E p, c \in Nodes : \E u \in 1..2 : \E e \in 1..MaxHist : PriorAnswersFence(p, c, u, e)
///   \/ \E c \in Nodes : FenceExpiresByLease(c)
///   \/ \E c \in Nodes, P \in SUBSET Nodes : CompleteProbe(c, P)
///   \/ \E c \in Nodes : CommitEpochStart(c)
///   \/ \E o \in Nodes, v \in Vals : OwnerAppend(o, v)
///   \/ \E n \in Nodes : LocalAhseSync(n)
///   \/ \E q \in Nodes, m \in msgs : FollowerReceiveAppend(q, m)
///   \/ \E o \in Nodes, m \in msgs : OwnerReceiveAck(o, m)
///   \/ \E p \in pend : CheckLeaseForAck(p)
///   \/ \E p \in pend : SendAck(p)
///   \/ \E n \in Nodes, off \in 1..MaxLog : StartRead(n, off)
///   \/ \E n \in Nodes : FinishRead(n)
///   \/ \E n \in Nodes : CrashNode(n)
///   \/ \E n \in Nodes : RestartNode(n)
///   \/ \E n \in Nodes : ReconcileUnproven(n)
///   \/ \E n \in Nodes : RestartEpochBump(n)
///   \/ \E n \in Nodes : DamageCopy(n)
///   \/ \E n \in Nodes : RemoveLostCopy(n)
///   \/ \E n \in Nodes : DiscardDamaged(n)
///
/// Fairness ==
///   /\ \A n \in Nodes : WF_vars(ApplyMeta(n))
///   /\ \A n \in Nodes : WF_vars(CatchUpNodeClock(n))
///   \* Liveness mutant "no_restart_fair": a crashed node may stay down forever
///   /\ (Mut = "no_restart_fair" \/ \A n \in Nodes : WF_vars(RestartNode(n)))
///   /\ \A n \in Nodes : WF_vars(ReconcileUnproven(n))
///   /\ \A n \in Nodes : WF_vars(RestartEpochBump(n))
///   /\ \A p, c \in Nodes : \A u \in 1..2 : \A e \in 1..MaxHist : WF_vars(PriorAnswersFence(p, c, u, e))
///   /\ \A c \in Nodes : WF_vars(FenceExpiresByLease(c))
///   /\ \A c \in Nodes : WF_vars(\E P \in SUBSET Nodes : CompleteProbe(c, P))
///   /\ \A c \in Nodes : WF_vars(CommitEpochStart(c))
///   /\ WF_vars(AdvanceGlobalFloor)
///
/// Spec == Init /\ [][Next]_vars
///
/// LiveSpec == Spec /\ Fairness
/// ```
///
/// ```tlacfg StreamPartition:bad_cf1nolease
/// \* Known-bad mutant paired 1:1 with code_cf1 (Mut="cf1_nolease") -> MUST FAIL AckedUnderValidLease
/// SPECIFICATION Spec
///
/// CONSTANTS
///   Nodes = {1, 2}
///   CF = 1
///   Vals = {1, 2}
///   MaxLog = 2
///   MaxHist = 3
///   MaxCrash = 1
///   MaxDamage = 0
///   AllowDestroy = FALSE
///   AllowMove = TRUE
///   AllowFailover = FALSE
///   AllowIsrChange = FALSE
///   AllowLeaseClock = TRUE
///   AllowReads = TRUE
///   Mut = "cf1_nolease"
///
/// INVARIANTS
///   TypeOK
///   AckedUnderValidLease
/// ```
///
/// ```tlacfg StreamPartition:bad_commit_no_owner_check
/// \* Known-bad mutant paired 1:1 with code_move (Mut="commit_no_owner_check") -> MUST FAIL LeaseExclusion
/// SPECIFICATION Spec
///
/// CONSTANTS
///   Nodes = {1, 2, 3}
///   CF = 2
///   Vals = {1}
///   MaxLog = 0
///   MaxHist = 5
///   MaxCrash = 0
///   MaxDamage = 0
///   AllowDestroy = FALSE
///   AllowMove = TRUE
///   AllowFailover = FALSE
///   AllowIsrChange = FALSE
///   AllowLeaseClock = FALSE
///   AllowReads = FALSE
///   Mut = "commit_no_owner_check"
///
/// INVARIANTS
///   TypeOK
///   LeaseExclusion
/// ```
///
/// ```tlacfg StreamPartition:bad_discard_before_isr_removal
/// \* Known-bad mutant paired 1:1 with code_damage (Mut="discard_before_isr_removal") -> MUST FAIL AckedNeverLost
/// SPECIFICATION Spec
///
/// CONSTANTS
///   Nodes = {1, 2, 3}
///   CF = 2
///   Vals = {1}
///   MaxLog = 1
///   MaxHist = 5
///   MaxCrash = 0
///   MaxDamage = 2
///   AllowDestroy = FALSE
///   AllowMove = FALSE
///   AllowFailover = TRUE
///   AllowIsrChange = FALSE
///   AllowLeaseClock = FALSE
///   AllowReads = FALSE
///   Mut = "discard_before_isr_removal"
///
/// INVARIANTS
///   TypeOK
///   AckedNeverLost
/// ```
///
/// ```tlacfg StreamPartition:bad_expand_no_pending
/// \* Known-bad mutant paired 1:1 with code_isr (Mut="expand_no_pending") -> MUST FAIL IsrHoldsAcked
/// SPECIFICATION Spec
///
/// CONSTANTS
///   Nodes = {1, 2, 3}
///   CF = 2
///   Vals = {1}
///   MaxLog = 1
///   MaxHist = 4
///   MaxCrash = 0
///   MaxDamage = 0
///   AllowDestroy = FALSE
///   AllowMove = FALSE
///   AllowFailover = FALSE
///   AllowIsrChange = TRUE
///   AllowLeaseClock = TRUE
///   AllowReads = FALSE
///   Mut = "expand_no_pending"
///
/// INVARIANTS
///   TypeOK
///   IsrHoldsAcked
/// ```
///
/// ```tlacfg StreamPartition:bad_no_cut_check
/// \* Known-bad mutant paired 1:1 with code_failover_cut (Mut="no_cut_check") -> MUST FAIL NoStaleCutRead
/// SPECIFICATION Spec
///
/// CONSTANTS
///   Nodes = {1, 2}
///   CF = 2
///   Vals = {1}
///   MaxLog = 2
///   MaxHist = 3
///   MaxCrash = 0
///   MaxDamage = 0
///   AllowDestroy = FALSE
///   AllowMove = FALSE
///   AllowFailover = TRUE
///   AllowIsrChange = FALSE
///   AllowLeaseClock = TRUE
///   AllowReads = TRUE
///   Mut = "no_cut_check"
///
/// INVARIANTS
///   TypeOK
///   NoStaleCutRead
/// ```
///
/// ```tlacfg StreamPartition:bad_no_margin
/// \* Known-bad mutant paired 1:1 with code_isr (Mut="no_margin") -> MUST FAIL AckedUnderValidLease
/// SPECIFICATION Spec
///
/// CONSTANTS
///   Nodes = {1, 2, 3}
///   CF = 2
///   Vals = {1}
///   MaxLog = 1
///   MaxHist = 4
///   MaxCrash = 0
///   MaxDamage = 0
///   AllowDestroy = FALSE
///   AllowMove = FALSE
///   AllowFailover = FALSE
///   AllowIsrChange = TRUE
///   AllowLeaseClock = TRUE
///   AllowReads = FALSE
///   Mut = "no_margin"
///
/// INVARIANTS
///   TypeOK
///   AckedUnderValidLease
/// ```
///
/// ```tlacfg StreamPartition:bad_no_restart_bump
/// \* Known-bad liveness mutant paired 1:1 with live_cf1 (Mut="no_restart_bump": RestartEpochBump step removed); lists only RestartedOwnerReachesOwner -> MUST FAIL RestartedOwnerReachesOwner
/// SPECIFICATION LiveSpec
///
/// CONSTANTS
///   Nodes = {1, 2}
///   CF = 1
///   Vals = {1}
///   MaxLog = 0
///   MaxHist = 3
///   MaxCrash = 1
///   MaxDamage = 0
///   AllowDestroy = FALSE
///   AllowMove = TRUE
///   AllowFailover = FALSE
///   AllowIsrChange = FALSE
///   AllowLeaseClock = TRUE
///   AllowReads = FALSE
///   Mut = "no_restart_bump"
///
/// INVARIANTS
///   TypeOK
///
/// PROPERTIES
///   RestartedOwnerReachesOwner
/// ```
///
/// ```tlacfg StreamPartition:bad_no_restart_bump_live
/// \* Known-bad liveness mutant paired 1:1 with live (Mut="no_restart_bump": RestartEpochBump step removed); lists only RestartedOwnerReachesOwner -> MUST FAIL RestartedOwnerReachesOwner
/// SPECIFICATION LiveSpec
///
/// CONSTANTS
///   Nodes = {1, 2, 3}
///   CF = 2
///   Vals = {1}
///   MaxLog = 0
///   MaxHist = 3
///   MaxCrash = 1
///   MaxDamage = 0
///   AllowDestroy = FALSE
///   AllowMove = TRUE
///   AllowFailover = TRUE
///   AllowIsrChange = FALSE
///   AllowLeaseClock = TRUE
///   AllowReads = FALSE
///   Mut = "no_restart_bump"
///
/// INVARIANTS
///   TypeOK
///
/// PROPERTIES
///   RestartedOwnerReachesOwner
/// ```
///
/// ```tlacfg StreamPartition:bad_no_restart_fair
/// \* Known-bad liveness mutant paired 1:1 with live_cf1 (Mut="no_restart_fair": no weak fairness on RestartNode); lists only PromotionCompletes -> MUST FAIL PromotionCompletes
/// SPECIFICATION LiveSpec
///
/// CONSTANTS
///   Nodes = {1, 2}
///   CF = 1
///   Vals = {1}
///   MaxLog = 0
///   MaxHist = 3
///   MaxCrash = 1
///   MaxDamage = 0
///   AllowDestroy = FALSE
///   AllowMove = TRUE
///   AllowFailover = FALSE
///   AllowIsrChange = FALSE
///   AllowLeaseClock = TRUE
///   AllowReads = FALSE
///   Mut = "no_restart_fair"
///
/// INVARIANTS
///   TypeOK
///
/// PROPERTIES
///   PromotionCompletes
/// ```
///
/// ```tlacfg StreamPartition:bad_nofence
/// \* Known-bad mutant paired 1:1 with code_move (Mut="no_fence") -> MUST FAIL LeaseExclusion
/// SPECIFICATION Spec
///
/// CONSTANTS
///   Nodes = {1, 2, 3}
///   CF = 2
///   Vals = {1}
///   MaxLog = 0
///   MaxHist = 5
///   MaxCrash = 0
///   MaxDamage = 0
///   AllowDestroy = FALSE
///   AllowMove = TRUE
///   AllowFailover = FALSE
///   AllowIsrChange = FALSE
///   AllowLeaseClock = FALSE
///   AllowReads = FALSE
///   Mut = "no_fence"
///
/// INVARIANTS
///   TypeOK
///   LeaseExclusion
/// ```
///
/// ```tlacfg StreamPartition:bad_noinvr
/// \* Known-bad mutant paired 1:1 with code_crash (Mut="no_invr") -> MUST FAIL InvariantR
/// SPECIFICATION Spec
///
/// CONSTANTS
///   Nodes = {1, 2, 3}
///   CF = 2
///   Vals = {1, 2}
///   MaxLog = 1
///   MaxHist = 3
///   MaxCrash = 1
///   MaxDamage = 0
///   AllowDestroy = FALSE
///   AllowMove = FALSE
///   AllowFailover = TRUE
///   AllowIsrChange = FALSE
///   AllowLeaseClock = TRUE
///   AllowReads = TRUE
///   Mut = "no_invr"
///
/// INVARIANTS
///   TypeOK
///   InvariantR
/// ```
///
/// ```tlacfg StreamPartition:bad_noinvr_acked
/// \* Known-bad mutant paired 1:1 with code_crash (Mut="no_invr"); lists only AckedNeverLost -> MUST FAIL AckedNeverLost
/// SPECIFICATION Spec
///
/// CONSTANTS
///   Nodes = {1, 2, 3}
///   CF = 2
///   Vals = {1, 2}
///   MaxLog = 1
///   MaxHist = 3
///   MaxCrash = 1
///   MaxDamage = 0
///   AllowDestroy = FALSE
///   AllowMove = FALSE
///   AllowFailover = TRUE
///   AllowIsrChange = FALSE
///   AllowLeaseClock = TRUE
///   AllowReads = TRUE
///   Mut = "no_invr"
///
/// INVARIANTS
///   TypeOK
///
///   AckedNeverLost
/// ```
///
/// ```tlacfg StreamPartition:bad_noinvr_deep
/// \* Known-bad mutant paired 1:1 with code_crash_deep (Mut="no_invr") -> MUST FAIL InvariantR
/// SPECIFICATION Spec
///
/// CONSTANTS
///   Nodes = {1, 2, 3}
///   CF = 2
///   Vals = {1, 2}
///   MaxLog = 2
///   MaxHist = 3
///   MaxCrash = 1
///   MaxDamage = 0
///   AllowDestroy = FALSE
///   AllowMove = FALSE
///   AllowFailover = FALSE
///   AllowIsrChange = FALSE
///   AllowLeaseClock = FALSE
///   AllowReads = TRUE
///   Mut = "no_invr"
///
/// INVARIANTS
///   TypeOK
///   InvariantR
/// ```
///
/// ```tlacfg StreamPartition:bad_nolife
/// \* Known-bad mutant paired 1:1 with code_destroy (Mut="no_uid") -> MUST FAIL NoCrossLifeContamination
/// SPECIFICATION Spec
///
/// CONSTANTS
///   Nodes = {1, 2, 3}
///   CF = 2
///   Vals = {1}
///   MaxLog = 1
///   MaxHist = 3
///   MaxCrash = 0
///   MaxDamage = 0
///   AllowDestroy = TRUE
///   AllowMove = FALSE
///   AllowFailover = FALSE
///   AllowIsrChange = FALSE
///   AllowLeaseClock = TRUE
///   AllowReads = FALSE
///   Mut = "no_uid"
///
/// INVARIANTS
///   TypeOK
///   NoCrossLifeContamination
/// ```
///
/// ```tlacfg StreamPartition:bad_nonmono_ep
/// \* Known-bad mutant paired 1:1 with code_move_ep (Mut="no_mono_ep") -> MUST FAIL NonDecreasingEpochStarts
/// SPECIFICATION Spec
///
/// CONSTANTS
///   Nodes = {1, 2}
///   CF = 1
///   Vals = {1}
///   MaxLog = 1
///   MaxHist = 5
///   MaxCrash = 0
///   MaxDamage = 0
///   AllowDestroy = FALSE
///   AllowMove = TRUE
///   AllowFailover = FALSE
///   AllowIsrChange = FALSE
///   AllowLeaseClock = FALSE
///   AllowReads = FALSE
///   Mut = "no_mono_ep"
///
/// INVARIANTS
///   TypeOK
///   NonDecreasingEpochStarts
/// ```
///
/// ```tlacfg StreamPartition:bad_probe_trusts_candidate_view
/// \* Known-bad mutant paired 1:1 with code_damage (Mut="probe_trusts_candidate_view") -> MUST FAIL AckedNeverLost
/// SPECIFICATION Spec
///
/// CONSTANTS
///   Nodes = {1, 2, 3}
///   CF = 2
///   Vals = {1}
///   MaxLog = 1
///   MaxHist = 5
///   MaxCrash = 0
///   MaxDamage = 2
///   AllowDestroy = FALSE
///   AllowMove = FALSE
///   AllowFailover = TRUE
///   AllowIsrChange = FALSE
///   AllowLeaseClock = FALSE
///   AllowReads = FALSE
///   Mut = "probe_trusts_candidate_view"
///
/// INVARIANTS
///   TypeOK
///   AckedNeverLost
/// ```
///
/// ```tlacfg StreamPartition:bad_resolve_below_cf
/// \* Known-bad mutant paired 1:1 with code_damage (Mut="resolve_below_cf") -> MUST FAIL AckedAtCF
/// SPECIFICATION Spec
///
/// CONSTANTS
///   Nodes = {1, 2, 3}
///   CF = 2
///   Vals = {1}
///   MaxLog = 1
///   MaxHist = 5
///   MaxCrash = 0
///   MaxDamage = 2
///   AllowDestroy = FALSE
///   AllowMove = FALSE
///   AllowFailover = TRUE
///   AllowIsrChange = FALSE
///   AllowLeaseClock = FALSE
///   AllowReads = FALSE
///   Mut = "resolve_below_cf"
///
/// INVARIANTS
///   TypeOK
///   AckedAtCF
/// ```
///
/// ```tlacfg StreamPartition:bad_resume_from_durable
/// \* Known-bad mutant paired 1:1 with code_resume_align (Mut="resume_from_durable") -> MUST FAIL IsrHoldsAcked
/// SPECIFICATION Spec
///
/// CONSTANTS
///   Nodes = {1, 2, 3}
///   CF = 2
///   Vals = {1, 2}
///   MaxLog = 2
///   MaxHist = 3
///   MaxCrash = 0
///   MaxDamage = 0
///   AllowDestroy = FALSE
///   AllowMove = FALSE
///   AllowFailover = TRUE
///   AllowIsrChange = FALSE
///   AllowLeaseClock = FALSE
///   AllowReads = FALSE
///   Mut = "resume_from_durable"
///
/// INVARIANTS
///   TypeOK
///   IsrHoldsAcked
/// ```
///
/// ```tlacfg StreamPartition:bad_stale_append
/// \* Known-bad mutant paired 1:1 with code_failover_cut (Mut="stale_append") -> MUST FAIL IsrHoldsAcked
/// SPECIFICATION Spec
///
/// CONSTANTS
///   Nodes = {1, 2}
///   CF = 2
///   Vals = {1}
///   MaxLog = 2
///   MaxHist = 3
///   MaxCrash = 0
///   MaxDamage = 0
///   AllowDestroy = FALSE
///   AllowMove = FALSE
///   AllowFailover = TRUE
///   AllowIsrChange = FALSE
///   AllowLeaseClock = TRUE
///   AllowReads = TRUE
///   Mut = "stale_append"
///
/// INVARIANTS
///   TypeOK
///   IsrHoldsAcked
/// ```
///
/// ```tlacfg StreamPartition:bad_stale_lease_grant
/// \* Known-bad mutant paired 1:1 with code_destroy_lease (Mut="stale_lease_grant") -> MUST FAIL LeaseExclusion
/// SPECIFICATION Spec
///
/// CONSTANTS
///   Nodes = {1, 2, 3}
///   CF = 2
///   Vals = {1}
///   MaxLog = 0
///   MaxHist = 4
///   MaxCrash = 0
///   MaxDamage = 0
///   AllowDestroy = TRUE
///   AllowMove = TRUE
///   AllowFailover = FALSE
///   AllowIsrChange = FALSE
///   AllowLeaseClock = FALSE
///   AllowReads = FALSE
///   Mut = "stale_lease_grant"
///
/// INVARIANTS
///   TypeOK
///   LeaseExclusion
/// ```
///
/// ```tlacfg StreamPartition:bad_uncommitted_read
/// \* Known-bad mutant paired 1:1 with code_failover_read (Mut="uncommitted_read") -> MUST FAIL InvariantR
/// SPECIFICATION Spec
///
/// CONSTANTS
///   Nodes = {1, 2, 3}
///   CF = 2
///   Vals = {1}
///   MaxLog = 1
///   MaxHist = 3
///   MaxCrash = 0
///   MaxDamage = 0
///   AllowDestroy = FALSE
///   AllowMove = FALSE
///   AllowFailover = TRUE
///   AllowIsrChange = FALSE
///   AllowLeaseClock = TRUE
///   AllowReads = TRUE
///   Mut = "uncommitted_read"
///
/// INVARIANTS
///   TypeOK
///   InvariantR
/// ```
///
/// ```tlacfg StreamPartition:code_cf1
/// \* Passing CF=1 config (single-member ISR, AgreedPrefixLen, RestartEpochBump); clean base for bad_cf1nolease
/// SPECIFICATION Spec
///
/// CONSTANTS
///   Nodes = {1, 2}
///   CF = 1
///   Vals = {1, 2}
///   MaxLog = 2
///   MaxHist = 3
///   MaxCrash = 1
///   MaxDamage = 0
///   AllowDestroy = FALSE
///   AllowMove = TRUE
///   AllowFailover = FALSE
///   AllowIsrChange = FALSE
///   AllowLeaseClock = TRUE
///   AllowReads = TRUE
///   Mut = "none"
///
/// INVARIANTS
///   TypeOK
///   AckedNeverLost
///   AckedNeverLostSameEpoch
///   AckedUnderValidLease
///   AckedAtCF
///   LeaseExclusion
///   NoCrossLifeContamination
///   InvariantR
///   NoStaleCutRead
///   NonDecreasingEpochStarts
/// ```
///
/// ```tlacfg StreamPartition:code_crash
/// \* Passing pair base: 3-node CF=2 crash/restart + failover + lease clock InvariantR verification; two values so a re-appended offset is distinguishable; clean base for bad_noinvr
/// SPECIFICATION Spec
///
/// CONSTANTS
///   Nodes = {1, 2, 3}
///   CF = 2
///   Vals = {1, 2}
///   MaxLog = 1
///   MaxHist = 3
///   MaxCrash = 1
///   MaxDamage = 0
///   AllowDestroy = FALSE
///   AllowMove = FALSE
///   AllowFailover = TRUE
///   AllowIsrChange = FALSE
///   AllowLeaseClock = TRUE
///   AllowReads = TRUE
///   Mut = "none"
///
/// INVARIANTS
///   TypeOK
///   AckedNeverLost
///   IsrHoldsAcked
///   AckedUnderValidLease
///   AckedAtCF
///   LeaseExclusion
///   NoCrossLifeContamination
///   InvariantR
///   NoStaleCutRead
///   NonDecreasingEpochStarts
/// ```
///
/// ```tlacfg StreamPartition:code_crash_deep
/// \* Passing pair base: 3-node CF=2 crash/restart at two offsets, two values, RestartEpochBump reachable, no failover, lease clock off; clean base for bad_noinvr_deep
/// SPECIFICATION Spec
///
/// CONSTANTS
///   Nodes = {1, 2, 3}
///   CF = 2
///   Vals = {1, 2}
///   MaxLog = 2
///   MaxHist = 3
///   MaxCrash = 1
///   MaxDamage = 0
///   AllowDestroy = FALSE
///   AllowMove = FALSE
///   AllowFailover = FALSE
///   AllowIsrChange = FALSE
///   AllowLeaseClock = FALSE
///   AllowReads = TRUE
///   Mut = "none"
///
/// INVARIANTS
///   TypeOK
///   AckedNeverLost
///   IsrHoldsAcked
///   AckedUnderValidLease
///   AckedAtCF
///   LeaseExclusion
///   NoCrossLifeContamination
///   InvariantR
///   NoStaleCutRead
///   NonDecreasingEpochStarts
/// ```
///
/// ```tlacfg StreamPartition:code_damage
/// \* Passing pair base: 3-node CF=2 lost copies (MaxDamage=2) + recorded ISR removal below CF + discard after removal + failover probing any CF-sized live ISR subset; clean base for bad_discard_before_isr_removal
/// SPECIFICATION Spec
///
/// CONSTANTS
///   Nodes = {1, 2, 3}
///   CF = 2
///   Vals = {1}
///   MaxLog = 1
///   MaxHist = 5
///   MaxCrash = 0
///   MaxDamage = 2
///   AllowDestroy = FALSE
///   AllowMove = FALSE
///   AllowFailover = TRUE
///   AllowIsrChange = FALSE
///   AllowLeaseClock = FALSE
///   AllowReads = FALSE
///   Mut = "none"
///
/// INVARIANTS
///   TypeOK
///   AckedNeverLost
///   IsrHoldsAcked
///   AckedUnderValidLease
///   AckedAtCF
///   LeaseExclusion
///   NoCrossLifeContamination
///   InvariantR
///   NoStaleCutRead
///   NonDecreasingEpochStarts
/// ```
///
/// ```tlacfg StreamPartition:code_destroy
/// \* Passing pair base: 3-node CF=2 destroy/recreate cross-life isolation; clean base for bad_nolife
/// SPECIFICATION Spec
///
/// CONSTANTS
///   Nodes = {1, 2, 3}
///   CF = 2
///   Vals = {1}
///   MaxLog = 1
///   MaxHist = 3
///   MaxCrash = 0
///   MaxDamage = 0
///   AllowDestroy = TRUE
///   AllowMove = FALSE
///   AllowFailover = FALSE
///   AllowIsrChange = FALSE
///   AllowLeaseClock = TRUE
///   AllowReads = FALSE
///   Mut = "none"
///
/// INVARIANTS
///   TypeOK
///   AckedNeverLost
///   IsrHoldsAcked
///   AckedUnderValidLease
///   AckedAtCF
///   LeaseExclusion
///   NoCrossLifeContamination
///   InvariantR
///   NoStaleCutRead
///   NonDecreasingEpochStarts
/// ```
///
/// ```tlacfg StreamPartition:code_destroy_lease
/// \* Passing pair base: 3-node CF=2 destroy/recreate + move single lease-grant site; clean base for bad_stale_lease_grant
/// SPECIFICATION Spec
///
/// CONSTANTS
///   Nodes = {1, 2, 3}
///   CF = 2
///   Vals = {1}
///   MaxLog = 0
///   MaxHist = 4
///   MaxCrash = 0
///   MaxDamage = 0
///   AllowDestroy = TRUE
///   AllowMove = TRUE
///   AllowFailover = FALSE
///   AllowIsrChange = FALSE
///   AllowLeaseClock = FALSE
///   AllowReads = FALSE
///   Mut = "none"
///
/// INVARIANTS
///   TypeOK
///   AckedNeverLost
///   IsrHoldsAcked
///   AckedUnderValidLease
///   AckedAtCF
///   LeaseExclusion
///   NoCrossLifeContamination
///   InvariantR
///   NoStaleCutRead
///   NonDecreasingEpochStarts
/// ```
///
/// ```tlacfg StreamPartition:code_failover_cut
/// \* Passing pair base: 2-offset CF=2 failover + cutGeneration read fence + stale append fence; clean base for bad_no_cut_check, bad_stale_append
/// SPECIFICATION Spec
///
/// CONSTANTS
///   Nodes = {1, 2}
///   CF = 2
///   Vals = {1}
///   MaxLog = 2
///   MaxHist = 3
///   MaxCrash = 0
///   MaxDamage = 0
///   AllowDestroy = FALSE
///   AllowMove = FALSE
///   AllowFailover = TRUE
///   AllowIsrChange = FALSE
///   AllowLeaseClock = TRUE
///   AllowReads = TRUE
///   Mut = "none"
///
/// INVARIANTS
///   TypeOK
///   AckedNeverLost
///   IsrHoldsAcked
///   AckedUnderValidLease
///   AckedAtCF
///   LeaseExclusion
///   NoCrossLifeContamination
///   InvariantR
///   NoStaleCutRead
///   NonDecreasingEpochStarts
/// ```
///
/// ```tlacfg StreamPartition:code_failover_read
/// \* Passing pair base: 3-node CF=2 failover promotion + committed-prefix read gate (InvariantR); clean base for bad_uncommitted_read
/// SPECIFICATION Spec
///
/// CONSTANTS
///   Nodes = {1, 2, 3}
///   CF = 2
///   Vals = {1}
///   MaxLog = 1
///   MaxHist = 3
///   MaxCrash = 0
///   MaxDamage = 0
///   AllowDestroy = FALSE
///   AllowMove = FALSE
///   AllowFailover = TRUE
///   AllowIsrChange = FALSE
///   AllowLeaseClock = TRUE
///   AllowReads = TRUE
///   Mut = "none"
///
/// INVARIANTS
///   TypeOK
///   AckedNeverLost
///   IsrHoldsAcked
///   AckedUnderValidLease
///   AckedAtCF
///   LeaseExclusion
///   NoCrossLifeContamination
///   InvariantR
///   NoStaleCutRead
///   NonDecreasingEpochStarts
/// ```
///
/// ```tlacfg StreamPartition:code_isr
/// \* Passing pair base: 3-node CF=2 ISR shrink + two-phase pendingIsr expand + lease margin; clean base for bad_expand_no_pending, bad_no_margin
/// SPECIFICATION Spec
///
/// CONSTANTS
///   Nodes = {1, 2, 3}
///   CF = 2
///   Vals = {1}
///   MaxLog = 1
///   MaxHist = 4
///   MaxCrash = 0
///   MaxDamage = 0
///   AllowDestroy = FALSE
///   AllowMove = FALSE
///   AllowFailover = FALSE
///   AllowIsrChange = TRUE
///   AllowLeaseClock = TRUE
///   AllowReads = FALSE
///   Mut = "none"
///
/// INVARIANTS
///   TypeOK
///   AckedNeverLost
///   IsrHoldsAcked
///   AckedUnderValidLease
///   AckedAtCF
///   LeaseExclusion
///   NoCrossLifeContamination
///   InvariantR
///   NoStaleCutRead
///   NonDecreasingEpochStarts
/// ```
///
/// ```tlacfg StreamPartition:code_move
/// \* Passing pair base: 3-node CF=2 planned moves, fencing (#2981), CommitEpochStart owner CAS; clean base for bad_nofence, bad_commit_no_owner_check
/// SPECIFICATION Spec
///
/// CONSTANTS
///   Nodes = {1, 2, 3}
///   CF = 2
///   Vals = {1}
///   MaxLog = 0
///   MaxHist = 5
///   MaxCrash = 0
///   MaxDamage = 0
///   AllowDestroy = FALSE
///   AllowMove = TRUE
///   AllowFailover = FALSE
///   AllowIsrChange = FALSE
///   AllowLeaseClock = FALSE
///   AllowReads = FALSE
///   Mut = "none"
///
/// INVARIANTS
///   TypeOK
///   AckedNeverLost
///   IsrHoldsAcked
///   AckedUnderValidLease
///   AckedAtCF
///   LeaseExclusion
///   NoCrossLifeContamination
///   InvariantR
///   NoStaleCutRead
///   NonDecreasingEpochStarts
/// ```
///
/// ```tlacfg StreamPartition:code_move_ep
/// \* Passing pair base: 2-node CF=1 planned moves with append verifying NonDecreasingEpochStarts; clean base for bad_nonmono_ep
/// SPECIFICATION Spec
///
/// CONSTANTS
///   Nodes = {1, 2}
///   CF = 1
///   Vals = {1}
///   MaxLog = 1
///   MaxHist = 5
///   MaxCrash = 0
///   MaxDamage = 0
///   AllowDestroy = FALSE
///   AllowMove = TRUE
///   AllowFailover = FALSE
///   AllowIsrChange = FALSE
///   AllowLeaseClock = FALSE
///   AllowReads = FALSE
///   Mut = "none"
///
/// INVARIANTS
///   TypeOK
///   AckedNeverLost
///   AckedNeverLostSameEpoch
///   AckedUnderValidLease
///   AckedAtCF
///   LeaseExclusion
///   NoCrossLifeContamination
///   InvariantR
///   NoStaleCutRead
///   NonDecreasingEpochStarts
/// ```
///
/// ```tlacfg StreamPartition:code_resume_align
/// \* Passing pair base: 3-node CF=2 failover with divergent uncommitted follower aligned by AgreedPrefixLen; clean base for bad_resume_from_durable
/// SPECIFICATION Spec
///
/// CONSTANTS
///   Nodes = {1, 2, 3}
///   CF = 2
///   Vals = {1, 2}
///   MaxLog = 2
///   MaxHist = 3
///   MaxCrash = 0
///   MaxDamage = 0
///   AllowDestroy = FALSE
///   AllowMove = FALSE
///   AllowFailover = TRUE
///   AllowIsrChange = FALSE
///   AllowLeaseClock = FALSE
///   AllowReads = FALSE
///   Mut = "none"
///
/// INVARIANTS
///   TypeOK
///   AckedNeverLost
///   IsrHoldsAcked
///   AckedUnderValidLease
///   AckedAtCF
///   LeaseExclusion
///   NoCrossLifeContamination
///   InvariantR
///   NoStaleCutRead
///   NonDecreasingEpochStarts
/// ```
///
/// ```tlacfg StreamPartition:live
/// \* Passing liveness config (CF=2): PromotionCompletes + RestartedOwnerReachesOwner under LiveSpec
/// SPECIFICATION LiveSpec
///
/// CONSTANTS
///   Nodes = {1, 2, 3}
///   CF = 2
///   Vals = {1}
///   MaxLog = 0
///   MaxHist = 3
///   MaxCrash = 1
///   MaxDamage = 0
///   AllowDestroy = FALSE
///   AllowMove = TRUE
///   AllowFailover = TRUE
///   AllowIsrChange = FALSE
///   AllowLeaseClock = TRUE
///   AllowReads = FALSE
///   Mut = "none"
///
/// INVARIANTS
///   TypeOK
///   LeaseExclusion
///
/// PROPERTIES
///   PromotionCompletes
///   RestartedOwnerReachesOwner
/// ```
///
/// ```tlacfg StreamPartition:live_cf1
/// \* Passing liveness config (CF=1): PromotionCompletes + RestartedOwnerReachesOwner under fair RestartNode
/// SPECIFICATION LiveSpec
///
/// CONSTANTS
///   Nodes = {1, 2}
///   CF = 1
///   Vals = {1}
///   MaxLog = 0
///   MaxHist = 3
///   MaxCrash = 1
///   MaxDamage = 0
///   AllowDestroy = FALSE
///   AllowMove = TRUE
///   AllowFailover = FALSE
///   AllowIsrChange = FALSE
///   AllowLeaseClock = TRUE
///   AllowReads = FALSE
///   Mut = "none"
///
/// INVARIANTS
///   TypeOK
///   LeaseExclusion
///
/// PROPERTIES
///   PromotionCompletes
///   RestartedOwnerReachesOwner
/// ```
package org.pragmatica.aether.stream.engine;
