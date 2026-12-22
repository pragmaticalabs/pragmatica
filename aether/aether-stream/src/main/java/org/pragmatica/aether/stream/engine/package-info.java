// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
/// The per-partition stream engine: the state, events and effects of one partition on one node, and the owner's ack accounting ([AckTracker]).
/// It is model-checked as `StreamPartition`.
///
/// The TLA+ model `StreamPartition` covers one partition over its replicas: owner moves, promotion (fence, probe, commit), replication, the
/// two-phase ISR expand and its late finish, the raise of the confirmation factor, leases, bounded reads, crashes, lost copies and the promise
/// a copy keeps of what it acknowledged. It lives in doc-comment fragments. This skeleton carries the state, the helpers, `Init`, the
/// invariants, `Next`, the fairness and every action that has no code yet. The actions that have code sit on it:
/// - `OwnerReceiveAck`, `BeginIsrExpand`, `FinishIsrExpand` and `CheckLeaseForAck` on [AckTracker];
/// - `CommitEpochStart` and `CfRaise` on `PartitionMetaTransitions.isCommitEpochStart` and `isCfRaise` (`aether/slice`);
/// - `FinishRead` on `AppendLog.checkCutGeneration` (`integrations/storage`).
///
/// The fragments span three modules, so the root of the model is the repository root: `tools/tla/check.sh StreamPartition <variant> .`
/// extracts and checks one config, and `tools/tla/run.sh` runs every config with its expected verdict (`tools/tla/models.tsv`). Results are
/// bounds, not proofs: a passing config says no violation exists within its constants.
///
/// What the model fixes:
/// - Only `RenewLease`, at the live end of the metadata history, grants or extends a lease.
/// - `role` and `localEp` change only by applying partition metadata. Fencing is a separate floor, `fencedAt`, that only refuses.
/// - The committed history is defined by `epochStarts` through `AgreedPrefixLen`. A follower aligns to it in `FetchRange` and in
///   `AlignAndAck`, which also acknowledges when there is nothing to fetch.
/// - A restarted owner never resumes an epoch whose start is committed: `RestartEpochBump` gives it a fresh one.
/// - A copy whose log ends below its own promise is lost: it serves nothing, its removal from the in-sync set is committed, then it is
///   discarded and rebuilt.
/// - A copy keeps a promise, the highest offset it acknowledged and its epoch, durably and apart from its log. An in-sync copy
///   without a readable promise is lost too; outside the in-sync set a copy may take a new promise from the owner (`RenewPromise`).
/// - A finish of an expand is a proposal that may commit late or twice. It commits only at the revision it was built on.
/// - `cf` is raised only when the committed in-sync set already has the new size.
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
///           MaxCf,           \* Highest cf a CfRaise may commit; = CF disables raises
///           TrackPromise,    \* BOOLEAN: a copy keeps what it acknowledged apart from its log
///           AsyncExpand,     \* BOOLEAN: finish is an in-flight proposal, abandon exists
///           OwnHistory,      \* BOOLEAN: a copy aligns against its own applied history; the owner counts only messages
///           Mut              \* Mutant selector
///
/// ASSUME CF \in 1..Cardinality(Nodes)
/// ASSUME Mut \in {"none", "no_fence", "stale_append", "no_margin", "uncommitted_read",
///                 "no_invr", "no_cut_check", "no_uid", "cf1_nolease",
///                 "no_mono_ep", "expand_no_pending", "commit_no_owner_check",
///                 "stale_lease_grant", "resume_from_durable",
///                 "no_restart_fair", "no_restart_bump", "discard_before_isr_removal",
///                 "probe_trusts_candidate_view", "resolve_below_cf",
///                 "cf1_no_peers", "raise_ignores_isr", "finish_by_value",
///                 "abandon_in_flight", "no_abandon",
///                 "discard_forgets_promise", "missing_promise_zero", "renew_from_deposed",
///                 "finish_by_length", "promise_by_length",
///                 "ack_before_epoch_start", "no_empty_ack"}
///
/// ASSUME TrackPromise => ~AllowDestroy \* a new life resets the promise; not modelled
/// ASSUME MaxCf \in CF..Cardinality(Nodes)
///
/// ASSUME MaxDamage \in Nat
///
/// VARIABLES
///   streamUid,      \* Active StreamUid (1, 2)
///   hist,           \* Seq of PartitionMeta: [uid, owner, activeOwner, ep, isr, cf, fenceTarget, epochStarts]; the index is the revision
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
///   damages,        \* Count of DamageCopy events
///   prom,           \* n \in Nodes -> [ep, off, known]: highest acknowledged offset and its epoch, durable apart from the log
///   fins            \* Finish proposals ever submitted: [o, cand, base]; never removed, so each may commit late or twice
///
/// vars == <<streamUid, hist, applied, up, role, localUid, localEp, log, durable,
///           hw, cutGen, pendingIsr, pendingFrom, promoStart, fencedAt, leaseAnc, floor,
///           nodeFloor, pend, msgs, acked, readSnap, servedReads, servedAfterCut,
///           crashes, damaged, damages, prom, fins>>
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
/// \* The part of a promise that committed history still contains: a later epoch start cuts it, as it cuts a log
/// EffPromise(pr, es) ==
///   LET cuts == { es[k].off : k \in { j \in 1..Len(es) : es[j].ep > pr.ep } }
///   IN IF cuts = {} THEN pr.off
///      ELSE Min2(pr.off, CHOOSE x \in cuts : \A y \in cuts : x <= y)
///
/// \* How far the durable log of q follows the committed history es: a tail of a replaced epoch does not count
/// AlignedDurable(q, es) == Min2(durable[q], AgreedPrefixLen(log[q], es))
///
/// \* Ground truth, never reads Mut: the copy cannot show that it holds what it acknowledged
/// BelowPromise(n, es) == ~prom[n].known \/ AlignedDurable(n, es) < EffPromise(prom[n], es)
///
/// \* a copy aligns and acknowledges only against a history that has the start of its current epoch
/// KnowsEpochStart(q) == \/ ~OwnHistory
///                       \/ HasEpochStart(View(q), localEp[q])
///                       \/ Mut = "ack_before_epoch_start"
///
/// \* The copy's own check
/// FindsItselfLost(n, es) ==
///   /\ TrackPromise
///   /\ IF prom[n].known THEN (IF Mut = "promise_by_length" THEN durable[n] ELSE AlignedDurable(n, es)) < EffPromise(prom[n], es)
///      ELSE Mut # "missing_promise_zero"
///
/// \* Written durably before the acknowledgement of off leaves. An unreadable promise is not repaired by an acknowledgement.
/// Promised(n, ep, off, es) ==
///   IF TrackPromise /\ prom[n].known
///   THEN [prom EXCEPT ![n] = [ep |-> ep, off |-> Max2(EffPromise(@, es), off), known |-> TRUE]]
///   ELSE prom
///
/// \* Ground-truth lease validity (used by invariants & validAtCheck, NEVER reads Mut)
/// LeaseValid(n) == leaseAnc[n] > 0 /\ leaseAnc[n] >= floor
///
/// \* Holder-side guard (drift + pause margin)
/// HolderMargin == IF Mut = "no_margin" THEN 0 ELSE 1
///
/// HolderLeaseOk(n) ==
///   IF Mut = "cf1_nolease" /\ View(n).cf = 1 THEN TRUE
///   ELSE leaseAnc[n] > 0 /\ leaseAnc[n] >= nodeFloor[n] + HolderMargin
///
/// \* every other ISR member and pending replica, at any cf
/// ReqPeers(n, isr, pIsr) == IF Mut = "cf1_no_peers" /\ View(n).cf = 1 THEN {} ELSE (isr \cup pIsr) \ {n}
///
/// Init ==
///   /\ streamUid = 1
///   /\ hist = << [uid |-> 1, owner |-> 1, activeOwner |-> 1, ep |-> 1,
///                 isr |-> IF CF = 1 THEN {1} ELSE Nodes, cf |-> CF,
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
///   /\ fins = {}
///   /\ prom = [n \in Nodes |-> [ep |-> 0, off |-> 0, known |-> TRUE]]
///
/// \* All the owner knows of a candidate: an acknowledgement of this epoch
/// AckKnown(o, cand, need) ==
///   \E m \in msgs : /\ m.type = "ReplicateAck" /\ m.from = cand /\ m.to = o
///                   /\ m.uid = localUid[o] /\ m.ep = localEp[o] /\ m.off >= need
///
/// \* What the owner may count of a candidate: what it holds after aligning with the owner's epoch starts
/// Counted(o, cand) == IF Mut = "finish_by_length" THEN durable[cand] ELSE AlignedDurable(cand, View(o).epochStarts)
///
/// \* Ground truth: the nodes whose durable log holds the record of waiter p
/// HoldersOf(p) == { q \in Nodes : /\ localUid[q] = p.uid
///                                 /\ durable[q] >= p.off
///                                 /\ log[q][p.off].ep = p.ep }
///
/// Rec(o, act, e, isr, ft, es) == [uid |-> 1, owner |-> o, activeOwner |-> act, ep |-> e, isr |-> isr, cf |-> 1,
///                                 fenceTarget |-> ft, epochStarts |-> es]
///
/// E1 == [ep |-> 1, off |-> 0]
///
/// E2 == [ep |-> 2, off |-> 0]
///
/// \* A prepared start (three nodes, cf = 1, empty logs): node 2 replaced node 1 in epoch 2, node 1 is up and still believes
/// \* it is the owner, node 3 is no member and has applied nothing. ProbeDeposedStart shows that Init reaches it.
/// DeposedStart ==
///   /\ streamUid = 1
///   /\ hist = << Rec(1, 1, 1, {1}, 0, <<E1>>), Rec(1, 1, 1, {1, 2}, 0, <<E1>>),
///               Rec(2, 1, 2, {1, 2}, 1, <<E1>>), Rec(2, 2, 2, {2}, 1, <<E1, E2>>) >>
///   /\ applied = [n \in Nodes |-> IF n = 1 THEN 2 ELSE IF n = 2 THEN 4 ELSE 1]
///   /\ up = [n \in Nodes |-> TRUE]
///   /\ role = [n \in Nodes |-> IF n = 3 THEN "FollowerInSync" ELSE "Owner"]
///   /\ localUid = [n \in Nodes |-> 1]
///   /\ localEp = [n \in Nodes |-> IF n = 2 THEN 2 ELSE 1]
///   /\ log = [n \in Nodes |-> << >>]
///   /\ durable = [n \in Nodes |-> 0]
///   /\ hw = [n \in Nodes |-> 0]
///   /\ cutGen = [n \in Nodes |-> IF n = 2 THEN 1 ELSE 0]
///   /\ pendingIsr = [n \in Nodes |-> {}]
///   /\ pendingFrom = [n \in Nodes |-> [c \in Nodes |-> 0]]
///   /\ promoStart = [n \in Nodes |-> 0]
///   /\ fencedAt = [n \in Nodes |-> IF n = 3 THEN 0 ELSE 2]
///   /\ leaseAnc = [n \in Nodes |-> IF n = 1 THEN 2 ELSE 0]
///   /\ floor = 3
///   /\ nodeFloor = [n \in Nodes |-> 2]
///   /\ pend = {} /\ msgs = {} /\ acked = {}
///   /\ readSnap = [n \in Nodes |-> NoRead]
///   /\ servedReads = {} /\ servedAfterCut = FALSE
///   /\ crashes = 0 /\ damages = 0
///   /\ damaged = [n \in Nodes |-> FALSE]
///   /\ fins = {[o |-> 1, cand |-> 2, base |-> 1]}
///   /\ prom = [n \in Nodes |-> [ep |-> IF n = 2 THEN 2 ELSE 0, off |-> 0, known |-> TRUE]]
///
/// \* A later prepared start on the same path: node 2 published a record in epoch 2, node 3 acknowledged it, lost and discarded
/// \* its copy, the finish for it committed, and node 3 restarted onto its first metadata without a promise. Both faults are
/// \* spent. ProbeLateStart shows that DeposedStart reaches it.
/// LateStart ==
///   /\ streamUid = 1
///   /\ hist = << Rec(1, 1, 1, {1}, 0, <<E1>>), Rec(1, 1, 1, {1, 2}, 0, <<E1>>), Rec(2, 1, 2, {1, 2}, 1, <<E1>>),
///               Rec(2, 2, 2, {2}, 1, <<E1, E2>>), Rec(2, 2, 2, {2, 3}, 1, <<E1, E2>>) >>
///   /\ applied = [n \in Nodes |-> IF n = 1 THEN 2 ELSE IF n = 2 THEN 4 ELSE 1]
///   /\ up = [n \in Nodes |-> TRUE]
///   /\ role = [n \in Nodes |-> IF n = 3 THEN "FollowerCatchup" ELSE "Owner"]
///   /\ localUid = [n \in Nodes |-> 1]
///   /\ localEp = [n \in Nodes |-> IF n = 2 THEN 2 ELSE 1]
///   /\ log = [n \in Nodes |-> IF n = 2 THEN << [uid |-> 1, v |-> 1, ep |-> 2] >> ELSE << >>]
///   /\ durable = [n \in Nodes |-> IF n = 2 THEN 1 ELSE 0]
///   /\ hw = [n \in Nodes |-> IF n = 2 THEN 1 ELSE 0]
///   /\ cutGen = [n \in Nodes |-> n - 1]
///   /\ pendingIsr = [n \in Nodes |-> IF n = 2 THEN {3} ELSE {}]
///   /\ pendingFrom = [n \in Nodes |-> [c \in Nodes |-> IF n = 2 /\ c = 3 THEN 1 ELSE 0]]
///   /\ promoStart = [n \in Nodes |-> 0]
///   /\ fencedAt = [n \in Nodes |-> IF n = 3 THEN 0 ELSE 2]
///   /\ leaseAnc = [n \in Nodes |-> IF n = 1 THEN 2 ELSE IF n = 2 THEN 5 ELSE 0]
///   /\ floor = 3
///   /\ nodeFloor = [n \in Nodes |-> 2]
///   /\ pend = {}
///   /\ msgs = {[type |-> "ReplicateAck", uid |-> 1, ep |-> 2, from |-> 3, to |-> 2, off |-> 1]}
///   /\ acked = {[uid |-> 1, ep |-> 2, off |-> 1, v |-> 1, validAtCheck |-> TRUE, cfAtCheck |-> TRUE, copiesAtCheck |-> TRUE]}
///   /\ readSnap = [n \in Nodes |-> NoRead]
///   /\ servedReads = {} /\ servedAfterCut = FALSE
///   /\ crashes = 0 /\ damages = 2
///   /\ damaged = [n \in Nodes |-> FALSE]
///   /\ fins = {[o |-> 1, cand |-> 2, base |-> 1], [o |-> 2, cand |-> 3, base |-> 4]}
///   /\ prom = [n \in Nodes |-> IF n = 1 THEN [ep |-> 0, off |-> 0, known |-> TRUE]
///                              ELSE IF n = 2 THEN [ep |-> 2, off |-> 0, known |-> TRUE]
///                              ELSE [ep |-> 2, off |-> 1, known |-> FALSE]]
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
///         (Len(log[o]) >= a.off /\ log[o][a.off].v = a.v /\ log[o][a.off].uid = a.uid /\ log[o][a.off].ep = a.ep)
///
/// \* Every undamaged member of the current committed ISR holds every acknowledged record of
/// \* this life. A lost copy is a fault awaiting RemoveLostCopy, not a holder.
/// IsrHoldsAcked ==
///   \A a \in acked :
///     \A q \in LastMeta.isr :
///       (a.uid = LastMeta.uid /\ localUid[q] = a.uid /\ ~damaged[q]
///        /\ ~BelowPromise(q, LastMeta.epochStarts)) =>
///         (Len(log[q]) >= a.off /\ log[q][a.off].v = a.v /\ log[q][a.off].uid = a.uid /\ log[q][a.off].ep = a.ep)
///
/// AckedNeverLostSameEpoch ==
///   \A a \in acked :
///     \A o \in Nodes :
///       (CanAdmit(o) /\ localUid[o] = a.uid /\ localEp[o] = a.ep) =>
///         (Len(log[o]) >= a.off /\ log[o][a.off].v = a.v /\ log[o][a.off].uid = a.uid /\ log[o][a.off].ep = a.ep)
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
/// \* a published record had cf durable copies at that moment (the ghost is TRUE after a DamageCopy, and
/// \* for a record of a destroyed life: a replica that applied the destroy has dropped it, and nobody is owed it)
/// AckedWithCfCopies ==
///   \A a \in acked : a.copiesAtCheck
///
/// \* with IsrHoldsAcked this gives every acknowledged record cf copies, also after a raise. A lost copy may break the floor.
/// IsrAtLeastCf ==
///   damages = 0 => Cardinality(LastMeta.isr) >= LastMeta.cf
///
/// \* A copy's epoch is that of its applied metadata, never a stored one
/// LocalEpochIsApplied ==
///   \A n \in Nodes : localEp[n] = View(n).ep
///
/// \* A copy that has applied its own membership is either able to show its promise or marked lost
/// LostIsFlagged ==
///   \A n \in Nodes : (n \in View(n).isr /\ BelowPromise(n, View(n).epochStarts)) => damaged[n]
///
/// \* The Probe* operators show that a case occurs: each one listed in a config must be violated
/// ProbeDeposedStart == ~DeposedStart
///
/// \* A copy cut an old record while aligning (it acknowledged 0 in epoch 2 after a cut), then joined, and holds a published
/// \* record of epoch 2. The owner never changed, so the cut was not made by a promotion.
/// ProbeCutThenJoined ==
///   ~ \E q \in LastMeta.isr :
///       /\ \A k \in 1..Len(hist) : hist[k].owner # q
///       /\ q \notin hist[1].isr
///       /\ cutGen[q] > 0
///       /\ \E m \in msgs : m.type = "ReplicateAck" /\ m.from = q /\ m.ep = 2 /\ m.off = 0
///       /\ \E a \in acked : a.ep = 2 /\ durable[q] >= a.off
///
/// ProbeLateStart == ~LateStart
///
/// ProbeFoundItselfLost ==
///   ~ \E n \in Nodes : damaged[n] /\ damages = 1 /\ cutGen[n] >= 2
///
/// ProbeRejoinedAfterDiscard ==
///   ~ \E n \in LastMeta.isr : /\ n # LastMeta.owner /\ n \in View(n).isr /\ cutGen[n] >= 2
///                             /\ ~damaged[n] /\ prom[n].off > 0 /\ durable[n] >= prom[n].off
///
/// \* damages = 1 with every cutGen at 0 means the one fault was LosePromise (a DamageCopy raises cutGen)
/// ProbeRenewedPromise ==
///   ~ \E n \in LastMeta.isr : /\ n # LastMeta.owner /\ n \in View(n).isr /\ prom[n].known /\ ~damaged[n]
///                             /\ damages = 1 /\ \A q \in Nodes : cutGen[q] = 0
///
/// ProbeParkedAcrossRaise ==
///   ~ \E p \in pend : ~p.checked /\ role[p.owner] = "Owner" /\ View(p.owner).cf < LastMeta.cf
///
/// ProbeAckedBeforeRaise ==
///   ~ (acked # {} /\ LastMeta.cf = CF /\ Cardinality(LastMeta.isr) > CF /\ Len(hist) < MaxHist - 1)
///
/// ProbeVoidFinish ==
///   ~ \E f \in fins : role[f.o] = "Owner" /\ f.cand \in pendingIsr[f.o] /\ applied[f.o] > f.base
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
/// \* The copy holds everything the owner has, under the owner's history: nothing is left to fetch
/// CompleteOutside(o, c) ==
///   /\ o # c /\ up[o] /\ up[c] /\ role[o] = "Owner" /\ role[c] \in {"FollowerCatchup", "FollowerInSync"}
///   /\ localUid[c] = localUid[o] /\ localEp[c] = localEp[o]
///   /\ AlignedDurable(c, View(o).epochStarts) = Len(log[o])
///   /\ c \notin LastMeta.isr
///   /\ Len(hist) < MaxHist - 1
///
/// CompleteCopyJoins == \A o, c \in Nodes : CompleteOutside(o, c) ~> ~CompleteOutside(o, c)
///
/// \* Not vacuous: the case with a record of epoch 2 already held by the copy
/// ProbeCompleteInEpoch2 == ~ \E o, c \in Nodes : CompleteOutside(o, c) /\ localEp[o] = 2 /\ Len(log[o]) > 0
///
/// \* No candidate stays pending forever, whatever happened to it (MaxHist is the model's own end)
/// ExpandSettles ==
///   \A o, c \in Nodes :
///     (role[o] = "Owner" /\ c \in pendingIsr[o]) ~>
///       (role[o] # "Owner" \/ c \notin pendingIsr[o] \/ Len(hist) >= MaxHist - 1)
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
///   /\ UNCHANGED <<prom, fins, damaged, damages, streamUid, hist, applied, up, role, localUid, localEp, log,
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
///   /\ UNCHANGED <<prom, fins, damaged, damages, streamUid, hist, applied, up, role, localUid, localEp, log,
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
///                             (Mut = "cf1_nolease" /\ View(n).cf = 1) \/
///                             leaseAnc[n] >= floor + HolderMargin }
///   /\ UNCHANGED <<prom, fins, damaged, damages, streamUid, hist, applied, up, role, localUid, localEp, log,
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
///          \* fence the owner of the last COMMITTED EpochStart (activeOwner), never an uncommitted paper owner
///          fTarget == IF cand = LastMeta.activeOwner THEN 0 ELSE LastMeta.activeOwner
///          rec == [uid |-> streamUid, owner |-> cand, activeOwner |-> LastMeta.activeOwner,
///                  ep |-> newEp, isr |-> LastMeta.isr, cf |-> LastMeta.cf,
///                  fenceTarget |-> fTarget, epochStarts |-> LastMeta.epochStarts]
///      IN hist' = Append(hist, rec)
///   /\ UNCHANGED <<prom, fins, damaged, damages, streamUid, applied, up, role, localUid, localEp, log, durable,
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
///          \* fence the owner of the last COMMITTED EpochStart (activeOwner)
///          fTarget == IF cand = LastMeta.activeOwner THEN 0 ELSE LastMeta.activeOwner
///          rec == [uid |-> streamUid, owner |-> cand, activeOwner |-> LastMeta.activeOwner,
///                  ep |-> newEp, isr |-> LastMeta.isr, cf |-> LastMeta.cf,
///                  fenceTarget |-> fTarget, epochStarts |-> LastMeta.epochStarts]
///      IN hist' = Append(hist, rec)
///   /\ UNCHANGED <<prom, fins, damaged, damages, streamUid, applied, up, role, localUid, localEp, log, durable,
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
///   /\ Cardinality(LastMeta.isr) > LastMeta.cf
///   /\ LastMeta.uid = streamUid
///   /\ LET rec == [LastMeta EXCEPT !.isr = @ \ {peer}]
///      IN /\ hist' = Append(hist, rec)
///         /\ pend' = { [p EXCEPT !.reqPeers = @ \ {peer}] : p \in pend }
///   /\ UNCHANGED <<prom, fins, damaged, damages, streamUid, applied, up, role, localUid, localEp, log, durable,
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
///   /\ KnowsEpochStart(q)
///   /\ LET es         == IF OwnHistory THEN View(q).epochStarts ELSE View(o).epochStarts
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
///               /\ prom' = Promised(q, localEp[q], nextDur, es)
///               /\ role' = [role EXCEPT ![q] = IF nextDur >= hw[o] THEN "FollowerInSync" ELSE "FollowerCatchup"]
///               /\ msgs' = msgs \cup { [type |-> "ReplicateAck", uid |-> localUid[q], ep |-> localEp[q],
///                                       from |-> q, to |-> o, off |-> nextDur] }
///   /\ UNCHANGED <<fins, damaged, damages, streamUid, hist, applied, up, localUid, localEp, pendingIsr, pendingFrom,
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
///                  isr |-> IF CF = 1 THEN {newOwner} ELSE Nodes, cf |-> CF,
///                  fenceTarget |-> 0, epochStarts |-> << [ep |-> 1, off |-> 0] >>]
///      IN /\ streamUid' = u2
///         /\ hist' = Append(hist, rec)
///         /\ pend' = { p \in pend : p.uid = u2 }
///   /\ UNCHANGED <<prom, fins, damaged, damages, applied, up, role, localUid, localEp, log, durable, hw, cutGen,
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
///          lost       == ~damaged[n] /\ n \in m.isr /\ FindsItselfLost(n, m.epochStarts)
///      IN /\ applied' = [applied EXCEPT ![n] = idx]
///         /\ localUid' = [localUid EXCEPT ![n] = m.uid]
///         /\ damaged' = IF lost THEN [damaged EXCEPT ![n] = TRUE] ELSE damaged
///         /\ log' = IF uidChanged THEN [log EXCEPT ![n] = << >>] ELSE log
///         /\ durable' = IF uidChanged THEN [durable EXCEPT ![n] = 0] ELSE durable
///         /\ hw' = IF uidChanged THEN [hw EXCEPT ![n] = 0] ELSE hw
///         /\ cutGen' = IF uidChanged THEN [cutGen EXCEPT ![n] = @ + 1] ELSE cutGen
///         /\ localEp' = [localEp EXCEPT ![n] = IF uidChanged THEN m.ep ELSE Max2(@, m.ep)]
///         /\ fencedAt' = IF uidChanged THEN [fencedAt EXCEPT ![n] = 0] ELSE fencedAt
///         /\ pendingIsr' = [pendingIsr EXCEPT ![n] = IF epChanged THEN {} ELSE @ \ m.isr]
///         /\ pendingFrom' = [pendingFrom EXCEPT ![n] = [c \in Nodes |-> IF epChanged \/ c \in m.isr THEN 0 ELSE @[c]]]
///         /\ promoStart' = IF epChanged THEN [promoStart EXCEPT ![n] = 0] ELSE promoStart
///         /\ pend' = IF epChanged \/ m.owner # n THEN { p \in pend : p.owner # n } ELSE pend
///         /\ role' = [role EXCEPT ![n] =
///               IF damaged[n] \/ lost THEN "Damaged"  \* a lost copy never materializes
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
///   /\ UNCHANGED <<prom, fins, damages, streamUid, hist, up, floor, nodeFloor, msgs, acked,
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
///   /\ UNCHANGED <<prom, fins, damaged, damages, streamUid, hist, applied, up, localUid, localEp, log, durable,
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
///   /\ UNCHANGED <<prom, fins, damaged, damages, streamUid, hist, applied, up, localUid, localEp, log, durable,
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
///         /\ IF m.cf = 1 THEN probed = liveIsr
///            ELSE Cardinality(probed) >= m.cf \* Availability policy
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
///               /\ prom' = IF TrackPromise THEN [prom EXCEPT ![cand] = [ep |-> tEp, off |-> Len(bestLog), known |-> prom[cand].known]] ELSE prom
///               /\ fencedAt' = [q \in Nodes |-> IF q \in probed THEN Max2(fencedAt[q], tEp) ELSE fencedAt[q]]
///               /\ role' = [role EXCEPT ![cand] = "PromotingCommit"]
///   /\ UNCHANGED <<fins, damaged, damages, streamUid, hist, applied, up, localUid, localEp, pendingIsr,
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
///   /\ UNCHANGED <<prom, fins, damaged, damages, streamUid, hist, applied, up, role, localUid, localEp, log, hw,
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
///   /\ KnowsEpochStart(q)
///   /\ IF Mut = "stale_append" THEN
///        /\ log' = [log EXCEPT ![q] = msg.prefix]
///        /\ durable' = [durable EXCEPT ![q] = Len(msg.prefix)]
///        /\ prom' = prom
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
///              \* the message carries the epoch starts its sender had: those up to msg.ep
///              /\ prom' = Promised(q, msg.ep, nextDur, SelectSeq(LastMeta.epochStarts, LAMBDA s : s.ep <= msg.ep))
///              /\ hw' = [hw EXCEPT ![q] = nextHw]
///              /\ cutGen' = IF conflict THEN [cutGen EXCEPT ![q] = @ + 1] ELSE cutGen
///              /\ role' = [role EXCEPT ![q] = "FollowerInSync"]
///              /\ msgs' = msgs \cup { [type |-> "ReplicateAck", uid |-> msg.uid, ep |-> msg.ep,
///                                      from |-> q, to |-> msg.from, off |-> nextDur] }
///   /\ UNCHANGED <<fins, damaged, damages, streamUid, hist, applied, up, localUid, localEp, pendingIsr, pendingFrom,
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
///                             validAtCheck |-> p.validAtCheck, cfAtCheck |-> p.cfAtCheck,
///                             copiesAtCheck |-> p.copiesAtCheck] }
///   /\ pend' = pend \ {p}
///   /\ UNCHANGED <<prom, fins, damaged, damages, streamUid, hist, applied, up, role, localUid, localEp, log,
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
///   /\ UNCHANGED <<prom, fins, damaged, damages, streamUid, hist, applied, up, role, localUid, localEp, log,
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
///   /\ UNCHANGED <<prom, fins, damaged, damages, streamUid, hist, applied, localUid, localEp, durable, cutGen,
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
///   /\ UNCHANGED <<prom, fins, damaged, damages, streamUid, hist, applied, localUid, localEp, log, durable, hw,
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
///   /\ UNCHANGED <<prom, fins, damaged, damages, streamUid, hist, applied, up, localUid, localEp, log, durable,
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
///   /\ UNCHANGED <<prom, fins, damaged, damages, streamUid, applied, up, role, localUid, localEp, log, durable,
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
///   /\ UNCHANGED <<prom, fins, streamUid, hist, applied, up, localUid, localEp, pendingIsr, pendingFrom,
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
///         /\ pend' = IF Cardinality(newIsr) >= LastMeta.cf
///                    THEN { [p EXCEPT !.reqPeers = @ \ {n}] : p \in pend }
///                    ELSE pend
///   /\ UNCHANGED <<prom, fins, damaged, damages, streamUid, applied, up, role, localUid, localEp, log, durable,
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
///   /\ prom' = IF Mut = "discard_forgets_promise" THEN [prom EXCEPT ![n] = [ep |-> 0, off |-> 0, known |-> TRUE]] ELSE prom
///   /\ log' = [log EXCEPT ![n] = << >>]
///   /\ durable' = [durable EXCEPT ![n] = 0]
///   /\ hw' = [hw EXCEPT ![n] = 0]
///   /\ cutGen' = [cutGen EXCEPT ![n] = @ + 1]
///   /\ role' = [role EXCEPT ![n] = "Unproven"]
///   /\ UNCHANGED <<fins, damages, streamUid, hist, applied, up, localUid, localEp, pendingIsr,
///                  pendingFrom, promoStart, fencedAt, leaseAnc, floor, nodeFloor, pend, msgs,
///                  acked, readSnap, servedReads, servedAfterCut, crashes>>
/// ```
///
/// OwnerAppend: PENDING-CODE Wave 2: the append step of the owner. [AckTracker#register] parks the append.
///
/// ```tla StreamPartition:OwnerAppend
/// OwnerAppend(o, v) ==
///   /\ up[o]
///   /\ role[o] = "Owner"
///   /\ localEp[o] >= fencedAt[o] \* fenced owner stops admitting new appends
///   /\ HolderLeaseOk(o)
///   /\ Cardinality(View(o).isr) >= View(o).cf
///   /\ Len(log[o]) < MaxLog
///   /\ LET u       == localUid[o]
///          ep      == localEp[o]
///          prevOff == Len(log[o])
///          prevEp  == LastEpOf(log[o])
///          off     == prevOff + 1
///          rec     == [uid |-> u, v |-> v, ep |-> ep]
///          req     == ReqPeers(o, View(o).isr, pendingIsr[o])
///          targets == (View(o).isr \cup pendingIsr[o]) \ {o}
///      IN /\ log' = [log EXCEPT ![o] = Append(@, rec)]
///         /\ pend' = pend \cup { [uid |-> u, owner |-> o, ep |-> ep, off |-> off,
///                                 v |-> v, reqPeers |-> req, checked |-> FALSE,
///                                 validAtCheck |-> FALSE, cfAtCheck |-> FALSE, copiesAtCheck |-> FALSE] }
///         /\ msgs' = msgs \cup { [type |-> "ReplicateAppend", uid |-> u, ep |-> ep,
///                                 from |-> o, to |-> q, prevOff |-> prevOff,
///                                 prevEp |-> prevEp, off |-> off, rec |-> rec,
///                                 leaderHw |-> hw[o], prefix |-> log'[o]] : q \in targets }
///   /\ UNCHANGED <<prom, fins, damaged, damages, streamUid, hist, applied, up, role, localUid, localEp, durable,
///                  hw, cutGen, pendingIsr, pendingFrom, promoStart, fencedAt, leaseAnc, floor,
///                  nodeFloor, acked, readSnap, servedReads, servedAfterCut,
///                  crashes>>
/// ```
///
/// AlignAndAck: PENDING-CODE Wave 2: the follower cuts its log by its own applied epoch starts and acknowledges what is left. [AckTracker#acked] takes the offset it sends.
///
/// ```tla StreamPartition:AlignAndAck
/// \* The copy cuts its log by its own applied history and acknowledges what is left, also when there is nothing to fetch
/// AlignAndAck(q) ==
///   /\ OwnHistory /\ Mut # "no_empty_ack"
///   /\ up[q] /\ role[q] \in {"FollowerCatchup", "FollowerInSync"}
///   /\ View(q).owner # q
///   /\ KnowsEpochStart(q)
///   /\ LET es         == View(q).epochStarts
///          agreedLen  == AgreedPrefixLen(log[q], es)
///          alignedDur == Min2(durable[q], agreedLen)
///      IN /\ log' = [log EXCEPT ![q] = TruncateTo(@, agreedLen)]
///         /\ durable' = [durable EXCEPT ![q] = alignedDur]
///         /\ hw' = [hw EXCEPT ![q] = Min2(@, alignedDur)]
///         /\ cutGen' = IF agreedLen < Len(log[q]) THEN [cutGen EXCEPT ![q] = @ + 1] ELSE cutGen
///         /\ prom' = Promised(q, localEp[q], alignedDur, es)
///         /\ msgs' = msgs \cup { [type |-> "ReplicateAck", uid |-> localUid[q], ep |-> localEp[q],
///                                 from |-> q, to |-> View(q).owner, off |-> alignedDur] }
///   /\ UNCHANGED <<fins, damaged, damages, streamUid, hist, applied, up, role, localUid, localEp, pendingIsr, pendingFrom,
///                  promoStart, fencedAt, leaseAnc, floor, nodeFloor, pend,
///                  acked, readSnap, servedReads, servedAfterCut, crashes>>
/// ```
///
/// ProposeFinish: PENDING-CODE Wave 2: the owner proposes the finish of an expand, built on its applied revision. [AckTracker#mayFinishExpand] is its offset guard.
///
/// ```tla StreamPartition:ProposeFinish
/// \* the owner submits the finish built on its applied revision. Submitting again changes nothing.
/// ProposeFinish(o, cand) ==
///   /\ AllowIsrChange /\ AsyncExpand
///   /\ up[o] /\ role[o] = "Owner"
///   /\ cand \in pendingIsr[o] /\ cand \notin View(o).isr
///   /\ LET need  == Max2(hw[o], pendingFrom[o][cand])
///          \* it answers now, or an earlier acknowledgement of this epoch is enough
///          fresh == /\ ~OwnHistory
///                   /\ up[cand] /\ role[cand] \in {"FollowerCatchup", "FollowerInSync"}
///                   /\ localUid[cand] = localUid[o] /\ localEp[cand] = localEp[o]
///                   /\ Counted(o, cand) >= need
///          known == \E m \in msgs : /\ m.type = "ReplicateAck" /\ m.from = cand /\ m.to = o
///                                   /\ m.uid = localUid[o] /\ m.ep = localEp[o] /\ m.off >= need
///      IN \/ fresh /\ prom' = Promised(cand, localEp[cand], Counted(o, cand), View(o).epochStarts)
///         \/ known /\ prom' = prom
///   /\ fins' = fins \cup { [o |-> o, cand |-> cand, base |-> applied[o]] }
///   /\ UNCHANGED <<damaged, damages, streamUid, hist, applied, up, role, localUid, localEp, log, durable,
///                  hw, cutGen, pendingIsr, pendingFrom, promoStart, fencedAt, leaseAnc, floor, nodeFloor,
///                  pend, msgs, acked, readSnap, servedReads, servedAfterCut, crashes>>
/// ```
///
/// CommitFinish: PENDING-CODE Wave 2: the commit of a proposed finish, only at the revision it was built on.
///
/// ```tla StreamPartition:CommitFinish
/// \* The applier admits a finish only at the revision it was built on. The mutant compares the value instead.
/// CommitFinish(f) ==
///   /\ f \in fins
///   /\ Len(hist) < MaxHist - 1
///   /\ IF Mut = "finish_by_value" THEN hist[f.base] = LastMeta ELSE f.base = Len(hist)
///   /\ hist' = Append(hist, [LastMeta EXCEPT !.isr = @ \cup {f.cand}])
///   /\ UNCHANGED <<prom, fins, damaged, damages, streamUid, applied, up, role, localUid, localEp, log, durable,
///                  hw, cutGen, pendingIsr, pendingFrom, promoStart, fencedAt, leaseAnc, floor, nodeFloor,
///                  pend, msgs, acked, readSnap, servedReads, servedAfterCut, crashes>>
/// ```
///
/// AbandonExpand: PENDING-CODE Wave 2: the owner gives up a replica it is adding. [AckTracker] has no operation for it yet.
///
/// ```tla StreamPartition:AbandonExpand
/// \* The owner gives a candidate up: none of its finishes was built on the applied revision or a later one.
/// \* The parked appends stop waiting for it.
/// AbandonExpand(o, cand) ==
///   /\ AsyncExpand
///   /\ Mut # "no_abandon"
///   /\ up[o] /\ role[o] = "Owner"
///   /\ cand \in pendingIsr[o]
///   /\ (Mut = "abandon_in_flight" \/
///         \A f \in fins : (f.o = o /\ f.cand = cand) => applied[o] > f.base)
///   /\ pendingIsr' = [pendingIsr EXCEPT ![o] = @ \ {cand}]
///   /\ pendingFrom' = [pendingFrom EXCEPT ![o][cand] = 0]
///   /\ pend' = { IF p.owner = o THEN [p EXCEPT !.reqPeers = @ \ {cand}] ELSE p : p \in pend }
///   /\ UNCHANGED <<prom, fins, damaged, damages, streamUid, hist, applied, up, role, localUid, localEp, log, durable,
///                  hw, cutGen, promoStart, fencedAt, leaseAnc, floor, nodeFloor,
///                  msgs, acked, readSnap, servedReads, servedAfterCut, crashes>>
/// ```
///
/// LosePromise: PENDING-CODE Wave 2: a fault of the environment; the code is the check of the stored promise at boot.
///
/// ```tla StreamPartition:LosePromise
/// \* The promise becomes unreadable on a copy that does not count itself a member. On a member this is DamageCopy's case.
/// \* Noticed at boot: the copy knows no epoch of its own, only that of its applied metadata, and after a restart that
/// \* metadata may be OLDER than what it had applied before.
/// LosePromise(n) ==
///   /\ TrackPromise
///   /\ damages < MaxDamage
///   /\ up[n] /\ prom[n].known
///   /\ n \notin View(n).isr
///   /\ \E k \in 1..applied[n] :
///        LET lost == damaged[n] \/ n \in hist[k].isr
///        IN /\ applied' = [applied EXCEPT ![n] = k]
///           /\ localEp' = [localEp EXCEPT ![n] = hist[k].ep]
///           /\ damaged' = [damaged EXCEPT ![n] = lost]
///           /\ role' = [role EXCEPT ![n] = IF lost THEN "Damaged" ELSE "Unproven"]
///   /\ prom' = [prom EXCEPT ![n].known = FALSE]
///   /\ damages' = damages + 1
///   /\ readSnap' = [readSnap EXCEPT ![n] = NoRead]
///   /\ UNCHANGED <<fins, streamUid, hist, up, localUid, log, durable, hw,
///                  cutGen, pendingIsr, pendingFrom, promoStart, fencedAt, leaseAnc, floor, nodeFloor, pend, msgs,
///                  acked, servedReads, servedAfterCut, crashes>>
/// ```
///
/// RenewPromise: PENDING-CODE Wave 2: a copy outside the in-sync set, without a readable promise, takes the owner's high offset as its promise.
///
/// ```tla StreamPartition:RenewPromise
/// \* The way back: a non-member without a promise takes the owner's current high offset as its promise. Whatever it
/// \* acknowledged in this epoch is below that; what it acknowledged in earlier epochs is cut by this epoch's start.
/// \* the owner answers as for a read, unfenced and under a valid lease; a replaced owner may know less than the
/// \* copy acknowledged later. localEp IS the epoch of the applied metadata (LocalEpochIsApplied).
/// RenewPromise(q, o) ==
///   /\ TrackPromise
///   /\ ~prom[q].known
///   /\ up[q] /\ up[o] /\ q # o
///   /\ role[o] = "Owner" /\ role[q] \in {"FollowerCatchup", "FollowerInSync"}
///   /\ (Mut = "renew_from_deposed" \/ (localEp[o] >= fencedAt[o] /\ HolderLeaseOk(o)))
///   /\ localUid[q] = localUid[o] /\ localEp[q] = localEp[o]
///   /\ q \notin View(q).isr
///   /\ prom' = [prom EXCEPT ![q] = [ep |-> localEp[o], off |-> Len(log[o]), known |-> TRUE]]
///   /\ UNCHANGED <<fins, damaged, damages, streamUid, hist, applied, up, role, localUid, localEp, log, durable, hw,
///                  cutGen, pendingIsr, pendingFrom, promoStart, fencedAt, leaseAnc, floor, nodeFloor, pend, msgs,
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
///   \/ \E o, c \in Nodes : ProposeFinish(o, c)
///   \/ \E q \in Nodes : AlignAndAck(q)
///   \/ \E f \in fins : CommitFinish(f)
///   \/ \E o, c \in Nodes : AbandonExpand(o, c)
///   \/ CfRaise
///   \/ \E n \in Nodes : LosePromise(n)
///   \/ \E q, o \in Nodes : RenewPromise(q, o)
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
///   /\ WF_vars(\E f \in fins : CommitFinish(f))
///   /\ \A o, c \in Nodes : WF_vars(AbandonExpand(o, c))
///
/// Spec == Init /\ [][Next]_vars
///
/// LiveSpec == Spec /\ Fairness
///
/// \* Used with AsyncExpand = FALSE: without a timeout, AbandonExpand could undo each begin.
/// JoinSpec == /\ LiveSpec
///             /\ \A q \in Nodes : WF_vars(AlignAndAck(q))
///             /\ \A o, c \in Nodes : WF_vars(BeginIsrExpand(o, c)) /\ WF_vars(FinishIsrExpand(o, c))
///
/// SpecLate == LateStart /\ [][Next]_vars
///
/// SpecDeposed == DeposedStart /\ [][Next]_vars
/// ```
///
/// ```tlacfg StreamPartition:bad_abandon_in_flight
/// \* Known-bad mutant abandon_in_flight of code_cf_raise -> MUST FAIL IsrHoldsAcked
/// SPECIFICATION Spec
///
/// CONSTANTS
///   Nodes = {1, 2}
///   CF = 1
///   Vals = {1}
///   MaxLog = 2
///   MaxHist = 6
///   MaxCrash = 0
///   MaxDamage = 0
///   AllowDestroy = FALSE
///   AllowMove = FALSE
///   AllowFailover = FALSE
///   AllowIsrChange = TRUE
///   AllowLeaseClock = FALSE
///   AllowReads = FALSE
///   MaxCf = 2
///   TrackPromise = FALSE
///   AsyncExpand = TRUE
///   OwnHistory = FALSE
///   Mut = "abandon_in_flight"
///
/// INVARIANTS
///   TypeOK
///   IsrHoldsAcked
/// ```
///
/// ```tlacfg StreamPartition:bad_ack_before_epoch_start
/// \* Known-bad mutant ack_before_epoch_start of code_own_history_three -> MUST FAIL IsrHoldsAcked
/// SPECIFICATION Spec
///
/// CONSTANTS
///   Nodes = {1, 2, 3}
///   CF = 2
///   Vals = {1}
///   MaxLog = 1
///   MaxHist = 6
///   MaxCrash = 1
///   MaxDamage = 0
///   AllowDestroy = FALSE
///   AllowMove = FALSE
///   AllowFailover = FALSE
///   AllowIsrChange = TRUE
///   AllowLeaseClock = FALSE
///   AllowReads = FALSE
///   MaxCf = 2
///   TrackPromise = FALSE
///   AsyncExpand = FALSE
///   OwnHistory = TRUE
///   Mut = "ack_before_epoch_start"
///
/// INVARIANTS
///   TypeOK
///   IsrHoldsAcked
/// ```
///
/// ```tlacfg StreamPartition:bad_ack_before_epoch_start_raise
/// \* Known-bad mutant ack_before_epoch_start of code_own_history -> MUST FAIL AckedWithCfCopies
/// SPECIFICATION Spec
///
/// CONSTANTS
///   Nodes = {1, 2}
///   CF = 1
///   Vals = {1}
///   MaxLog = 1
///   MaxHist = 6
///   MaxCrash = 1
///   MaxDamage = 0
///   AllowDestroy = FALSE
///   AllowMove = FALSE
///   AllowFailover = TRUE
///   AllowIsrChange = TRUE
///   AllowLeaseClock = FALSE
///   AllowReads = FALSE
///   MaxCf = 2
///   TrackPromise = FALSE
///   AsyncExpand = TRUE
///   OwnHistory = TRUE
///   Mut = "ack_before_epoch_start"
///
/// INVARIANTS
///   TypeOK
///   AckedWithCfCopies
/// ```
///
/// ```tlacfg StreamPartition:bad_cf1_no_peers
/// \* Known-bad mutant cf1_no_peers of code_cf_raise -> MUST FAIL AckedWithCfCopies
/// SPECIFICATION Spec
///
/// CONSTANTS
///   Nodes = {1, 2}
///   CF = 1
///   Vals = {1}
///   MaxLog = 2
///   MaxHist = 6
///   MaxCrash = 0
///   MaxDamage = 0
///   AllowDestroy = FALSE
///   AllowMove = FALSE
///   AllowFailover = FALSE
///   AllowIsrChange = TRUE
///   AllowLeaseClock = FALSE
///   AllowReads = FALSE
///   MaxCf = 2
///   TrackPromise = FALSE
///   AsyncExpand = TRUE
///   OwnHistory = FALSE
///   Mut = "cf1_no_peers"
///
/// INVARIANTS
///   TypeOK
///   AckedWithCfCopies
/// ```
///
/// ```tlacfg StreamPartition:bad_cf1_no_peers_isr
/// \* Known-bad mutant cf1_no_peers of code_cf_raise -> MUST FAIL IsrHoldsAcked
/// SPECIFICATION Spec
///
/// CONSTANTS
///   Nodes = {1, 2}
///   CF = 1
///   Vals = {1}
///   MaxLog = 2
///   MaxHist = 6
///   MaxCrash = 0
///   MaxDamage = 0
///   AllowDestroy = FALSE
///   AllowMove = FALSE
///   AllowFailover = FALSE
///   AllowIsrChange = TRUE
///   AllowLeaseClock = FALSE
///   AllowReads = FALSE
///   MaxCf = 2
///   TrackPromise = FALSE
///   AsyncExpand = TRUE
///   OwnHistory = FALSE
///   Mut = "cf1_no_peers"
///
/// INVARIANTS
///   TypeOK
///   IsrHoldsAcked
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
///   MaxCf = 1
///   TrackPromise = FALSE
///   AsyncExpand = FALSE
///   OwnHistory = FALSE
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
///   MaxCf = 2
///   TrackPromise = FALSE
///   AsyncExpand = FALSE
///   OwnHistory = FALSE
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
///   MaxCf = 2
///   TrackPromise = FALSE
///   AsyncExpand = FALSE
///   OwnHistory = FALSE
///   Mut = "discard_before_isr_removal"
///
/// INVARIANTS
///   TypeOK
///   AckedNeverLost
/// ```
///
/// ```tlacfg StreamPartition:bad_discard_forgets_promise
/// \* Known-bad mutant discard_forgets_promise of code_discard -> MUST FAIL IsrHoldsAcked
/// SPECIFICATION Spec
///
/// CONSTANTS
///   Nodes = {1, 2}
///   CF = 1
///   Vals = {1}
///   MaxLog = 1
///   MaxHist = 6
///   MaxCrash = 0
///   MaxDamage = 1
///   AllowDestroy = FALSE
///   AllowMove = FALSE
///   AllowFailover = FALSE
///   AllowIsrChange = TRUE
///   AllowLeaseClock = FALSE
///   AllowReads = FALSE
///   MaxCf = 1
///   TrackPromise = TRUE
///   AsyncExpand = TRUE
///   OwnHistory = FALSE
///   Mut = "discard_forgets_promise"
///
/// INVARIANTS
///   TypeOK
///   IsrHoldsAcked
/// ```
///
/// ```tlacfg StreamPartition:bad_discard_forgets_promise_acked
/// \* Known-bad mutant discard_forgets_promise of code_discard_failover -> MUST FAIL AckedNeverLost
/// SPECIFICATION Spec
///
/// CONSTANTS
///   Nodes = {1, 2}
///   CF = 1
///   Vals = {1}
///   MaxLog = 1
///   MaxHist = 6
///   MaxCrash = 1
///   MaxDamage = 2
///   AllowDestroy = FALSE
///   AllowMove = FALSE
///   AllowFailover = TRUE
///   AllowIsrChange = TRUE
///   AllowLeaseClock = FALSE
///   AllowReads = FALSE
///   MaxCf = 1
///   TrackPromise = TRUE
///   AsyncExpand = TRUE
///   OwnHistory = FALSE
///   Mut = "discard_forgets_promise"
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
///   MaxCf = 2
///   TrackPromise = FALSE
///   AsyncExpand = FALSE
///   OwnHistory = FALSE
///   Mut = "expand_no_pending"
///
/// INVARIANTS
///   TypeOK
///   IsrHoldsAcked
/// ```
///
/// ```tlacfg StreamPartition:bad_finish_by_length
/// \* Known-bad mutant finish_by_length of code_isr_restart -> MUST FAIL IsrHoldsAcked
/// SPECIFICATION Spec
///
/// CONSTANTS
///   Nodes = {1, 2, 3}
///   CF = 2
///   Vals = {1}
///   MaxLog = 1
///   MaxHist = 6
///   MaxCrash = 1
///   MaxDamage = 0
///   AllowDestroy = FALSE
///   AllowMove = FALSE
///   AllowFailover = FALSE
///   AllowIsrChange = TRUE
///   AllowLeaseClock = FALSE
///   AllowReads = FALSE
///   MaxCf = 2
///   TrackPromise = FALSE
///   AsyncExpand = FALSE
///   OwnHistory = FALSE
///   Mut = "finish_by_length"
///
/// INVARIANTS
///   TypeOK
///   IsrHoldsAcked
/// ```
///
/// ```tlacfg StreamPartition:bad_finish_by_length_raise
/// \* Known-bad mutant finish_by_length of code_cf_raise_failover -> MUST FAIL AckedWithCfCopies
/// SPECIFICATION Spec
///
/// CONSTANTS
///   Nodes = {1, 2}
///   CF = 1
///   Vals = {1}
///   MaxLog = 1
///   MaxHist = 6
///   MaxCrash = 1
///   MaxDamage = 0
///   AllowDestroy = FALSE
///   AllowMove = FALSE
///   AllowFailover = TRUE
///   AllowIsrChange = TRUE
///   AllowLeaseClock = FALSE
///   AllowReads = FALSE
///   MaxCf = 2
///   TrackPromise = FALSE
///   AsyncExpand = TRUE
///   OwnHistory = FALSE
///   Mut = "finish_by_length"
///
/// INVARIANTS
///   TypeOK
///   AckedWithCfCopies
/// ```
///
/// ```tlacfg StreamPartition:bad_finish_by_value
/// \* Known-bad mutant finish_by_value of code_cf_raise -> MUST FAIL IsrHoldsAcked
/// SPECIFICATION Spec
///
/// CONSTANTS
///   Nodes = {1, 2}
///   CF = 1
///   Vals = {1}
///   MaxLog = 2
///   MaxHist = 6
///   MaxCrash = 0
///   MaxDamage = 0
///   AllowDestroy = FALSE
///   AllowMove = FALSE
///   AllowFailover = FALSE
///   AllowIsrChange = TRUE
///   AllowLeaseClock = FALSE
///   AllowReads = FALSE
///   MaxCf = 2
///   TrackPromise = FALSE
///   AsyncExpand = TRUE
///   OwnHistory = FALSE
///   Mut = "finish_by_value"
///
/// INVARIANTS
///   TypeOK
///   IsrHoldsAcked
/// ```
///
/// ```tlacfg StreamPartition:bad_missing_promise_zero
/// \* Known-bad mutant missing_promise_zero of code_discard_failover -> MUST FAIL AckedNeverLost
/// SPECIFICATION Spec
///
/// CONSTANTS
///   Nodes = {1, 2}
///   CF = 1
///   Vals = {1}
///   MaxLog = 1
///   MaxHist = 6
///   MaxCrash = 1
///   MaxDamage = 2
///   AllowDestroy = FALSE
///   AllowMove = FALSE
///   AllowFailover = TRUE
///   AllowIsrChange = TRUE
///   AllowLeaseClock = FALSE
///   AllowReads = FALSE
///   MaxCf = 1
///   TrackPromise = TRUE
///   AsyncExpand = TRUE
///   OwnHistory = FALSE
///   Mut = "missing_promise_zero"
///
/// INVARIANTS
///   TypeOK
///   AckedNeverLost
/// ```
///
/// ```tlacfg StreamPartition:bad_missing_promise_zero_flag
/// \* Known-bad mutant missing_promise_zero of code_discard_failover -> MUST FAIL LostIsFlagged
/// SPECIFICATION Spec
///
/// CONSTANTS
///   Nodes = {1, 2}
///   CF = 1
///   Vals = {1}
///   MaxLog = 1
///   MaxHist = 6
///   MaxCrash = 1
///   MaxDamage = 2
///   AllowDestroy = FALSE
///   AllowMove = FALSE
///   AllowFailover = TRUE
///   AllowIsrChange = TRUE
///   AllowLeaseClock = FALSE
///   AllowReads = FALSE
///   MaxCf = 1
///   TrackPromise = TRUE
///   AsyncExpand = TRUE
///   OwnHistory = FALSE
///   Mut = "missing_promise_zero"
///
/// INVARIANTS
///   TypeOK
///   LostIsFlagged
/// ```
///
/// ```tlacfg StreamPartition:bad_no_abandon
/// \* Known-bad mutant no_abandon of live_abandon -> MUST FAIL ExpandSettles
/// SPECIFICATION LiveSpec
///
/// CONSTANTS
///   Nodes = {1, 2}
///   CF = 1
///   Vals = {1}
///   MaxLog = 1
///   MaxHist = 4
///   MaxCrash = 1
///   MaxDamage = 0
///   AllowDestroy = FALSE
///   AllowMove = FALSE
///   AllowFailover = FALSE
///   AllowIsrChange = TRUE
///   AllowLeaseClock = FALSE
///   AllowReads = FALSE
///   MaxCf = 1
///   TrackPromise = FALSE
///   AsyncExpand = TRUE
///   OwnHistory = FALSE
///   Mut = "no_abandon"
///
/// INVARIANTS
///   TypeOK
///
/// PROPERTIES
///   ExpandSettles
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
///   MaxCf = 2
///   TrackPromise = FALSE
///   AsyncExpand = FALSE
///   OwnHistory = FALSE
///   Mut = "no_cut_check"
///
/// INVARIANTS
///   TypeOK
///   NoStaleCutRead
/// ```
///
/// ```tlacfg StreamPartition:bad_no_empty_ack
/// \* Known-bad mutant no_empty_ack of live_complete_copy_joins -> MUST FAIL CompleteCopyJoins
/// SPECIFICATION JoinSpec
///
/// CONSTANTS
///   Nodes = {1, 2}
///   CF = 1
///   Vals = {1}
///   MaxLog = 1
///   MaxHist = 5
///   MaxCrash = 1
///   MaxDamage = 0
///   AllowDestroy = FALSE
///   AllowMove = FALSE
///   AllowFailover = FALSE
///   AllowIsrChange = TRUE
///   AllowLeaseClock = FALSE
///   AllowReads = FALSE
///   MaxCf = 1
///   TrackPromise = FALSE
///   AsyncExpand = FALSE
///   OwnHistory = TRUE
///   Mut = "no_empty_ack"
///
/// INVARIANTS
///   TypeOK
///
/// PROPERTIES
///   CompleteCopyJoins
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
///   MaxCf = 2
///   TrackPromise = FALSE
///   AsyncExpand = FALSE
///   OwnHistory = FALSE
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
///   MaxCf = 1
///   TrackPromise = FALSE
///   AsyncExpand = FALSE
///   OwnHistory = FALSE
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
///   MaxCf = 2
///   TrackPromise = FALSE
///   AsyncExpand = FALSE
///   OwnHistory = FALSE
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
///   MaxCf = 1
///   TrackPromise = FALSE
///   AsyncExpand = FALSE
///   OwnHistory = FALSE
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
///   MaxCf = 2
///   TrackPromise = FALSE
///   AsyncExpand = FALSE
///   OwnHistory = FALSE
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
///   MaxCf = 2
///   TrackPromise = FALSE
///   AsyncExpand = FALSE
///   OwnHistory = FALSE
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
///   MaxCf = 2
///   TrackPromise = FALSE
///   AsyncExpand = FALSE
///   OwnHistory = FALSE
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
///   MaxCf = 2
///   TrackPromise = FALSE
///   AsyncExpand = FALSE
///   OwnHistory = FALSE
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
///   MaxCf = 2
///   TrackPromise = FALSE
///   AsyncExpand = FALSE
///   OwnHistory = FALSE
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
///   MaxCf = 1
///   TrackPromise = FALSE
///   AsyncExpand = FALSE
///   OwnHistory = FALSE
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
///   MaxCf = 2
///   TrackPromise = FALSE
///   AsyncExpand = FALSE
///   OwnHistory = FALSE
///   Mut = "probe_trusts_candidate_view"
///
/// INVARIANTS
///   TypeOK
///   AckedNeverLost
/// ```
///
/// ```tlacfg StreamPartition:bad_promise_by_length
/// \* Known-bad mutant promise_by_length of code_discard_failover -> MUST FAIL LostIsFlagged
/// SPECIFICATION Spec
///
/// CONSTANTS
///   Nodes = {1, 2}
///   CF = 1
///   Vals = {1}
///   MaxLog = 1
///   MaxHist = 6
///   MaxCrash = 1
///   MaxDamage = 2
///   AllowDestroy = FALSE
///   AllowMove = FALSE
///   AllowFailover = TRUE
///   AllowIsrChange = TRUE
///   AllowLeaseClock = FALSE
///   AllowReads = FALSE
///   MaxCf = 1
///   TrackPromise = TRUE
///   AsyncExpand = TRUE
///   OwnHistory = FALSE
///   Mut = "promise_by_length"
///
/// INVARIANTS
///   TypeOK
///   LostIsFlagged
/// ```
///
/// ```tlacfg StreamPartition:bad_raise_ignores_isr
/// \* Known-bad mutant raise_ignores_isr of code_cf_raise -> MUST FAIL IsrAtLeastCf
/// SPECIFICATION Spec
///
/// CONSTANTS
///   Nodes = {1, 2}
///   CF = 1
///   Vals = {1}
///   MaxLog = 2
///   MaxHist = 6
///   MaxCrash = 0
///   MaxDamage = 0
///   AllowDestroy = FALSE
///   AllowMove = FALSE
///   AllowFailover = FALSE
///   AllowIsrChange = TRUE
///   AllowLeaseClock = FALSE
///   AllowReads = FALSE
///   MaxCf = 2
///   TrackPromise = FALSE
///   AsyncExpand = TRUE
///   OwnHistory = FALSE
///   Mut = "raise_ignores_isr"
///
/// INVARIANTS
///   TypeOK
///   IsrAtLeastCf
/// ```
///
/// ```tlacfg StreamPartition:bad_renew_from_deposed
/// \* Known-bad mutant renew_from_deposed of code_deposed -> MUST FAIL IsrHoldsAcked
/// SPECIFICATION SpecDeposed
///
/// CONSTANTS
///   Nodes = {1, 2, 3}
///   CF = 1
///   Vals = {1}
///   MaxLog = 1
///   MaxHist = 6
///   MaxCrash = 0
///   MaxDamage = 2
///   AllowDestroy = FALSE
///   AllowMove = FALSE
///   AllowFailover = FALSE
///   AllowIsrChange = TRUE
///   AllowLeaseClock = FALSE
///   AllowReads = FALSE
///   MaxCf = 1
///   TrackPromise = TRUE
///   AsyncExpand = TRUE
///   OwnHistory = FALSE
///   Mut = "renew_from_deposed"
///
/// INVARIANTS
///   TypeOK
///   IsrHoldsAcked
/// ```
///
/// ```tlacfg StreamPartition:bad_renew_from_deposed_acked
/// \* Known-bad mutant renew_from_deposed of code_deposed_failover -> MUST FAIL AckedNeverLost
/// SPECIFICATION SpecLate
///
/// CONSTANTS
///   Nodes = {1, 2, 3}
///   CF = 1
///   Vals = {1}
///   MaxLog = 1
///   MaxHist = 7
///   MaxCrash = 1
///   MaxDamage = 2
///   AllowDestroy = FALSE
///   AllowMove = FALSE
///   AllowFailover = TRUE
///   AllowIsrChange = TRUE
///   AllowLeaseClock = FALSE
///   AllowReads = FALSE
///   MaxCf = 1
///   TrackPromise = TRUE
///   AsyncExpand = TRUE
///   OwnHistory = FALSE
///   Mut = "renew_from_deposed"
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
///   MaxCf = 2
///   TrackPromise = FALSE
///   AsyncExpand = FALSE
///   OwnHistory = FALSE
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
///   MaxCf = 2
///   TrackPromise = FALSE
///   AsyncExpand = FALSE
///   OwnHistory = FALSE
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
///   MaxCf = 2
///   TrackPromise = FALSE
///   AsyncExpand = FALSE
///   OwnHistory = FALSE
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
///   MaxCf = 2
///   TrackPromise = FALSE
///   AsyncExpand = FALSE
///   OwnHistory = FALSE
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
///   MaxCf = 2
///   TrackPromise = FALSE
///   AsyncExpand = FALSE
///   OwnHistory = FALSE
///   Mut = "uncommitted_read"
///
/// INVARIANTS
///   TypeOK
///   InvariantR
/// ```
///
/// ```tlacfg StreamPartition:code_abandon_three
/// \* Passing: 3-node expand given up while its finish may still commit
/// SPECIFICATION Spec
///
/// CONSTANTS
///   Nodes = {1, 2, 3}
///   CF = 2
///   Vals = {1}
///   MaxLog = 1
///   MaxHist = 5
///   MaxCrash = 1
///   MaxDamage = 0
///   AllowDestroy = FALSE
///   AllowMove = FALSE
///   AllowFailover = FALSE
///   AllowIsrChange = TRUE
///   AllowLeaseClock = FALSE
///   AllowReads = FALSE
///   MaxCf = 2
///   TrackPromise = FALSE
///   AsyncExpand = TRUE
///   OwnHistory = FALSE
///   Mut = "none"
///
/// INVARIANTS
///   TypeOK
///   AckedNeverLost
///   IsrHoldsAcked
///   AckedUnderValidLease
///   AckedAtCF
///   AckedWithCfCopies
///   IsrAtLeastCf
///   LostIsFlagged
///   LocalEpochIsApplied
///   LeaseExclusion
///   NoCrossLifeContamination
///   InvariantR
///   NoStaleCutRead
///   NonDecreasingEpochStarts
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
///   MaxCf = 1
///   TrackPromise = FALSE
///   AsyncExpand = FALSE
///   OwnHistory = FALSE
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
/// ```tlacfg StreamPartition:code_cf_raise
/// \* Passing: 2-node cf raise 1 to 2, finish proposals that commit late or twice, abandoned expands
/// SPECIFICATION Spec
///
/// CONSTANTS
///   Nodes = {1, 2}
///   CF = 1
///   Vals = {1}
///   MaxLog = 2
///   MaxHist = 6
///   MaxCrash = 0
///   MaxDamage = 0
///   AllowDestroy = FALSE
///   AllowMove = FALSE
///   AllowFailover = FALSE
///   AllowIsrChange = TRUE
///   AllowLeaseClock = FALSE
///   AllowReads = FALSE
///   MaxCf = 2
///   TrackPromise = FALSE
///   AsyncExpand = TRUE
///   OwnHistory = FALSE
///   Mut = "none"
///
/// INVARIANTS
///   TypeOK
///   AckedNeverLost
///   IsrHoldsAcked
///   AckedUnderValidLease
///   AckedAtCF
///   AckedWithCfCopies
///   IsrAtLeastCf
///   LostIsFlagged
///   LocalEpochIsApplied
///   LeaseExclusion
///   NoCrossLifeContamination
///   InvariantR
///   NoStaleCutRead
///   NonDecreasingEpochStarts
/// ```
///
/// ```tlacfg StreamPartition:code_cf_raise_failover
/// \* Passing: cf raise with a failover between the expand and the raise
/// SPECIFICATION Spec
///
/// CONSTANTS
///   Nodes = {1, 2}
///   CF = 1
///   Vals = {1}
///   MaxLog = 1
///   MaxHist = 6
///   MaxCrash = 1
///   MaxDamage = 0
///   AllowDestroy = FALSE
///   AllowMove = FALSE
///   AllowFailover = TRUE
///   AllowIsrChange = TRUE
///   AllowLeaseClock = FALSE
///   AllowReads = FALSE
///   MaxCf = 2
///   TrackPromise = FALSE
///   AsyncExpand = TRUE
///   OwnHistory = FALSE
///   Mut = "none"
///
/// INVARIANTS
///   TypeOK
///   AckedNeverLost
///   IsrHoldsAcked
///   AckedUnderValidLease
///   AckedAtCF
///   AckedWithCfCopies
///   IsrAtLeastCf
///   LostIsFlagged
///   LocalEpochIsApplied
///   LeaseExclusion
///   NoCrossLifeContamination
///   InvariantR
///   NoStaleCutRead
///   NonDecreasingEpochStarts
/// ```
///
/// ```tlacfg StreamPartition:code_cf_raise_three
/// \* Passing: 3-node cf raise with late finish proposals
/// SPECIFICATION Spec
///
/// CONSTANTS
///   Nodes = {1, 2, 3}
///   CF = 2
///   Vals = {1}
///   MaxLog = 1
///   MaxHist = 6
///   MaxCrash = 0
///   MaxDamage = 0
///   AllowDestroy = FALSE
///   AllowMove = FALSE
///   AllowFailover = FALSE
///   AllowIsrChange = TRUE
///   AllowLeaseClock = FALSE
///   AllowReads = FALSE
///   MaxCf = 3
///   TrackPromise = FALSE
///   AsyncExpand = TRUE
///   OwnHistory = FALSE
///   Mut = "none"
///
/// INVARIANTS
///   TypeOK
///   AckedNeverLost
///   IsrHoldsAcked
///   AckedUnderValidLease
///   AckedAtCF
///   AckedWithCfCopies
///   IsrAtLeastCf
///   LostIsFlagged
///   LocalEpochIsApplied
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
///   MaxCf = 2
///   TrackPromise = FALSE
///   AsyncExpand = FALSE
///   OwnHistory = FALSE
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
///   MaxCf = 2
///   TrackPromise = FALSE
///   AsyncExpand = FALSE
///   OwnHistory = FALSE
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
///   MaxCf = 2
///   TrackPromise = FALSE
///   AsyncExpand = FALSE
///   OwnHistory = FALSE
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
/// ```tlacfg StreamPartition:code_deposed
/// \* Passing: replaced owner that still believes it is the owner, lost promises, from the prepared start DeposedStart
/// SPECIFICATION SpecDeposed
///
/// CONSTANTS
///   Nodes = {1, 2, 3}
///   CF = 1
///   Vals = {1}
///   MaxLog = 1
///   MaxHist = 6
///   MaxCrash = 0
///   MaxDamage = 2
///   AllowDestroy = FALSE
///   AllowMove = FALSE
///   AllowFailover = FALSE
///   AllowIsrChange = TRUE
///   AllowLeaseClock = FALSE
///   AllowReads = FALSE
///   MaxCf = 1
///   TrackPromise = TRUE
///   AsyncExpand = TRUE
///   OwnHistory = FALSE
///   Mut = "none"
///
/// INVARIANTS
///   TypeOK
///   AckedNeverLost
///   IsrHoldsAcked
///   AckedUnderValidLease
///   AckedAtCF
///   AckedWithCfCopies
///   IsrAtLeastCf
///   LostIsFlagged
///   LocalEpochIsApplied
///   LeaseExclusion
///   NoCrossLifeContamination
///   InvariantR
///   NoStaleCutRead
///   NonDecreasingEpochStarts
/// ```
///
/// ```tlacfg StreamPartition:code_deposed_failover
/// \* Passing: renewed promise followed by a failover, from the prepared start LateStart
/// SPECIFICATION SpecLate
///
/// CONSTANTS
///   Nodes = {1, 2, 3}
///   CF = 1
///   Vals = {1}
///   MaxLog = 1
///   MaxHist = 7
///   MaxCrash = 1
///   MaxDamage = 2
///   AllowDestroy = FALSE
///   AllowMove = FALSE
///   AllowFailover = TRUE
///   AllowIsrChange = TRUE
///   AllowLeaseClock = FALSE
///   AllowReads = FALSE
///   MaxCf = 1
///   TrackPromise = TRUE
///   AsyncExpand = TRUE
///   OwnHistory = FALSE
///   Mut = "none"
///
/// INVARIANTS
///   TypeOK
///   AckedNeverLost
///   IsrHoldsAcked
///   AckedUnderValidLease
///   AckedAtCF
///   AckedWithCfCopies
///   IsrAtLeastCf
///   LostIsFlagged
///   LocalEpochIsApplied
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
///   MaxCf = 2
///   TrackPromise = FALSE
///   AsyncExpand = FALSE
///   OwnHistory = FALSE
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
///   MaxCf = 2
///   TrackPromise = FALSE
///   AsyncExpand = FALSE
///   OwnHistory = FALSE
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
/// ```tlacfg StreamPartition:code_discard
/// \* Passing: lost and discarded copies that keep their promise and rejoin
/// SPECIFICATION Spec
///
/// CONSTANTS
///   Nodes = {1, 2}
///   CF = 1
///   Vals = {1}
///   MaxLog = 1
///   MaxHist = 6
///   MaxCrash = 0
///   MaxDamage = 1
///   AllowDestroy = FALSE
///   AllowMove = FALSE
///   AllowFailover = FALSE
///   AllowIsrChange = TRUE
///   AllowLeaseClock = FALSE
///   AllowReads = FALSE
///   MaxCf = 1
///   TrackPromise = TRUE
///   AsyncExpand = TRUE
///   OwnHistory = FALSE
///   Mut = "none"
///
/// INVARIANTS
///   TypeOK
///   AckedNeverLost
///   IsrHoldsAcked
///   AckedUnderValidLease
///   AckedAtCF
///   AckedWithCfCopies
///   IsrAtLeastCf
///   LostIsFlagged
///   LocalEpochIsApplied
///   LeaseExclusion
///   NoCrossLifeContamination
///   InvariantR
///   NoStaleCutRead
///   NonDecreasingEpochStarts
/// ```
///
/// ```tlacfg StreamPartition:code_discard_failover
/// \* Passing: lost and discarded copies that keep their promise, with failover
/// SPECIFICATION Spec
///
/// CONSTANTS
///   Nodes = {1, 2}
///   CF = 1
///   Vals = {1}
///   MaxLog = 1
///   MaxHist = 6
///   MaxCrash = 1
///   MaxDamage = 2
///   AllowDestroy = FALSE
///   AllowMove = FALSE
///   AllowFailover = TRUE
///   AllowIsrChange = TRUE
///   AllowLeaseClock = FALSE
///   AllowReads = FALSE
///   MaxCf = 1
///   TrackPromise = TRUE
///   AsyncExpand = TRUE
///   OwnHistory = FALSE
///   Mut = "none"
///
/// INVARIANTS
///   TypeOK
///   AckedNeverLost
///   IsrHoldsAcked
///   AckedUnderValidLease
///   AckedAtCF
///   AckedWithCfCopies
///   IsrAtLeastCf
///   LostIsFlagged
///   LocalEpochIsApplied
///   LeaseExclusion
///   NoCrossLifeContamination
///   InvariantR
///   NoStaleCutRead
///   NonDecreasingEpochStarts
/// ```
///
/// ```tlacfg StreamPartition:code_discard_three
/// \* Passing: 3-node lost and discarded copies that keep their promise
/// SPECIFICATION Spec
///
/// CONSTANTS
///   Nodes = {1, 2, 3}
///   CF = 2
///   Vals = {1}
///   MaxLog = 1
///   MaxHist = 5
///   MaxCrash = 0
///   MaxDamage = 1
///   AllowDestroy = FALSE
///   AllowMove = FALSE
///   AllowFailover = FALSE
///   AllowIsrChange = TRUE
///   AllowLeaseClock = FALSE
///   AllowReads = FALSE
///   MaxCf = 2
///   TrackPromise = TRUE
///   AsyncExpand = TRUE
///   OwnHistory = FALSE
///   Mut = "none"
///
/// INVARIANTS
///   TypeOK
///   AckedNeverLost
///   IsrHoldsAcked
///   AckedUnderValidLease
///   AckedAtCF
///   AckedWithCfCopies
///   IsrAtLeastCf
///   LostIsFlagged
///   LocalEpochIsApplied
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
///   MaxCf = 2
///   TrackPromise = FALSE
///   AsyncExpand = FALSE
///   OwnHistory = FALSE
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
///   MaxCf = 2
///   TrackPromise = FALSE
///   AsyncExpand = FALSE
///   OwnHistory = FALSE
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
///   MaxCf = 2
///   TrackPromise = FALSE
///   AsyncExpand = FALSE
///   OwnHistory = FALSE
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
/// ```tlacfg StreamPartition:code_isr_restart
/// \* Passing: expand across a restart and an epoch change: only the aligned length of a candidate counts
/// SPECIFICATION Spec
///
/// CONSTANTS
///   Nodes = {1, 2, 3}
///   CF = 2
///   Vals = {1}
///   MaxLog = 1
///   MaxHist = 6
///   MaxCrash = 1
///   MaxDamage = 0
///   AllowDestroy = FALSE
///   AllowMove = FALSE
///   AllowFailover = FALSE
///   AllowIsrChange = TRUE
///   AllowLeaseClock = FALSE
///   AllowReads = FALSE
///   MaxCf = 2
///   TrackPromise = FALSE
///   AsyncExpand = FALSE
///   OwnHistory = FALSE
///   Mut = "none"
///
/// INVARIANTS
///   TypeOK
///   AckedNeverLost
///   IsrHoldsAcked
///   AckedUnderValidLease
///   AckedAtCF
///   AckedWithCfCopies
///   IsrAtLeastCf
///   LostIsFlagged
///   LocalEpochIsApplied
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
///   MaxCf = 2
///   TrackPromise = FALSE
///   AsyncExpand = FALSE
///   OwnHistory = FALSE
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
///   MaxCf = 1
///   TrackPromise = FALSE
///   AsyncExpand = FALSE
///   OwnHistory = FALSE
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
/// ```tlacfg StreamPartition:code_own_history
/// \* Passing: a copy aligns against its own applied history: 2 nodes, cf raise, failover, late finish
/// SPECIFICATION Spec
///
/// CONSTANTS
///   Nodes = {1, 2}
///   CF = 1
///   Vals = {1}
///   MaxLog = 1
///   MaxHist = 6
///   MaxCrash = 1
///   MaxDamage = 0
///   AllowDestroy = FALSE
///   AllowMove = FALSE
///   AllowFailover = TRUE
///   AllowIsrChange = TRUE
///   AllowLeaseClock = FALSE
///   AllowReads = FALSE
///   MaxCf = 2
///   TrackPromise = FALSE
///   AsyncExpand = TRUE
///   OwnHistory = TRUE
///   Mut = "none"
///
/// INVARIANTS
///   TypeOK
///   AckedNeverLost
///   IsrHoldsAcked
///   AckedUnderValidLease
///   AckedAtCF
///   AckedWithCfCopies
///   IsrAtLeastCf
///   LostIsFlagged
///   LocalEpochIsApplied
///   LeaseExclusion
///   NoCrossLifeContamination
///   InvariantR
///   NoStaleCutRead
///   NonDecreasingEpochStarts
/// ```
///
/// ```tlacfg StreamPartition:code_own_history_three
/// \* Passing: a copy aligns against its own applied history: 3 nodes CF=2, shrink, restart, expand
/// SPECIFICATION Spec
///
/// CONSTANTS
///   Nodes = {1, 2, 3}
///   CF = 2
///   Vals = {1}
///   MaxLog = 1
///   MaxHist = 6
///   MaxCrash = 1
///   MaxDamage = 0
///   AllowDestroy = FALSE
///   AllowMove = FALSE
///   AllowFailover = FALSE
///   AllowIsrChange = TRUE
///   AllowLeaseClock = FALSE
///   AllowReads = FALSE
///   MaxCf = 2
///   TrackPromise = FALSE
///   AsyncExpand = FALSE
///   OwnHistory = TRUE
///   Mut = "none"
///
/// INVARIANTS
///   TypeOK
///   AckedNeverLost
///   IsrHoldsAcked
///   AckedUnderValidLease
///   AckedAtCF
///   AckedWithCfCopies
///   IsrAtLeastCf
///   LostIsFlagged
///   LocalEpochIsApplied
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
///   MaxCf = 2
///   TrackPromise = FALSE
///   AsyncExpand = FALSE
///   OwnHistory = FALSE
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
/// ```tlacfg StreamPartition:finding_discard_then_finish
/// \* Without a kept promise (TrackPromise = FALSE) a discarded copy is finished into the in-sync set on an old acknowledgement -> MUST FAIL IsrHoldsAcked
/// SPECIFICATION Spec
///
/// CONSTANTS
///   Nodes = {1, 2}
///   CF = 1
///   Vals = {1}
///   MaxLog = 1
///   MaxHist = 6
///   MaxCrash = 0
///   MaxDamage = 1
///   AllowDestroy = FALSE
///   AllowMove = FALSE
///   AllowFailover = FALSE
///   AllowIsrChange = TRUE
///   AllowLeaseClock = FALSE
///   AllowReads = FALSE
///   MaxCf = 1
///   TrackPromise = FALSE
///   AsyncExpand = TRUE
///   OwnHistory = FALSE
///   Mut = "none"
///
/// INVARIANTS
///   TypeOK
///   IsrHoldsAcked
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
///   MaxCf = 2
///   TrackPromise = FALSE
///   AsyncExpand = FALSE
///   OwnHistory = FALSE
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
/// ```tlacfg StreamPartition:live_abandon
/// \* Passing: ExpandSettles: no candidate stays pending forever
/// SPECIFICATION LiveSpec
///
/// CONSTANTS
///   Nodes = {1, 2}
///   CF = 1
///   Vals = {1}
///   MaxLog = 1
///   MaxHist = 4
///   MaxCrash = 1
///   MaxDamage = 0
///   AllowDestroy = FALSE
///   AllowMove = FALSE
///   AllowFailover = FALSE
///   AllowIsrChange = TRUE
///   AllowLeaseClock = FALSE
///   AllowReads = FALSE
///   MaxCf = 1
///   TrackPromise = FALSE
///   AsyncExpand = TRUE
///   OwnHistory = FALSE
///   Mut = "none"
///
/// INVARIANTS
///   TypeOK
///
/// PROPERTIES
///   ExpandSettles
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
///   MaxCf = 1
///   TrackPromise = FALSE
///   AsyncExpand = FALSE
///   OwnHistory = FALSE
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
/// ```tlacfg StreamPartition:live_complete_copy_joins
/// \* Passing: CompleteCopyJoins: a copy with nothing left to fetch does not stay outside the in-sync set
/// SPECIFICATION JoinSpec
///
/// CONSTANTS
///   Nodes = {1, 2}
///   CF = 1
///   Vals = {1}
///   MaxLog = 1
///   MaxHist = 5
///   MaxCrash = 1
///   MaxDamage = 0
///   AllowDestroy = FALSE
///   AllowMove = FALSE
///   AllowFailover = FALSE
///   AllowIsrChange = TRUE
///   AllowLeaseClock = FALSE
///   AllowReads = FALSE
///   MaxCf = 1
///   TrackPromise = FALSE
///   AsyncExpand = FALSE
///   OwnHistory = TRUE
///   Mut = "none"
///
/// INVARIANTS
///   TypeOK
///
/// PROPERTIES
///   CompleteCopyJoins
/// ```
///
/// ```tlacfg StreamPartition:reach_acked_before_raise
/// \* Reachability: an append is published before the cf raise -> MUST FAIL ProbeAckedBeforeRaise
/// SPECIFICATION Spec
///
/// CONSTANTS
///   Nodes = {1, 2}
///   CF = 1
///   Vals = {1}
///   MaxLog = 2
///   MaxHist = 6
///   MaxCrash = 0
///   MaxDamage = 0
///   AllowDestroy = FALSE
///   AllowMove = FALSE
///   AllowFailover = FALSE
///   AllowIsrChange = TRUE
///   AllowLeaseClock = FALSE
///   AllowReads = FALSE
///   MaxCf = 2
///   TrackPromise = FALSE
///   AsyncExpand = TRUE
///   OwnHistory = FALSE
///   Mut = "none"
///
/// INVARIANTS
///   TypeOK
///   ProbeAckedBeforeRaise
/// ```
///
/// ```tlacfg StreamPartition:reach_complete_in_epoch2
/// \* Reachability: a complete copy with a record is outside the in-sync set in epoch 2 -> MUST FAIL ProbeCompleteInEpoch2
/// SPECIFICATION Spec
///
/// CONSTANTS
///   Nodes = {1, 2}
///   CF = 1
///   Vals = {1}
///   MaxLog = 1
///   MaxHist = 5
///   MaxCrash = 1
///   MaxDamage = 0
///   AllowDestroy = FALSE
///   AllowMove = FALSE
///   AllowFailover = FALSE
///   AllowIsrChange = TRUE
///   AllowLeaseClock = FALSE
///   AllowReads = FALSE
///   MaxCf = 1
///   TrackPromise = FALSE
///   AsyncExpand = FALSE
///   OwnHistory = TRUE
///   Mut = "none"
///
/// INVARIANTS
///   TypeOK
///   ProbeCompleteInEpoch2
/// ```
///
/// ```tlacfg StreamPartition:reach_cut_then_joined
/// \* Reachability: a copy cuts an old record, joins, and holds a published one -> MUST FAIL ProbeCutThenJoined
/// SPECIFICATION Spec
///
/// CONSTANTS
///   Nodes = {1, 2}
///   CF = 1
///   Vals = {1}
///   MaxLog = 1
///   MaxHist = 6
///   MaxCrash = 1
///   MaxDamage = 0
///   AllowDestroy = FALSE
///   AllowMove = FALSE
///   AllowFailover = TRUE
///   AllowIsrChange = TRUE
///   AllowLeaseClock = FALSE
///   AllowReads = FALSE
///   MaxCf = 2
///   TrackPromise = FALSE
///   AsyncExpand = TRUE
///   OwnHistory = TRUE
///   Mut = "none"
///
/// INVARIANTS
///   TypeOK
///   ProbeCutThenJoined
/// ```
///
/// ```tlacfg StreamPartition:reach_deposed_start
/// \* Reachability: Init reaches the prepared start DeposedStart -> MUST FAIL ProbeDeposedStart
/// SPECIFICATION Spec
///
/// CONSTANTS
///   Nodes = {1, 2, 3}
///   CF = 1
///   Vals = {1}
///   MaxLog = 0
///   MaxHist = 5
///   MaxCrash = 0
///   MaxDamage = 0
///   AllowDestroy = FALSE
///   AllowMove = FALSE
///   AllowFailover = TRUE
///   AllowIsrChange = TRUE
///   AllowLeaseClock = TRUE
///   AllowReads = FALSE
///   MaxCf = 1
///   TrackPromise = TRUE
///   AsyncExpand = TRUE
///   OwnHistory = FALSE
///   Mut = "none"
///
/// INVARIANTS
///   TypeOK
///   ProbeDeposedStart
/// ```
///
/// ```tlacfg StreamPartition:reach_found_itself_lost
/// \* Reachability: a discarded copy finds itself below its promise -> MUST FAIL ProbeFoundItselfLost
/// SPECIFICATION Spec
///
/// CONSTANTS
///   Nodes = {1, 2}
///   CF = 1
///   Vals = {1}
///   MaxLog = 1
///   MaxHist = 6
///   MaxCrash = 0
///   MaxDamage = 1
///   AllowDestroy = FALSE
///   AllowMove = FALSE
///   AllowFailover = FALSE
///   AllowIsrChange = TRUE
///   AllowLeaseClock = FALSE
///   AllowReads = FALSE
///   MaxCf = 1
///   TrackPromise = TRUE
///   AsyncExpand = TRUE
///   OwnHistory = FALSE
///   Mut = "none"
///
/// INVARIANTS
///   TypeOK
///   ProbeFoundItselfLost
/// ```
///
/// ```tlacfg StreamPartition:reach_late_start
/// \* Reachability: DeposedStart reaches the prepared start LateStart -> MUST FAIL ProbeLateStart
/// SPECIFICATION SpecDeposed
///
/// CONSTANTS
///   Nodes = {1, 2, 3}
///   CF = 1
///   Vals = {1}
///   MaxLog = 1
///   MaxHist = 6
///   MaxCrash = 0
///   MaxDamage = 2
///   AllowDestroy = FALSE
///   AllowMove = FALSE
///   AllowFailover = FALSE
///   AllowIsrChange = TRUE
///   AllowLeaseClock = FALSE
///   AllowReads = FALSE
///   MaxCf = 1
///   TrackPromise = TRUE
///   AsyncExpand = TRUE
///   OwnHistory = FALSE
///   Mut = "none"
///
/// INVARIANTS
///   TypeOK
///   ProbeLateStart
/// ```
///
/// ```tlacfg StreamPartition:reach_parked_across_raise
/// \* Reachability: an append is parked while cf is raised -> MUST FAIL ProbeParkedAcrossRaise
/// SPECIFICATION Spec
///
/// CONSTANTS
///   Nodes = {1, 2}
///   CF = 1
///   Vals = {1}
///   MaxLog = 2
///   MaxHist = 6
///   MaxCrash = 0
///   MaxDamage = 0
///   AllowDestroy = FALSE
///   AllowMove = FALSE
///   AllowFailover = FALSE
///   AllowIsrChange = TRUE
///   AllowLeaseClock = FALSE
///   AllowReads = FALSE
///   MaxCf = 2
///   TrackPromise = FALSE
///   AsyncExpand = TRUE
///   OwnHistory = FALSE
///   Mut = "none"
///
/// INVARIANTS
///   TypeOK
///   ProbeParkedAcrossRaise
/// ```
///
/// ```tlacfg StreamPartition:reach_rejoined_after_discard
/// \* Reachability: a discarded copy rejoins the in-sync set -> MUST FAIL ProbeRejoinedAfterDiscard
/// SPECIFICATION Spec
///
/// CONSTANTS
///   Nodes = {1, 2}
///   CF = 1
///   Vals = {1}
///   MaxLog = 1
///   MaxHist = 6
///   MaxCrash = 0
///   MaxDamage = 1
///   AllowDestroy = FALSE
///   AllowMove = FALSE
///   AllowFailover = FALSE
///   AllowIsrChange = TRUE
///   AllowLeaseClock = FALSE
///   AllowReads = FALSE
///   MaxCf = 1
///   TrackPromise = TRUE
///   AsyncExpand = TRUE
///   OwnHistory = FALSE
///   Mut = "none"
///
/// INVARIANTS
///   TypeOK
///   ProbeRejoinedAfterDiscard
/// ```
///
/// ```tlacfg StreamPartition:reach_renewed_promise
/// \* Reachability: a copy rejoins on a renewed promise -> MUST FAIL ProbeRenewedPromise
/// SPECIFICATION Spec
///
/// CONSTANTS
///   Nodes = {1, 2}
///   CF = 1
///   Vals = {1}
///   MaxLog = 1
///   MaxHist = 6
///   MaxCrash = 0
///   MaxDamage = 1
///   AllowDestroy = FALSE
///   AllowMove = FALSE
///   AllowFailover = FALSE
///   AllowIsrChange = TRUE
///   AllowLeaseClock = FALSE
///   AllowReads = FALSE
///   MaxCf = 1
///   TrackPromise = TRUE
///   AsyncExpand = TRUE
///   OwnHistory = FALSE
///   Mut = "none"
///
/// INVARIANTS
///   TypeOK
///   ProbeRenewedPromise
/// ```
///
/// ```tlacfg StreamPartition:reach_void_finish
/// \* Reachability: a proposed finish becomes void because the owner applied a later revision -> MUST FAIL ProbeVoidFinish
/// SPECIFICATION Spec
///
/// CONSTANTS
///   Nodes = {1, 2}
///   CF = 1
///   Vals = {1}
///   MaxLog = 2
///   MaxHist = 6
///   MaxCrash = 0
///   MaxDamage = 0
///   AllowDestroy = FALSE
///   AllowMove = FALSE
///   AllowFailover = FALSE
///   AllowIsrChange = TRUE
///   AllowLeaseClock = FALSE
///   AllowReads = FALSE
///   MaxCf = 2
///   TrackPromise = FALSE
///   AsyncExpand = TRUE
///   OwnHistory = FALSE
///   Mut = "none"
///
/// INVARIANTS
///   TypeOK
///   ProbeVoidFinish
/// ```
package org.pragmatica.aether.stream.engine;
