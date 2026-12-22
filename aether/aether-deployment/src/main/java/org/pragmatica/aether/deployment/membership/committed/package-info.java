// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
/// Committed membership (#3944): a node's lifecycle is one committed record per NodeId (membership.md §7.2.1 and its
/// implementation amendments A-1..A-4), and the leader moves it with the pure step [NodeLifecycle] over [MembershipState].
///
/// The TLA+ model `CommittedMembership` lives in doc-comment fragments, verbatim from the accepted model
/// (`oss/internal/membership-redesign-tla/CommittedMembership.tla`, md5 4b2c07bc05ccca5f97825dbc6bf752db, Round 012 synced
/// to amendment A-6) and its 17 configs plus the reduced exhaustive companion `code_leader_fence_d1` (C-L5B-4).
/// This skeleton carries the constants, the 44 variables, the helpers, `Init`, `Next`, the fairness conditions,
/// every invariant and property, and every action that has no code in this package, each marked with what implements it;
/// every coded action sits on the method of [NodeLifecycle] that implements it. The extracted module equals the accepted
/// one modulo comments, whitespace and the order of its definitions (the extractor assembles head, actions by source
/// position, then tail). `tools/tla/check.sh CommittedMembership <variant> aether/aether-deployment/src/main/java` extracts
/// and checks one config; `tools/tla/run.sh` runs all 18 with their expected verdicts (`tools/tla/models.tsv`). Results are
/// bounds, not proofs: a passing config says no violation exists within its constants.
///
/// Markers on the actions without code here:
/// - `PENDING-CODE Wave 2`: provisioning, reap and termination, proposed by `TopologySlice` (plan Q2).
/// - genesis (`LeaderGenesisAttempt`, `NodeVoteGenesis`): coded, GenesisMode full; S7 pruning (`any`) deferred per Q4 (a). `LeaderGenesisAttempt` is
///   [NodeLifecycle#genesisAttempt]; `NodeVoteGenesis` is Rabia's epoch-0 install (no message, no KV write; C-W1-GENESIS, #4268).
/// - `NO-CODE`: an action the implementation never takes (Q3, amendment A-2: NodeIds are never reused), or one an existing
///   KVStore arm realises. Code that never takes a model action has a subset of the model's behaviours, so every safety
///   invariant checked on the model still holds for it.
/// - `ENVIRONMENT`: the world the code reacts to; no code.
///
/// Representation (how the code keeps the leader-side variables; [MembershipState]):
/// - `rec[n] = EmptyRecord` is a NodeId with no record. A record is never deleted (A-2: FREED is a tombstone).
/// - `leaderPins[leader]` is `MembershipState.commanded`; entries of other leaders are never read (`ActiveCommanded` reads
///   only `leaderPins[leader]`, and every activation overwrites the new leader's entry whole).
/// - `nextBoot[n]` is the boot token the admitted process offers; a NodeId is admitted once (A-2), so it is fresh.
/// - `nodeLease`, `kvOwned` and every write to `msgs` are [Effect]s, committed with the record in one transaction.
/// - `genesisIncarnations`, `ringWriteHist`, `ringReadHist` are ghosts; `providerKeys`, `effectiveCreates`, `providerLive`
///   belong to the cloud provider. None has code.
///
/// ```tla CommittedMembership:head
/// (*
///  * Pre-GA Redesigned Membership, Per-Ring INV-L1 Drain, CTO INV-P Pin Projection,
///  * Node-Side Quorum Monitor & Single-Row NodePhase Lifecycle (Round 007).
///  *
///  * Architecture — Strict 2-Side + 1-Channel Separation (Owner Ruling 2026-12-14):
///  *   - Every action in Next is tagged either `\* SIDE: leader` or `\* SIDE: node`.
///  *   - `\* SIDE: leader` actions read and write ONLY `leaderVars` plus `msgs`.
///  *   - `\* SIDE: node` actions read and write ONLY `nodeVars` of a single node plus `msgs`.
///  *   - Zero cross-side reads, zero cross-side writes, zero ghost reads, zero cross-process node steps.
///  *   - Zero sender message recall; every point-to-point message (incl. PushReq) is addressed and
///  *     consumed only by its addressee on receipt.
///  *   - Serving is decided strictly from delivered Heartbeat ballots (RecordUpdate carries no quorum proof).
///  *   - Termination is observed from the stopped node process (FreedHasNoLiveInstance checks ~procAlive[n]).
///  *   - Clean specification only (no mutant switches); independent mutants live untouched in `independent/`.
///  *
///  * Companion specification: oss/internal/membership.md (Round 007).
///  *)
///
/// EXTENDS Integers, Sequences, FiniteSets, TLC
///
/// CONSTANTS
///     Nodes,                  \* Finite set of node IDs, e.g., {1, 2, 3} or {1, 2, 3, 4}
///     Rings,                  \* Finite set of storage ring IDs, e.g., {1} or {1, 2}
///     RingAssign,             \* Function [Nodes -> Rings] mapping each node to its single ring
///     MaxEpoch,               \* Upper bound on per-record monotonic recordEpoch
///     MaxTerm,                \* Upper bound on leader term
///     MaxBoot,                \* Upper bound on per-node bootToken (2 exercises rejoin new-life fence)
///     MaxDrainSeq,            \* Upper bound on per-ring drain sequence
///     MaxSlot,                \* Upper bound on heartbeat slot counter
///     QuorumTimeout,          \* Consecutive node-side ticks without majority ballots before halt
///     GenesisMode,            \* "full": Nodes only; "two": {1,2} only (leaves 3 NONE); "any": any majority
///     AllowDrain,             \* Enable planned per-ring draining (COMMANDED & MOVEMENT)
///     AllowCancel,            \* Enable queued non-head drain cancellation
///     AllowTimeout,           \* Enable head drain timeout + lease-window fence promotion
///     AllowAtRiskReport,      \* Enable node-reported AT_RISK on unacked push
///     AllowCrash,             \* Enable node crash + PeerDeadNotice (CTO INV-P F2 + NoLastCopyLoss)
///     AllowUnplanned,         \* Enable unplanned failure departure (ACTIVE/ADMITTED/queued -> DEPARTED)
///     AllowLeaderChange,      \* Enable leader failover + stagedTx (CTO INV-P F1 + RecordTermMonotonic)
///     AllowReplace,           \* Enable provisioning + make-before-break replacement + reap/rejoin lifecycle
///     AllowKvEffects,         \* Enable node lease renewal + persistent KV external effect ownership
///     AllowLinkCut,           \* Enable per-node asymmetric QUIC link cut/heal + quorum monitor
///     AllowMinorityBallot     \* Enable minority-ballot heartbeats to test node-side ballot rejection
///
/// (* ========================================================================
///  * STATE VARIABLES — STRICT TWO-SIDE PARTITION + ONE MESSAGE CHANNEL
///  * Exact match with independent/side-check.py SIDE_TABLE (44 variables).
///  * ======================================================================== *)
///
/// \* --- LEADER SIDE (`\* SIDE: leader` reads/writes ONLY these + msgs) ---
/// VARIABLES
///     genesisCommitted,       \* BOOLEAN: epoch 0 committed
///     genesisIncarnations,    \* GHOST: SUBSET (SUBSET Nodes) committed epoch-0 incarnations
///     rec,                    \* [Nodes -> NodeRecord]: committed single-row lifecycle records
///     deadLives,              \* SUBSET (Nodes \X (1..MaxBoot)): committed/reported Dead (node, boot) lives
///     leader,                 \* Nodes \cup {0}: current active leader
///     leaderTerm,             \* 0..MaxTerm: monotonic leader term
///     leaderPins,             \* [Nodes -> [Rings -> SUBSET (Nodes \X (1..MaxBoot))]]: per-leader drain pins (INV-P)
///     ringFenceHolder,        \* [Rings -> FenceRecord]: awaiting push-lease expiry after head timeout
///     stagedTx,               \* StagedTx \cup {NoTx}: in-flight leader tx for term-fence verification
///     nodeLease,              \* [Nodes -> BOOLEAN]: committed KV NodeLeaseKey presence
///     kvOwned,                \* [Nodes -> BOOLEAN]: persistent KV effect owned by node (cleared on DEPARTED)
///     nextBoot,               \* [Nodes -> 1..(MaxBoot + 1)]: next fresh bootToken per node
///     nextDrainSeq,           \* [Rings -> 1..(MaxDrainSeq + 1)]: next per-ring monotonic drainSeq
///     ringEpoch,              \* [Rings -> Nat]: monotonic committed ring epoch per ring
///     ringWriteHist,          \* GHOST: [Rings -> Seq(SUBSET Nodes)] committed write-view history (ACTIVE only)
///     ringReadHist,           \* GHOST: [Rings -> Seq(SUBSET Nodes)] committed read-view history (ACTIVE \cup DRAINING)
///     committedSlot,          \* 0..MaxSlot: monotonic committed heartbeat slot
///     providerKeys,           \* ENV: SUBSET (Nodes \X (1..MaxEpoch)) idempotency keys seen by cloud provider
///     effectiveCreates,       \* GHOST + ENV: [Nodes -> 0..MaxEpoch] cloud instances created per node
///     providerLive,           \* UNUSED (retained only for SIDE_TABLE compatibility; never read by actions or invariants)
///     replicaReported         \* [Nodes -> BOOLEAN]: leader knowledge from ReplicaReadyReport messages
///
/// \* --- NODE SIDE (`\* SIDE: node` reads/writes ONLY a single node's vars + msgs) ---
/// VARIABLES
///     genesisVotes,           \* [Nodes -> SUBSET Nodes]: per-seed durable local epoch-0 vote (spec §7.1)
///     procAlive,              \* [Nodes -> BOOLEAN]: node process / cloud VM instance is running
///     procCrashed,            \* [Nodes -> BOOLEAN]: node process crashed or terminated
///     procServing,            \* [Nodes -> BOOLEAN]: node is actively serving requests
///     procLinkCut,            \* [Nodes -> BOOLEAN]: node QUIC link asymmetrically cut from quorum
///     procBoot,               \* [Nodes -> 0..MaxBoot]: node local bootToken
///     procAppliedEp,          \* [Nodes -> 0..MaxEpoch]: highest locally applied recordEpoch
///     procPhase,              \* [Nodes -> Phases]: node locally applied phase
///     procDrainSeq,           \* [Nodes -> 0..MaxDrainSeq]: node locally applied drainSeq
///     procRingEpoch,          \* [Nodes -> Nat]: node locally applied ringEpoch
///     procWriteView,          \* [Nodes -> SUBSET Nodes]: node locally applied DHT write view
///     procReadView,           \* [Nodes -> SUBSET Nodes]: node locally applied DHT read view
///     procPushing,            \* [Nodes -> BOOLEAN]: node is currently pushing drain data
///     procExpiredSeq,         \* [Nodes -> 0..MaxDrainSeq]: local monotonic push-lease expiry fence
///     procAcceptedSeq,        \* [Nodes -> 0..MaxDrainSeq]: receiver-side monotonic drainSeq ratchet
///     procHasCopy,            \* [Nodes -> BOOLEAN]: node physically holds a replica copy for its ring
///     ringHadCopy,            \* GHOST: [Rings -> SUBSET (Nodes \X Nat)] un-handed-off copy-holding lives (M-3)
///     crashDroppedCopy,       \* GHOST: [Rings -> SUBSET (Nodes \X Nat)] lives that crashed holding a copy (M-3)
///     procLastBallotSlot,     \* [Nodes -> 0..MaxSlot]: highest ballot slot observed by node
///     procObservedVoters,     \* [Nodes -> SUBSET Nodes]: committed voter set from last observed ballot
///     procObservedBallots,    \* [Nodes -> SUBSET Nodes]: voter ballots received in last observed round
///     procNoProgressTicks     \* [Nodes -> 0..QuorumTimeout]: consecutive ticks without majority ballots
///
/// \* --- SHARED CHANNEL (read/written by both sides via message passing) ---
/// VARIABLES
///     msgs                    \* SUBSET Message: sole communication channel between leader and nodes
///
/// leaderVars == <<
///     genesisCommitted, genesisIncarnations, rec, deadLives,
///     leader, leaderTerm, leaderPins, ringFenceHolder, stagedTx,
///     nodeLease, kvOwned, nextBoot, nextDrainSeq, ringEpoch,
///     ringWriteHist, ringReadHist, committedSlot,
///     providerKeys, effectiveCreates, providerLive, replicaReported
/// >>
///
/// nodeVars == <<
///     genesisVotes, procAlive, procCrashed, procServing, procLinkCut, procBoot,
///     procAppliedEp, procPhase, procDrainSeq, procRingEpoch,
///     procWriteView, procReadView, procPushing, procExpiredSeq,
///     procAcceptedSeq, procHasCopy, ringHadCopy, crashDroppedCopy,
///     procLastBallotSlot, procObservedVoters, procObservedBallots,
///     procNoProgressTicks
/// >>
///
/// vars == <<leaderVars, nodeVars, msgs>>
///
/// (* ========================================================================
///  * CONSTANTS & PURE HELPERS (NO CROSS-SIDE VARIABLE ACCESS)
///  * ======================================================================== *)
///
/// Phases == {
///     "NONE", "RESERVED", "PROVISIONING", "ADMITTED",
///     "ACTIVE", "DRAINING", "DEPARTED", "TERMINATED", "FREED"
/// }
///
/// LivePhases == {"ADMITTED", "ACTIVE", "DRAINING"}
/// DrainOutcomes == {"NONE", "NONE_NEVER_JOINED", "NONE_UNPLANNED_FAILURE", "SAFE_HALT", "AT_RISK"}
///
/// NoTx    == [none |-> TRUE]
/// NoFence == [none |-> TRUE]
///
/// RingOf(n)      == RingAssign[n]
/// RingMembers(r) == {n \in Nodes : RingAssign[n] = r}
///
/// \* Standard ring assignment mappings for .cfg binding
/// SingleRingAssign == [n \in Nodes |-> 1]
/// TwoRingAssign    == [n \in Nodes |-> IF n <= 2 THEN 1 ELSE 2]
///
/// EmptyRecord == [
///     phase        |-> "NONE",
///     ep           |-> 0,
///     term         |-> 0,
///     boot         |-> 0,
///     drainSeq     |-> 0,
///     drainOutcome |-> "NONE",
///     replacedBy   |-> 0,
///     atRiskLives  |-> {}
/// ]
///
/// IsMajority(ballots, voters) ==
///     /\ voters # {}
///     /\ ballots \subseteq voters
///     /\ 2 * Cardinality(ballots) > Cardinality(voters)
///
/// \* --- Pure leader-side helpers (parameterized on leader state only) ---
///
/// CommittedVoters(rState) ==
///     {n \in Nodes : rState[n].phase \in {"ACTIVE", "DRAINING"}}
///
/// WriteViewOf(rState, r) ==
///     {n \in RingMembers(r) : rState[n].phase = "ACTIVE"}
///
/// ReadViewOf(rState, r) ==
///     {n \in RingMembers(r) : rState[n].phase \in {"ACTIVE", "DRAINING"}}
///
/// RingDrainHead(rState, r) ==
///     LET ds == {n \in RingMembers(r) : rState[n].phase = "DRAINING"}
///     IN IF ds = {} THEN 0
///        ELSE CHOOSE h \in ds : \A m \in ds : rState[h].drainSeq <= rState[m].drainSeq
///
/// (*
///  * CTO Rule INV-P (2026-12-14, PR #3986):
///  * Commanded drain pins are ALWAYS recomputed whole as a pure function of
///  * (stored ledger head, dead lives set, active lease fence) by one writer.
///  * Never maintained incrementally across targets or across leader tenures.
///  *)
/// ProjectRingCommand(rState, dLives, fenceH, r) ==
///     LET h == RingDrainHead(rState, r)
///     IN IF h = 0 THEN {}
///        ELSE IF fenceH[r] # NoFence THEN {}
///        ELSE IF <<h, rState[h].boot>> \in dLives THEN {}
///        ELSE {<<h, rState[h].boot>>}
///
/// ProjectAllCommanded(rState, dLives, fenceH) ==
///     [r \in Rings |-> ProjectRingCommand(rState, dLives, fenceH, r)]
///
/// \* N-3 & N-5: Latest-only KV-watch compaction per node; carries NO quorum evidence.
/// PutRecordUpdate(mSet, n, rVal) ==
///     LET filtered == {m \in mSet : ~(m.type = "RecordUpdate" /\ m.to = n)}
///         upd == [
///             type         |-> "RecordUpdate",
///             to           |-> n,
///             ep           |-> rVal.ep,
///             phase        |-> rVal.phase,
///             boot         |-> rVal.boot,
///             drainSeq     |-> rVal.drainSeq,
///             drainOutcome |-> rVal.drainOutcome
///         ]
///     IN filtered \cup {upd}
///
/// PutRingViewUpdate(mSet, r, rEp, wView, rView) ==
///     mSet \cup {[
///         type      |-> "RingViewUpdate",
///         ring      |-> r,
///         ringEp    |-> rEp,
///         writeView |-> wView,
///         readView  |-> rView
///     ]}
///
/// PutDrainCommand(mSet, n, rVal, rEp) ==
///     mSet \cup {[
///         type     |-> "DrainCommand",
///         to       |-> n,
///         boot     |-> rVal.boot,
///         ep       |-> rVal.ep,
///         drainSeq |-> rVal.drainSeq,
///         ringEp   |-> rEp
///     ]}
///
/// \* Heartbeats stay in msgs per slot (small MaxSlot <= 2) so NoServingWithoutQuorum
/// \* checks actually delivered ballots rather than the monitor's own copy (M-2, N-3).
/// PutHeartbeat(mSet, slot, voters, ballots, isMinority) ==
///     LET tag == IF isMinority THEN "MinorityHeartbeat" ELSE "Heartbeat"
///     IN mSet \cup {[
///         type    |-> tag,
///         slot    |-> slot,
///         voters  |-> voters,
///         ballots |-> ballots
///     ]}
///
/// \* Leader-side enabling predicate (reads ONLY leaderVars)
/// LeaderReady ==
///     /\ genesisCommitted
///     /\ leader \in CommittedVoters(rec)
///
/// \* --- Pure node-side helper (reads ONLY single node n's nodeVars) ---
///
/// NodeBallotsShowMajority(n) ==
///     /\ IsMajority(procObservedBallots[n], procObservedVoters[n])
///     /\ procNoProgressTicks[n] < QuorumTimeout
///
/// (* ========================================================================
///  * INITIAL STATE
///  * ======================================================================== *)
///
/// Init ==
///     \* Leader side
///     /\ genesisCommitted    = FALSE
///     /\ genesisIncarnations = {}
///     /\ rec                 = [n \in Nodes |-> EmptyRecord]
///     /\ deadLives           = {}
///     /\ leader              = 0
///     /\ leaderTerm          = 0
///     /\ leaderPins          = [l \in Nodes |-> [r \in Rings |-> {}]]
///     /\ ringFenceHolder     = [r \in Rings |-> NoFence]
///     /\ stagedTx            = NoTx
///     /\ nodeLease           = [n \in Nodes |-> FALSE]
///     /\ kvOwned             = [n \in Nodes |-> FALSE]
///     /\ nextBoot            = [n \in Nodes |-> 1]
///     /\ nextDrainSeq        = [r \in Rings |-> 1]
///     /\ ringEpoch           = [r \in Rings |-> 0]
///     /\ ringWriteHist       = [r \in Rings |-> <<>>]
///     /\ ringReadHist        = [r \in Rings |-> <<>>]
///     /\ committedSlot       = 0
///     /\ providerKeys        = {}
///     /\ effectiveCreates    = [n \in Nodes |-> 0]
///     /\ providerLive        = [n \in Nodes |-> FALSE]
///     /\ replicaReported     = [n \in Nodes |-> FALSE]
///     \* Node side
///     /\ genesisVotes        = [n \in Nodes |-> {}]
///     /\ procAlive           = [n \in Nodes |-> FALSE]
///     /\ procCrashed         = [n \in Nodes |-> FALSE]
///     /\ procServing         = [n \in Nodes |-> FALSE]
///     /\ procLinkCut         = [n \in Nodes |-> FALSE]
///     /\ procBoot            = [n \in Nodes |-> 0]
///     /\ procAppliedEp       = [n \in Nodes |-> 0]
///     /\ procPhase           = [n \in Nodes |-> "NONE"]
///     /\ procDrainSeq        = [n \in Nodes |-> 0]
///     /\ procRingEpoch       = [n \in Nodes |-> 0]
///     /\ procWriteView       = [n \in Nodes |-> {}]
///     /\ procReadView        = [n \in Nodes |-> {}]
///     /\ procPushing         = [n \in Nodes |-> FALSE]
///     /\ procExpiredSeq      = [n \in Nodes |-> 0]
///     /\ procAcceptedSeq     = [n \in Nodes |-> 0]
///     /\ procHasCopy         = [n \in Nodes |-> FALSE]
///     /\ ringHadCopy         = [r \in Rings |-> {}]
///     /\ crashDroppedCopy    = [r \in Rings |-> {}]
///     /\ procLastBallotSlot  = [n \in Nodes |-> 0]
///     /\ procObservedVoters  = [n \in Nodes |-> {}]
///     /\ procObservedBallots = [n \in Nodes |-> {}]
///     /\ procNoProgressTicks = [n \in Nodes |-> 0]
///     \* Channel
///     /\ msgs                = {}
///
/// (* ========================================================================
///  * LEADER ACTIONS (`\* SIDE: leader`)
///  * Read/Write ONLY: leaderVars + msgs.  UNCHANGED nodeVars.
///  * ======================================================================== *)
/// ```
///
/// LeaderGenesisAttempt: coded, GenesisMode full; S7 pruning (`any`) deferred per Q4 (a).
///
/// ```tla CommittedMembership:LeaderGenesisAttempt
/// \* SIDE: leader
/// LeaderGenesisAttempt(agreeSet) ==
///     \* H-1, M-3 & N-6: NO global ~genesisCommitted gate and NO direct read of genesisVotes.
///     \* Strict majority is enforced here at commit time from collected GenesisVote messages.
///     /\ agreeSet \subseteq Nodes
///     /\ IF GenesisMode = "full" THEN agreeSet = Nodes
///        ELSE IF GenesisMode = "two" THEN agreeSet = {1, 2}
///        ELSE 2 * Cardinality(agreeSet) > Cardinality(Nodes)
///     /\ LET votes == {m \in msgs : m.type = "GenesisVote" /\ m.agreeSet = agreeSet /\ m.from \in agreeSet}
///        IN
///        /\ {m.from : m \in votes} = agreeSet
///        /\ LET initLeader == CHOOSE x \in agreeSet : \A y \in agreeSet : x <= y
///               newRec == [n \in Nodes |->
///                   IF n \in agreeSet
///                   THEN [phase |-> "ACTIVE", ep |-> 1, term |-> 1, boot |-> 1,
///                         drainSeq |-> 0, drainOutcome |-> "NONE", replacedBy |-> 0,
///                         atRiskLives |-> {}]
///                   ELSE EmptyRecord]
///               voters == CommittedVoters(newRec)
///               newRingEp == [r \in Rings |-> 1]
///               newWHist == [r \in Rings |-> <<WriteViewOf(newRec, r)>>]
///               newRHist == [r \in Rings |-> <<ReadViewOf(newRec, r)>>]
///               \* N-3: RecordUpdate carries NO quorum fields; genesis quorum proof travels as Heartbeat(slot=1)
///               recMsgs == {[
///                   type |-> "RecordUpdate", to |-> n, ep |-> 1, phase |-> "ACTIVE",
///                   boot |-> 1, drainSeq |-> 0, drainOutcome |-> "NONE"
///               ] : n \in agreeSet}
///               viewMsgs == {[
///                   type |-> "RingViewUpdate", ring |-> r, ringEp |-> 1,
///                   writeView |-> WriteViewOf(newRec, r),
///                   readView  |-> ReadViewOf(newRec, r)
///               ] : r \in Rings}
///               hbMsgs == IF AllowLinkCut
///                         THEN {[type |-> "Heartbeat", slot |-> 1, voters |-> voters, ballots |-> voters]}
///                         ELSE {}
///           IN
///           /\ genesisCommitted'    = TRUE
///           /\ genesisIncarnations' = genesisIncarnations \cup {agreeSet}
///           /\ rec'                 = newRec
///           /\ leader'              = initLeader
///           /\ leaderTerm'          = 1
///           /\ leaderPins'          = [leaderPins EXCEPT ![initLeader] = ProjectAllCommanded(newRec, deadLives, ringFenceHolder)]
///           /\ nextBoot'            = [n \in Nodes |-> IF n \in agreeSet THEN 2 ELSE 1]
///           /\ ringEpoch'           = newRingEp
///           /\ ringWriteHist'       = newWHist
///           /\ ringReadHist'        = newRHist
///           /\ committedSlot'       = 1
///           /\ msgs'                = (msgs \ votes) \cup recMsgs \cup viewMsgs \cup hbMsgs
///           /\ UNCHANGED <<deadLives, ringFenceHolder, stagedTx, nodeLease, kvOwned,
///                          nextDrainSeq, providerKeys, effectiveCreates, providerLive, replicaReported>>
///           /\ UNCHANGED nodeVars
/// ```
///
/// LeaderRejoinFreed: NO-CODE (Q3, amendment A-2): a NodeId is never reused, so a FREED record is never re-admitted; [NodeLifecycle#admitStatic] refuses a NodeId with a record in any phase.
///
/// ```tla CommittedMembership:LeaderRejoinFreed
/// \* SIDE: leader
/// LeaderRejoinFreed(n) ==
///     \* M-3 (F8) & N-1: Freed node (whose old instance was observed terminated) re-admitted under fresh bootToken
///     /\ AllowReplace
///     /\ LeaderReady
///     /\ rec[n].phase = "FREED"
///     /\ nextBoot[n] <= MaxBoot
///     /\ rec[n].ep < MaxEpoch
///     /\ LET b == nextBoot[n]
///            newR == [rec[n] EXCEPT !.phase = "ADMITTED", !.ep = @ + 1, !.term = leaderTerm,
///                                   !.boot = b, !.drainSeq = 0, !.drainOutcome = "NONE", !.replacedBy = 0]
///            newRec == [rec EXCEPT ![n] = newR]
///        IN
///        /\ rec'             = newRec
///        /\ nextBoot'        = [nextBoot EXCEPT ![n] = b + 1]
///        /\ replicaReported' = [replicaReported EXCEPT ![n] = FALSE]
///        /\ leaderPins'      = [leaderPins EXCEPT ![leader] = ProjectAllCommanded(newRec, deadLives, ringFenceHolder)]
///        /\ msgs'            = PutRecordUpdate(msgs, n, newR)
///        /\ UNCHANGED <<genesisCommitted, genesisIncarnations, deadLives,
///                       leader, leaderTerm, ringFenceHolder, stagedTx, nodeLease, kvOwned,
///                       nextDrainSeq, ringEpoch, ringWriteHist, ringReadHist, committedSlot,
///                       providerKeys, effectiveCreates, providerLive>>
///        /\ UNCHANGED nodeVars
/// ```
///
/// LeaderEmitMinorityBallot: ENVIRONMENT: the world the code reacts to (failures, the network, data movement, node requests); no code.
///
/// ```tla CommittedMembership:LeaderEmitMinorityBallot
/// \* SIDE: leader
/// LeaderEmitMinorityBallot(ballots) ==
///     /\ AllowMinorityBallot
///     /\ AllowLinkCut
///     /\ LeaderReady
///     /\ committedSlot < MaxSlot
///     /\ LET voters == CommittedVoters(rec)
///        IN
///        /\ ballots \subseteq voters
///        /\ ballots # {}
///        /\ 2 * Cardinality(ballots) <= Cardinality(voters)
///        /\ committedSlot' = committedSlot + 1
///        /\ msgs'          = PutHeartbeat(msgs, committedSlot + 1, voters, ballots, TRUE)
///        /\ UNCHANGED <<genesisCommitted, genesisIncarnations, rec, deadLives,
///                       leader, leaderTerm, leaderPins, ringFenceHolder, stagedTx,
///                       nodeLease, kvOwned, nextBoot, nextDrainSeq, ringEpoch,
///                       ringWriteHist, ringReadHist,
///                       providerKeys, effectiveCreates, providerLive, replicaReported>>
///        /\ UNCHANGED nodeVars
/// ```
///
/// LeaderApplyLeaseRenew: NO-CODE: realised by the KVStore holder arm (`KVStore.writesUnheld`, `HolderGuarded`, #1155), which refuses a write bound to a holder that is no longer the committed one; lanes L2 and L10 bind the keys.
///
/// ```tla CommittedMembership:LeaderApplyLeaseRenew
/// \* SIDE: leader
/// LeaderApplyLeaseRenew(m) ==
///     /\ AllowKvEffects
///     /\ genesisCommitted
///     /\ m \in msgs
///     /\ m.type = "LeaseRenew"
///     /\ LET n == m.from
///            ok == rec[n].phase \in LivePhases /\ rec[n].boot = m.boot
///        IN
///        /\ nodeLease' = IF ok THEN [nodeLease EXCEPT ![n] = TRUE] ELSE nodeLease
///        /\ msgs'      = msgs \ {m}
///        /\ UNCHANGED <<genesisCommitted, genesisIncarnations, rec, deadLives,
///                       leader, leaderTerm, leaderPins, ringFenceHolder, stagedTx,
///                       kvOwned, nextBoot, nextDrainSeq, ringEpoch, ringWriteHist, ringReadHist,
///                       committedSlot, providerKeys, effectiveCreates, providerLive, replicaReported>>
///        /\ UNCHANGED nodeVars
/// ```
///
/// LeaderAcceptExternalEffect: NO-CODE: realised by the KVStore holder arm (`KVStore.writesUnheld`, `HolderGuarded`, #1155), which refuses a write bound to a holder that is no longer the committed one; lanes L2 and L10 bind the keys.
///
/// ```tla CommittedMembership:LeaderAcceptExternalEffect
/// \* SIDE: leader
/// LeaderAcceptExternalEffect(m) ==
///     /\ AllowKvEffects
///     /\ genesisCommitted
///     /\ m \in msgs
///     /\ m.type = "EffectReq"
///     /\ LET n == m.from
///            ok == rec[n].phase \in LivePhases /\ rec[n].boot = m.boot
///        IN
///        /\ kvOwned' = IF ok THEN [kvOwned EXCEPT ![n] = TRUE] ELSE kvOwned
///        /\ msgs'    = msgs \ {m}
///        /\ UNCHANGED <<genesisCommitted, genesisIncarnations, rec, deadLives,
///                       leader, leaderTerm, leaderPins, ringFenceHolder, stagedTx,
///                       nodeLease, nextBoot, nextDrainSeq, ringEpoch, ringWriteHist, ringReadHist,
///                       committedSlot, providerKeys, effectiveCreates, providerLive, replicaReported>>
///        /\ UNCHANGED nodeVars
/// ```
///
/// LeaderAllocateReplacement: PENDING-CODE Wave 2: provisioning, reap and termination, proposed by `TopologySlice` (plan Q2).
///
/// ```tla CommittedMembership:LeaderAllocateReplacement
/// \* --- Provisioning, Replacement & Observed-Termination Reap Lifecycle (N-1, M-3, M-5) ---
///
/// \* SIDE: leader
/// LeaderAllocateReplacement(oldN, newN) ==
///     /\ AllowReplace
///     /\ LeaderReady
///     /\ oldN # newN
///     /\ RingOf(oldN) = RingOf(newN)
///     /\ rec[oldN].phase = "ACTIVE"
///     /\ rec[oldN].replacedBy = 0
///     /\ rec[oldN].ep < MaxEpoch
///     /\ rec[newN].phase = "NONE"
///     /\ LET newOld == [rec[oldN] EXCEPT !.replacedBy = newN, !.ep = @ + 1, !.term = leaderTerm]
///            newRep == [EmptyRecord EXCEPT !.phase = "RESERVED", !.ep = 1, !.term = leaderTerm]
///            newRec == [rec EXCEPT ![oldN] = newOld, ![newN] = newRep]
///        IN
///        /\ rec'        = newRec
///        /\ leaderPins' = [leaderPins EXCEPT ![leader] = ProjectAllCommanded(newRec, deadLives, ringFenceHolder)]
///        /\ msgs'       = PutRecordUpdate(msgs, oldN, newOld)
///        /\ UNCHANGED <<genesisCommitted, genesisIncarnations, deadLives,
///                       leader, leaderTerm, ringFenceHolder, stagedTx, nodeLease, kvOwned,
///                       nextBoot, nextDrainSeq, ringEpoch, ringWriteHist, ringReadHist,
///                       committedSlot, providerKeys, effectiveCreates, providerLive, replicaReported>>
///        /\ UNCHANGED nodeVars
/// ```
///
/// LeaderDispatchProvision: PENDING-CODE Wave 2: provisioning, reap and termination, proposed by `TopologySlice` (plan Q2).
///
/// ```tla CommittedMembership:LeaderDispatchProvision
/// \* SIDE: leader
/// LeaderDispatchProvision(n) ==
///     \* Commits PROVISIONING intent BEFORE emitting ProviderCreateReq(n, ep+1)
///     /\ AllowReplace
///     /\ LeaderReady
///     /\ rec[n].phase = "RESERVED"
///     /\ rec[n].ep < MaxEpoch
///     /\ LET newEp == rec[n].ep + 1
///            newR == [rec[n] EXCEPT !.phase = "PROVISIONING", !.ep = newEp, !.term = leaderTerm]
///            newRec == [rec EXCEPT ![n] = newR]
///            req == [type |-> "ProviderCreateReq", node |-> n, ep |-> newEp]
///        IN
///        /\ rec'  = newRec
///        /\ msgs' = msgs \cup {req}
///        /\ UNCHANGED <<genesisCommitted, genesisIncarnations, deadLives,
///                       leader, leaderTerm, leaderPins, ringFenceHolder, stagedTx,
///                       nodeLease, kvOwned, nextBoot, nextDrainSeq, ringEpoch,
///                       ringWriteHist, ringReadHist, committedSlot,
///                       providerKeys, effectiveCreates, providerLive, replicaReported>>
///        /\ UNCHANGED nodeVars
/// ```
///
/// LeaderRetryProvision: PENDING-CODE Wave 2: provisioning, reap and termination, proposed by `TopologySlice` (plan Q2).
///
/// ```tla CommittedMembership:LeaderRetryProvision
/// \* SIDE: leader
/// LeaderRetryProvision(n) ==
///     \* Leader retry on committed PROVISIONING with same idempotency key (n, ep) (M-3 CreateWithoutKey)
///     /\ AllowReplace
///     /\ LeaderReady
///     /\ rec[n].phase = "PROVISIONING"
///     /\ ~\E a \in msgs : a.type = "ProviderAbsentResp" /\ a.node = n /\ a.ep = rec[n].ep
///     /\ LET req == [type |-> "ProviderCreateReq", node |-> n, ep |-> rec[n].ep]
///        IN
///        /\ req \notin msgs
///        /\ msgs' = msgs \cup {req}
///        /\ UNCHANGED leaderVars
///        /\ UNCHANGED nodeVars
/// ```
///
/// LeaderProviderCreateRpc: PENDING-CODE Wave 2: provisioning, reap and termination, proposed by `TopologySlice` (plan Q2).
///
/// ```tla CommittedMembership:LeaderProviderCreateRpc
/// \* SIDE: leader
/// LeaderProviderCreateRpc(m) ==
///     \* Cloud provider handler: honours idempotency key <<m.node, m.ep>> (ZERO providerLive reads/writes!).
///     \* On fresh create, emits InstanceStarted to start the real node process (which then emits ProviderCreateResp).
///     /\ AllowReplace
///     /\ m \in msgs
///     /\ m.type = "ProviderCreateReq"
///     /\ LET key == <<m.node, m.ep>>
///            fresh == key \notin providerKeys
///            startMsg == [type |-> "InstanceStarted", to |-> m.node, ep |-> m.ep]
///            respMsg == [type |-> "ProviderCreateResp", node |-> m.node, ep |-> m.ep]
///        IN
///        /\ providerKeys'     = providerKeys \cup {key}
///        /\ effectiveCreates' = IF fresh THEN [effectiveCreates EXCEPT ![m.node] = @ + 1] ELSE effectiveCreates
///        /\ msgs'             = (msgs \ {m}) \cup (IF fresh THEN {startMsg}
///                                                  ELSE IF startMsg \in msgs THEN {} ELSE {respMsg})
///        /\ UNCHANGED <<genesisCommitted, genesisIncarnations, rec, deadLives,
///                       leader, leaderTerm, leaderPins, ringFenceHolder, stagedTx,
///                       nodeLease, kvOwned, nextBoot, nextDrainSeq, ringEpoch,
///                       ringWriteHist, ringReadHist, committedSlot, providerLive, replicaReported>>
///        /\ UNCHANGED nodeVars
/// ```
///
/// LeaderProviderCreateFail: PENDING-CODE Wave 2: provisioning, reap and termination, proposed by `TopologySlice` (plan Q2).
///
/// ```tla CommittedMembership:LeaderProviderCreateFail
/// \* SIDE: leader
/// LeaderProviderCreateFail(m) ==
///     \* Cloud provider terminal reject / E4_ABSENT: consumes create req only if idempotency key never created an instance.
///     \* ZERO providerLive reads (closes N-6 CreateFailIgnoresLive).
///     /\ AllowReplace
///     /\ m \in msgs
///     /\ m.type = "ProviderCreateReq"
///     /\ <<m.node, m.ep>> \notin providerKeys
///     /\ LET resp == [type |-> "ProviderAbsentResp", node |-> m.node, ep |-> m.ep]
///        IN
///        /\ msgs' = (msgs \ {m}) \cup {resp}
///        /\ UNCHANGED leaderVars
///        /\ UNCHANGED nodeVars
/// ```
///
/// LeaderAdmitProvisioned: PENDING-CODE Wave 2: provisioning, reap and termination, proposed by `TopologySlice` (plan Q2).
///
/// ```tla CommittedMembership:LeaderAdmitProvisioned
/// \* SIDE: leader
/// LeaderAdmitProvisioned(m) ==
///     /\ AllowReplace
///     /\ LeaderReady
///     /\ m \in msgs
///     /\ m.type = "ProviderCreateResp"
///     /\ LET n == m.node
///            valid == /\ rec[n].phase = "PROVISIONING"
///                     /\ rec[n].ep = m.ep
///                     /\ nextBoot[n] <= MaxBoot
///                     /\ rec[n].ep < MaxEpoch
///        IN
///        IF ~valid THEN
///            /\ msgs' = msgs \ {m}
///            /\ UNCHANGED leaderVars
///            /\ UNCHANGED nodeVars
///        ELSE
///            LET b == nextBoot[n]
///                newR == [rec[n] EXCEPT !.phase = "ADMITTED", !.ep = @ + 1,
///                                       !.term = leaderTerm, !.boot = b]
///                newRec == [rec EXCEPT ![n] = newR]
///            IN
///            /\ rec'      = newRec
///            /\ nextBoot' = [nextBoot EXCEPT ![n] = b + 1]
///            /\ msgs'     = PutRecordUpdate(msgs \ {m}, n, newR)
///            /\ UNCHANGED <<genesisCommitted, genesisIncarnations, deadLives,
///                           leader, leaderTerm, leaderPins, ringFenceHolder, stagedTx,
///                           nodeLease, kvOwned, nextDrainSeq, ringEpoch, ringWriteHist, ringReadHist,
///                           committedSlot, providerKeys, effectiveCreates, providerLive, replicaReported>>
///            /\ UNCHANGED nodeVars
/// ```
///
/// LeaderProvisionFailedAbsent: PENDING-CODE Wave 2: provisioning, reap and termination, proposed by `TopologySlice` (plan Q2).
///
/// ```tla CommittedMembership:LeaderProvisionFailedAbsent
/// \* SIDE: leader
/// LeaderProvisionFailedAbsent(m) ==
///     \* M-5: transitions PROVISIONING -> FREED strictly on ProviderAbsentResp message
///     /\ AllowReplace
///     /\ LeaderReady
///     /\ m \in msgs
///     /\ m.type = "ProviderAbsentResp"
///     /\ LET n == m.node
///            valid == /\ rec[n].phase = "PROVISIONING"
///                     /\ rec[n].ep = m.ep
///                     /\ rec[n].ep < MaxEpoch
///        IN
///        IF ~valid THEN
///            /\ msgs' = msgs \ {m}
///            /\ UNCHANGED leaderVars
///            /\ UNCHANGED nodeVars
///        ELSE
///            LET newR == [rec[n] EXCEPT !.phase = "FREED", !.ep = @ + 1,
///                                       !.term = leaderTerm, !.drainOutcome = "NONE_NEVER_JOINED"]
///                newRec == [rec EXCEPT ![n] = newR]
///            IN
///            /\ rec'  = newRec
///            /\ msgs' = msgs \ {m}
///            /\ UNCHANGED <<genesisCommitted, genesisIncarnations, deadLives,
///                           leader, leaderTerm, leaderPins, ringFenceHolder, stagedTx,
///                           nodeLease, kvOwned, nextBoot, nextDrainSeq, ringEpoch,
///                           ringWriteHist, ringReadHist, committedSlot,
///                           providerKeys, effectiveCreates, providerLive, replicaReported>>
///            /\ UNCHANGED nodeVars
/// ```
///
/// LeaderRequestTerminate: PENDING-CODE Wave 2: provisioning, reap and termination, proposed by `TopologySlice` (plan Q2).
///
/// ```tla CommittedMembership:LeaderRequestTerminate
/// \* SIDE: leader
/// LeaderRequestTerminate(n) ==
///     \* N-1(a): leader requests termination of DEPARTED node; awaits TerminationConfirmed observation
///     /\ AllowReplace
///     /\ LeaderReady
///     /\ rec[n].phase = "DEPARTED"
///     /\ LET req == [type |-> "TerminateReq", to |-> n, boot |-> rec[n].boot]
///        IN
///        /\ req \notin msgs
///        /\ ~\E c \in msgs : c.type = "TerminationConfirmed" /\ c.node = n /\ c.boot = rec[n].boot
///        /\ msgs' = msgs \cup {req}
///        /\ UNCHANGED leaderVars
///        /\ UNCHANGED nodeVars
/// ```
///
/// LeaderConfirmTerminated: PENDING-CODE Wave 2: provisioning, reap and termination, proposed by `TopologySlice` (plan Q2).
///
/// ```tla CommittedMembership:LeaderConfirmTerminated
/// \* SIDE: leader
/// LeaderConfirmTerminated(m) ==
///     \* N-1(a): commits TERMINATED strictly upon observing TerminationConfirmed from the stopped instance
///     /\ AllowReplace
///     /\ LeaderReady
///     /\ m \in msgs
///     /\ m.type = "TerminationConfirmed"
///     /\ LET n == m.node
///            valid == /\ rec[n].phase = "DEPARTED"
///                     /\ rec[n].boot = m.boot
///                     /\ rec[n].ep < MaxEpoch
///        IN
///        IF ~valid THEN
///            /\ msgs' = msgs \ {m}
///            /\ UNCHANGED leaderVars
///            /\ UNCHANGED nodeVars
///        ELSE
///            LET newR == [rec[n] EXCEPT !.phase = "TERMINATED", !.ep = @ + 1, !.term = leaderTerm]
///                newRec == [rec EXCEPT ![n] = newR]
///            IN
///            /\ rec'  = newRec
///            /\ msgs' = PutRecordUpdate(msgs \ {m}, n, newR)
///            /\ UNCHANGED <<genesisCommitted, genesisIncarnations, deadLives,
///                           leader, leaderTerm, leaderPins, ringFenceHolder, stagedTx,
///                           nodeLease, kvOwned, nextBoot, nextDrainSeq, ringEpoch,
///                           ringWriteHist, ringReadHist, committedSlot,
///                           providerKeys, effectiveCreates, providerLive, replicaReported>>
///            /\ UNCHANGED nodeVars
/// ```
///
/// LeaderSettleFreed: PENDING-CODE Wave 2: provisioning, reap and termination, proposed by `TopologySlice` (plan Q2).
///
/// ```tla CommittedMembership:LeaderSettleFreed
/// \* SIDE: leader
/// LeaderSettleFreed(n) ==
///     /\ AllowReplace
///     /\ LeaderReady
///     /\ rec[n].phase = "TERMINATED"
///     /\ rec[n].ep < MaxEpoch
///     /\ LET newR == [rec[n] EXCEPT !.phase = "FREED", !.ep = @ + 1, !.term = leaderTerm]
///            newRec == [rec EXCEPT ![n] = newR]
///        IN
///        /\ rec' = newRec
///        /\ UNCHANGED <<genesisCommitted, genesisIncarnations, deadLives,
///                       leader, leaderTerm, leaderPins, ringFenceHolder, stagedTx,
///                       nodeLease, kvOwned, nextBoot, nextDrainSeq, ringEpoch,
///                       ringWriteHist, ringReadHist, committedSlot,
///                       providerKeys, effectiveCreates, providerLive, replicaReported, msgs>>
///        /\ UNCHANGED nodeVars
/// ```
///
/// LeaderStageTx: NO-CODE: realised by the existing `LeaderTransaction` LEADER refusal (`KVStore.leaderRefusal`): a transaction staged under a leader that is no longer the committed one is refused whole (RecordTermMonotonic, `RecordTermMonotonicTest`).
///
/// ```tla CommittedMembership:LeaderStageTx
/// \* SIDE: leader
/// LeaderStageTx(n) ==
///     /\ AllowLeaderChange
///     /\ LeaderReady
///     /\ stagedTx = NoTx
///     /\ rec[n].phase \in {"ACTIVE", "DRAINING"}
///     /\ rec[n].ep = 1
///     /\ leaderTerm = 1
///     /\ stagedTx' = [node |-> n, term |-> leaderTerm]
///     /\ UNCHANGED <<genesisCommitted, genesisIncarnations, rec, deadLives,
///                    leader, leaderTerm, leaderPins, ringFenceHolder, nodeLease, kvOwned,
///                    nextBoot, nextDrainSeq, ringEpoch, ringWriteHist, ringReadHist,
///                    committedSlot, providerKeys, effectiveCreates, providerLive, replicaReported, msgs>>
///     /\ UNCHANGED nodeVars
/// ```
///
/// LeaderCommitStagedTx: NO-CODE: realised by the existing `LeaderTransaction` LEADER refusal (`KVStore.leaderRefusal`): a transaction staged under a leader that is no longer the committed one is refused whole (RecordTermMonotonic, `RecordTermMonotonicTest`).
///
/// ```tla CommittedMembership:LeaderCommitStagedTx
/// \* SIDE: leader
/// LeaderCommitStagedTx ==
///     /\ AllowLeaderChange
///     /\ LeaderReady
///     /\ stagedTx # NoTx
///     /\ stagedTx.term = leaderTerm
///     /\ LET n == stagedTx.node
///        IN
///        \* Allows StaleStagedCommit to falsify RecordTermMonotonic even without AllowCancel (N-4)
///        /\ rec[n].phase \in {"ACTIVE", "DRAINING"}
///        /\ rec[n].ep < MaxEpoch
///        /\ LET newR == [rec[n] EXCEPT !.ep = @ + 1, !.term = stagedTx.term]
///               newRec == [rec EXCEPT ![n] = newR]
///           IN
///           /\ rec'      = newRec
///           /\ stagedTx' = NoTx
///           /\ msgs'     = PutRecordUpdate(msgs, n, newR)
///           /\ UNCHANGED <<genesisCommitted, genesisIncarnations, deadLives,
///                          leader, leaderTerm, leaderPins, ringFenceHolder, nodeLease, kvOwned,
///                          nextBoot, nextDrainSeq, ringEpoch, ringWriteHist, ringReadHist,
///                          committedSlot, providerKeys, effectiveCreates, providerLive, replicaReported>>
///           /\ UNCHANGED nodeVars
/// ```
///
/// LeaderDropStaleStagedTx: NO-CODE: realised by the existing `LeaderTransaction` LEADER refusal (`KVStore.leaderRefusal`): a transaction staged under a leader that is no longer the committed one is refused whole (RecordTermMonotonic, `RecordTermMonotonicTest`).
///
/// ```tla CommittedMembership:LeaderDropStaleStagedTx
/// \* SIDE: leader
/// LeaderDropStaleStagedTx ==
///     /\ AllowLeaderChange
///     /\ stagedTx # NoTx
///     /\ (stagedTx.term < leaderTerm \/ rec[stagedTx.node].phase \notin {"ACTIVE", "DRAINING"})
///     /\ stagedTx' = NoTx
///     /\ UNCHANGED <<genesisCommitted, genesisIncarnations, rec, deadLives,
///                    leader, leaderTerm, leaderPins, ringFenceHolder, nodeLease, kvOwned,
///                    nextBoot, nextDrainSeq, ringEpoch, ringWriteHist, ringReadHist,
///                    committedSlot, providerKeys, effectiveCreates, providerLive, replicaReported, msgs>>
///     /\ UNCHANGED nodeVars
/// ```
///
/// NodeVoteGenesis: coded, GenesisMode full; S7 pruning (`any`) deferred per Q4 (a).
///
/// ```tla CommittedMembership:NodeVoteGenesis
/// (* ========================================================================
///  * NODE ACTIONS (`\* SIDE: node`)
///  * Read/Write ONLY: single node n's nodeVars + msgs.  UNCHANGED leaderVars.
///  * ======================================================================== *)
///
/// \* SIDE: node
/// NodeVoteGenesis(n, agreeSet) ==
///     \* H-1 & N-6: durable per-seed local vote persisted on node side before emitting GenesisVote.
///     \* Commit-time strict majority is enforced in LeaderGenesisAttempt (makes GenesisMinorityPrune non-equivalent).
///     /\ genesisVotes[n] = {}
///     /\ agreeSet \subseteq Nodes
///     /\ n \in agreeSet
///     /\ IF GenesisMode = "full" THEN agreeSet = Nodes
///        ELSE IF GenesisMode = "two" THEN agreeSet = {1, 2}
///        ELSE TRUE
///     /\ LET vMsg == [type |-> "GenesisVote", from |-> n, agreeSet |-> agreeSet]
///        IN
///        /\ genesisVotes' = [genesisVotes EXCEPT ![n] = agreeSet]
///        /\ msgs'         = msgs \cup {vMsg}
///        /\ UNCHANGED <<procAlive, procCrashed, procServing, procLinkCut, procBoot,
///                       procAppliedEp, procPhase, procDrainSeq, procRingEpoch,
///                       procWriteView, procReadView, procPushing, procExpiredSeq,
///                       procAcceptedSeq, procHasCopy, ringHadCopy, crashDroppedCopy,
///                       procLastBallotSlot, procObservedVoters, procObservedBallots,
///                       procNoProgressTicks>>
///        /\ UNCHANGED leaderVars
/// ```
///
/// NodeInstanceStart: PENDING-CODE Wave 2: provisioning, reap and termination, proposed by `TopologySlice` (plan Q2).
///
/// ```tla CommittedMembership:NodeInstanceStart
/// \* SIDE: node
/// NodeInstanceStart(n, m) ==
///     \* N-1(a): real cloud VM starts on InstanceStarted (procAlive := TRUE) and replies ProviderCreateResp
///     /\ AllowReplace
///     /\ ~procAlive[n]
///     /\ m \in msgs
///     /\ m.type = "InstanceStarted"
///     /\ m.to = n
///     /\ LET resp == [type |-> "ProviderCreateResp", node |-> n, ep |-> m.ep]
///        IN
///        /\ procAlive'   = [procAlive EXCEPT ![n] = TRUE]
///        /\ procCrashed' = [procCrashed EXCEPT ![n] = FALSE]
///        /\ msgs'        = (msgs \ {m}) \cup {resp}
///        /\ UNCHANGED <<genesisVotes, procServing, procLinkCut, procBoot, procAppliedEp,
///                       procPhase, procDrainSeq, procRingEpoch, procWriteView, procReadView,
///                       procPushing, procExpiredSeq, procAcceptedSeq, procHasCopy,
///                       ringHadCopy, crashDroppedCopy, procLastBallotSlot,
///                       procObservedVoters, procObservedBallots, procNoProgressTicks>>
///        /\ UNCHANGED leaderVars
/// ```
///
/// NodeTerminateInstance: PENDING-CODE Wave 2: provisioning, reap and termination, proposed by `TopologySlice` (plan Q2).
///
/// ```tla CommittedMembership:NodeTerminateInstance
/// \* SIDE: node
/// NodeTerminateInstance(n, m) ==
///     \* N-1(a): terminates/stops instance n on TerminateReq and reports TerminationConfirmed to leader
///     /\ AllowReplace
///     /\ m \in msgs
///     /\ m.type = "TerminateReq"
///     /\ m.to = n
///     /\ LET conf == [type |-> "TerminationConfirmed", node |-> n, boot |-> m.boot]
///        IN
///        /\ procAlive'   = [procAlive EXCEPT ![n] = FALSE]
///        /\ procCrashed' = [procCrashed EXCEPT ![n] = TRUE]
///        /\ procServing' = [procServing EXCEPT ![n] = FALSE]
///        /\ procPushing' = [procPushing EXCEPT ![n] = FALSE]
///        /\ procHasCopy' = [procHasCopy EXCEPT ![n] = FALSE]
///        /\ msgs'        = (msgs \ {m}) \cup {conf}
///        /\ UNCHANGED <<genesisVotes, procLinkCut, procBoot, procAppliedEp, procPhase,
///                       procDrainSeq, procRingEpoch, procWriteView, procReadView,
///                       procExpiredSeq, procAcceptedSeq, ringHadCopy, crashDroppedCopy,
///                       procLastBallotSlot, procObservedVoters, procObservedBallots,
///                       procNoProgressTicks>>
///        /\ UNCHANGED leaderVars
/// ```
///
/// NodeHaltSupersededLife: NO-CODE (Q3, amendment A-2): with no rejoin, no newer life of the same NodeId exists to supersede a running one (defence in depth, membership.md §10.2).
///
/// ```tla CommittedMembership:NodeHaltSupersededLife
/// \* SIDE: node
/// NodeHaltSupersededLife(n, m) ==
///     \* N-1(b) & N-5: under latest-only KV-watch delivery, a running old life that sees
///     \* a RecordUpdate with a newer bootToken halts itself before acting.
///     /\ procAlive[n]
///     /\ procBoot[n] > 0
///     /\ ~procLinkCut[n]
///     /\ m \in msgs
///     /\ m.type = "RecordUpdate"
///     /\ m.to = n
///     /\ m.boot > procBoot[n]
///     /\ procAlive'   = [procAlive EXCEPT ![n] = FALSE]
///     /\ procBoot'    = [procBoot EXCEPT ![n] = 0]
///     /\ procServing' = [procServing EXCEPT ![n] = FALSE]
///     /\ procPushing' = [procPushing EXCEPT ![n] = FALSE]
///     /\ procHasCopy' = [procHasCopy EXCEPT ![n] = FALSE]
///     /\ UNCHANGED <<genesisVotes, procCrashed, procLinkCut, procAppliedEp, procPhase,
///                    procDrainSeq, procRingEpoch, procWriteView, procReadView,
///                    procExpiredSeq, procAcceptedSeq, ringHadCopy, crashDroppedCopy,
///                    procLastBallotSlot, procObservedVoters, procObservedBallots,
///                    procNoProgressTicks, msgs>>
///     /\ UNCHANGED leaderVars
/// ```
///
/// NodeSeedCopy: ENVIRONMENT: the world the code reacts to (failures, the network, data movement, node requests); no code.
///
/// ```tla CommittedMembership:NodeSeedCopy
/// \* SIDE: node
/// NodeSeedCopy(n) ==
///     \* H-1: reads ONLY node n's own vars (NEVER reads ghost ringHadCopy!)
///     /\ (AllowDrain \/ (AllowReplace /\ ~AllowUnplanned))
///     /\ (~AllowLeaderChange \/ AllowTimeout)   \* Q-L5B-2: seeding under failover only in code_leader_fence (the only cfg with both)
///     /\ procAlive[n]
///     /\ ~procCrashed[n]
///     /\ procPhase[n] = "ACTIVE"
///     /\ ~procHasCopy[n]
///     /\ LET r == RingOf(n)
///        IN
///        /\ procHasCopy' = [procHasCopy EXCEPT ![n] = TRUE]
///        /\ ringHadCopy' = [ringHadCopy EXCEPT ![r] = @ \cup {<<n, procBoot[n]>>}]
///        /\ UNCHANGED <<genesisVotes, procAlive, procCrashed, procServing, procLinkCut, procBoot,
///                       procAppliedEp, procPhase, procDrainSeq, procRingEpoch,
///                       procWriteView, procReadView, procPushing, procExpiredSeq,
///                       procAcceptedSeq, crashDroppedCopy, procLastBallotSlot,
///                       procObservedVoters, procObservedBallots, procNoProgressTicks, msgs>>
///        /\ UNCHANGED leaderVars
/// ```
///
/// NodeSendReplicaCopy: ENVIRONMENT: the world the code reacts to (failures, the network, data movement, node requests); no code.
///
/// ```tla CommittedMembership:NodeSendReplicaCopy
/// \* SIDE: node
/// NodeSendReplicaCopy(n, dst) ==
///     \* H-1: single-process send side of replica transfer (ZERO cross-process reads/writes!)
///     /\ AllowReplace
///     /\ ~AllowUnplanned
///     /\ n # dst
///     /\ RingOf(n) = RingOf(dst)
///     /\ procAlive[n]
///     /\ ~procCrashed[n]
///     /\ ~procLinkCut[n]
///     /\ procHasCopy[n]
///     /\ dst \in procWriteView[n]
///     /\ LET repMsg == [type |-> "ReplicaCopy", from |-> n, to |-> dst, ring |-> RingOf(n)]
///        IN
///        /\ repMsg \notin msgs
///        /\ msgs' = msgs \cup {repMsg}
///        /\ UNCHANGED nodeVars
///        /\ UNCHANGED leaderVars
/// ```
///
/// NodeReceiveReplicaCopy: ENVIRONMENT: the world the code reacts to (failures, the network, data movement, node requests); no code.
///
/// ```tla CommittedMembership:NodeReceiveReplicaCopy
/// \* SIDE: node
/// NodeReceiveReplicaCopy(n, m) ==
///     \* H-1: single-process receive side of replica transfer; reports ReplicaReadyReport to leader
///     /\ AllowReplace
///     /\ procAlive[n]
///     /\ ~procCrashed[n]
///     /\ ~procLinkCut[n]
///     /\ m \in msgs
///     /\ m.type = "ReplicaCopy"
///     /\ m.to = n
///     /\ m.ring = RingOf(n)
///     /\ LET ok == procPhase[n] = "ACTIVE" /\ ~procHasCopy[n]
///            readyMsg == [type |-> "ReplicaReadyReport", from |-> n, boot |-> procBoot[n]]
///        IN
///        /\ procHasCopy' = IF ok THEN [procHasCopy EXCEPT ![n] = TRUE] ELSE procHasCopy
///        /\ ringHadCopy' = [ringHadCopy EXCEPT ![RingOf(n)] = IF ok THEN @ \cup {<<n, procBoot[n]>>} ELSE @]
///        /\ msgs'        = IF ok THEN (msgs \ {m}) \cup {readyMsg} ELSE (msgs \ {m})
///        /\ UNCHANGED <<genesisVotes, procAlive, procCrashed, procServing, procLinkCut, procBoot,
///                       procAppliedEp, procPhase, procDrainSeq, procRingEpoch,
///                       procWriteView, procReadView, procPushing, procExpiredSeq,
///                       procAcceptedSeq, crashDroppedCopy, procLastBallotSlot,
///                       procObservedVoters, procObservedBallots, procNoProgressTicks>>
///        /\ UNCHANGED leaderVars
/// ```
///
/// NodeReceiveDrainPush: ENVIRONMENT: the world the code reacts to (failures, the network, data movement, node requests); no code.
///
/// ```tla CommittedMembership:NodeReceiveDrainPush
/// \* SIDE: node
/// NodeReceiveDrainPush(recv, m) ==
///     \* N-2: receiver consumes ONLY PushReq explicitly addressed to it (`m.to = recv`)
///     /\ procAlive[recv]
///     /\ ~procCrashed[recv]
///     /\ ~procLinkCut[recv]
///     /\ m \in msgs
///     /\ m.type = "PushReq"
///     /\ m.to = recv
///     /\ m.ring = RingOf(recv)
///     /\ recv # m.from
///     /\ procRingEpoch[recv] >= m.ringEp
///     \* Receiver-side defence-in-depth fence evaluated strictly on local applied state
///     /\ LET valid == /\ procPhase[recv] = "ACTIVE"
///                     /\ m.drainSeq >= procAcceptedSeq[recv]
///                     /\ m.from \in (procReadView[recv] \ procWriteView[recv])
///        IN
///        IF ~valid THEN
///            /\ msgs' = msgs \ {m}
///            /\ UNCHANGED nodeVars
///            /\ UNCHANGED leaderVars
///        ELSE
///            LET ack == [type |-> "PushAck", to |-> m.from, drainSeq |-> m.drainSeq]
///            IN
///            /\ procHasCopy'     = [procHasCopy EXCEPT ![recv] = TRUE]
///            /\ procAcceptedSeq' = [procAcceptedSeq EXCEPT ![recv] = m.drainSeq]
///            /\ ringHadCopy'     = [ringHadCopy EXCEPT ![RingOf(recv)] = @ \cup {<<recv, procBoot[recv]>>}]
///            /\ msgs'            = (msgs \ {m}) \cup {ack}
///            /\ UNCHANGED <<genesisVotes, procAlive, procCrashed, procServing, procLinkCut, procBoot,
///                           procAppliedEp, procPhase, procDrainSeq, procRingEpoch,
///                           procWriteView, procReadView, procPushing, procExpiredSeq,
///                           crashDroppedCopy, procLastBallotSlot,
///                           procObservedVoters, procObservedBallots, procNoProgressTicks>>
///            /\ UNCHANGED leaderVars
/// ```
///
/// NodeCrash: ENVIRONMENT: the world the code reacts to (failures, the network, data movement, node requests); no code.
///
/// ```tla CommittedMembership:NodeCrash
/// \* SIDE: node
/// NodeCrash(n) ==
///     /\ AllowCrash
///     /\ procAlive[n]
///     /\ ~procCrashed[n]
///     /\ LET r == RingOf(n)
///            deadMsg == [type |-> "PeerDeadNotice", node |-> n, boot |-> procBoot[n]]
///        IN
///        /\ procAlive'        = [procAlive EXCEPT ![n] = FALSE]
///        /\ procCrashed'      = [procCrashed EXCEPT ![n] = TRUE]
///        /\ procServing'      = [procServing EXCEPT ![n] = FALSE]
///        /\ procPushing'      = [procPushing EXCEPT ![n] = FALSE]
///        /\ procHasCopy'      = [procHasCopy EXCEPT ![n] = FALSE]
///        /\ crashDroppedCopy' = [crashDroppedCopy EXCEPT ![r] =
///                                     IF procHasCopy[n] THEN @ \cup {<<n, procBoot[n]>>} ELSE @]
///        /\ msgs'             = msgs \cup {deadMsg}
///        /\ UNCHANGED <<genesisVotes, procLinkCut, procBoot, procAppliedEp, procPhase, procDrainSeq,
///                       procRingEpoch, procWriteView, procReadView, procExpiredSeq,
///                       procAcceptedSeq, ringHadCopy, procLastBallotSlot,
///                       procObservedVoters, procObservedBallots, procNoProgressTicks>>
///        /\ UNCHANGED leaderVars
/// ```
///
/// NodeSendLeaseRenew: ENVIRONMENT: the world the code reacts to (failures, the network, data movement, node requests); no code.
///
/// ```tla CommittedMembership:NodeSendLeaseRenew
/// \* SIDE: node
/// NodeSendLeaseRenew(n) ==
///     /\ AllowKvEffects
///     /\ procAlive[n]
///     /\ ~procCrashed[n]
///     /\ ~procLinkCut[n]
///     /\ procPhase[n] \in LivePhases
///     /\ LET req == [type |-> "LeaseRenew", from |-> n, boot |-> procBoot[n]]
///        IN
///        /\ req \notin msgs
///        /\ msgs' = msgs \cup {req}
///        /\ UNCHANGED nodeVars
///        /\ UNCHANGED leaderVars
/// ```
///
/// NodeSendExternalEffect: ENVIRONMENT: the world the code reacts to (failures, the network, data movement, node requests); no code.
///
/// ```tla CommittedMembership:NodeSendExternalEffect
/// \* SIDE: node
/// NodeSendExternalEffect(n) ==
///     /\ AllowKvEffects
///     /\ procAlive[n]
///     /\ ~procCrashed[n]
///     /\ ~procLinkCut[n]
///     /\ procPhase[n] \in LivePhases
///     /\ LET req == [type |-> "EffectReq", from |-> n, boot |-> procBoot[n]]
///        IN
///        /\ req \notin msgs
///        /\ msgs' = msgs \cup {req}
///        /\ UNCHANGED nodeVars
///        /\ UNCHANGED leaderVars
/// ```
///
/// NodeLinkCut: ENVIRONMENT: the world the code reacts to (failures, the network, data movement, node requests); no code.
///
/// ```tla CommittedMembership:NodeLinkCut
/// \* SIDE: node
/// NodeLinkCut(n) ==
///     /\ AllowLinkCut
///     /\ procAlive[n]
///     /\ ~procCrashed[n]
///     /\ ~procLinkCut[n]
///     /\ procLinkCut' = [procLinkCut EXCEPT ![n] = TRUE]
///     /\ UNCHANGED <<genesisVotes, procAlive, procCrashed, procServing, procBoot, procAppliedEp,
///                    procPhase, procDrainSeq, procRingEpoch, procWriteView, procReadView,
///                    procPushing, procExpiredSeq, procAcceptedSeq, procHasCopy,
///                    ringHadCopy, crashDroppedCopy, procLastBallotSlot,
///                    procObservedVoters, procObservedBallots, procNoProgressTicks, msgs>>
///     /\ UNCHANGED leaderVars
/// ```
///
/// NodeLinkHeal: ENVIRONMENT: the world the code reacts to (failures, the network, data movement, node requests); no code.
///
/// ```tla CommittedMembership:NodeLinkHeal
/// \* SIDE: node
/// NodeLinkHeal(n) ==
///     /\ AllowLinkCut
///     /\ procAlive[n]
///     /\ ~procCrashed[n]
///     /\ procLinkCut[n]
///     /\ procLinkCut' = [procLinkCut EXCEPT ![n] = FALSE]
///     /\ UNCHANGED <<genesisVotes, procAlive, procCrashed, procServing, procBoot, procAppliedEp,
///                    procPhase, procDrainSeq, procRingEpoch, procWriteView, procReadView,
///                    procPushing, procExpiredSeq, procAcceptedSeq, procHasCopy,
///                    ringHadCopy, crashDroppedCopy, procLastBallotSlot,
///                    procObservedVoters, procObservedBallots, procNoProgressTicks, msgs>>
///     /\ UNCHANGED leaderVars
/// ```
///
/// ```tla CommittedMembership:tail
/// (* ========================================================================
///  * NEXT-STATE RELATION & SPECIFICATIONS
///  * ======================================================================== *)
///
/// LeaderNext ==
///     \/ \E s \in SUBSET Nodes : LeaderGenesisAttempt(s)
///     \/ \E n \in Nodes : LeaderAdmitStatic(n)
///     \/ \E n \in Nodes : LeaderRejoinFreed(n)
///     \/ \E m \in msgs  : LeaderHandleNodeReady(m)
///     \/ \E n \in Nodes : LeaderAdmittedJoinTimeout(n)
///     \/ LeaderBroadcastHeartbeat
///     \/ \E b \in SUBSET Nodes : LeaderEmitMinorityBallot(b)
///     \/ \E n \in Nodes : LeaderRequestDrain(n)
///     \/ \E n \in Nodes : LeaderStartReplacementDrain(n)
///     \/ \E n \in Nodes : LeaderCancelQueuedDrain(n)
///     \/ \E m \in msgs  : LeaderHandleDrainReport(m)
///     \/ \E n \in Nodes : LeaderDrainHeadTimeout(n)
///     \/ \E r \in Rings, m \in msgs : LeaderPromoteAfterLeaseExpiry(r, m)
///     \/ \E n \in Nodes : LeaderQueuedDrainFail(n)
///     \/ \E n \in Nodes : LeaderCommitUnplannedDepart(n)
///     \/ \E m \in msgs  : LeaderHandlePeerDead(m)
///     \/ \E m \in msgs  : LeaderHandleReplicaReady(m)
///     \/ \E m \in msgs  : LeaderApplyLeaseRenew(m)
///     \/ \E m \in msgs  : LeaderAcceptExternalEffect(m)
///     \/ \E o \in Nodes, p \in Nodes : LeaderAllocateReplacement(o, p)
///     \/ \E n \in Nodes : LeaderDispatchProvision(n)
///     \/ \E n \in Nodes : LeaderRetryProvision(n)
///     \/ \E m \in msgs  : LeaderProviderCreateRpc(m)
///     \/ \E m \in msgs  : LeaderProviderCreateFail(m)
///     \/ \E m \in msgs  : LeaderAdmitProvisioned(m)
///     \/ \E m \in msgs  : LeaderProvisionFailedAbsent(m)
///     \/ \E n \in Nodes : LeaderRequestTerminate(n)
///     \/ \E m \in msgs  : LeaderConfirmTerminated(m)
///     \/ \E n \in Nodes : LeaderSettleFreed(n)
///     \/ \E n \in Nodes : LeaderElectReplacement(n)
///     \/ \E n \in Nodes : LeaderFailover(n)
///     \/ \E n \in Nodes : LeaderStageTx(n)
///     \/ LeaderCommitStagedTx
///     \/ LeaderDropStaleStagedTx
///
/// NodeNext ==
///     \/ \E n \in Nodes, s \in SUBSET Nodes : NodeVoteGenesis(n, s)
///     \/ \E n \in Nodes, m \in msgs : NodeInstanceStart(n, m)
///     \/ \E n \in Nodes, m \in msgs : NodeTerminateInstance(n, m)
///     \/ \E n \in Nodes, m \in msgs : NodeHaltSupersededLife(n, m)
///     \/ \E n \in Nodes, m \in msgs : NodeApplyRecord(n, m)
///     \/ \E n \in Nodes, m \in msgs : NodeApplyRingView(n, m)
///     \/ \E n \in Nodes : NodeSendNodeReady(n)
///     \/ \E n \in Nodes : NodeSeedCopy(n)
///     \/ \E n \in Nodes, d \in Nodes : NodeSendReplicaCopy(n, d)
///     \/ \E n \in Nodes, m \in msgs : NodeReceiveReplicaCopy(n, m)
///     \/ \E n \in Nodes, m \in msgs : NodeStartDrainPush(n, m)
///     \/ \E n \in Nodes, m \in msgs : NodeDropStaleDrainCommand(n, m)
///     \/ \E n \in Nodes, m \in msgs : NodeReceiveDrainPush(n, m)
///     \/ \E n \in Nodes : NodeSendDrainReportSafe(n)
///     \/ \E n \in Nodes : NodeSendDrainReportAtRisk(n)
///     \/ \E n \in Nodes, m \in msgs : NodeDropStalePushAck(n, m)
///     \/ \E n \in Nodes, m \in msgs : NodeExpireDrainLease(n, m)
///     \/ \E n \in Nodes : NodeCrash(n)
///     \/ \E n \in Nodes : NodeSendLeaseRenew(n)
///     \/ \E n \in Nodes : NodeSendExternalEffect(n)
///     \/ \E n \in Nodes, m \in msgs : NodeReceiveHeartbeat(n, m)
///     \/ \E n \in Nodes : NodeQuorumTick(n)
///     \/ \E n \in Nodes : NodeLinkCut(n)
///     \/ \E n \in Nodes : NodeLinkHeal(n)
///
/// Next == LeaderNext \/ NodeNext
///
/// Spec == Init /\ [][Next]_vars
///
/// \* Liveness fairness for drain completion (genesis votes, commit, apply, push, report, lease-fence, leader replacement)
/// DrainFairness ==
///     /\ \A n \in Nodes : WF_vars(\E s \in SUBSET Nodes : NodeVoteGenesis(n, s))
///     /\ WF_vars(\E s \in SUBSET Nodes : LeaderGenesisAttempt(s))
///     /\ \A n \in Nodes : WF_vars(LeaderElectReplacement(n))
///     /\ \A n \in Nodes : WF_vars(\E m \in msgs : NodeApplyRecord(n, m))
///     /\ \A n \in Nodes : WF_vars(\E m \in msgs : NodeApplyRingView(n, m))
///     /\ \A n \in Nodes : WF_vars(\E m \in msgs : NodeStartDrainPush(n, m))
///     /\ \A n \in Nodes : WF_vars(\E m \in msgs : NodeReceiveDrainPush(n, m))
///     /\ \A n \in Nodes : WF_vars(NodeSendDrainReportSafe(n))
///     /\ \A n \in Nodes : WF_vars(\E m \in msgs : NodeExpireDrainLease(n, m))
///     /\ WF_vars(\E m \in msgs : LeaderHandleDrainReport(m))
///     /\ \A r \in Rings : WF_vars(\E m \in msgs : LeaderPromoteAfterLeaseExpiry(r, m))
///
/// LiveDrainSpec == Spec /\ DrainFairness
///
/// \* Liveness fairness for non-vacuous quorum-loss halt
/// QuorumFairness ==
///     /\ \A n \in Nodes : WF_vars(\E s \in SUBSET Nodes : NodeVoteGenesis(n, s))
///     /\ WF_vars(\E s \in SUBSET Nodes : LeaderGenesisAttempt(s))
///     /\ \A n \in Nodes : WF_vars(\E m \in msgs : NodeApplyRecord(n, m))
///     /\ \A n \in Nodes : WF_vars(\E m \in msgs : NodeReceiveHeartbeat(n, m))
///     /\ \A n \in Nodes : WF_vars(NodeQuorumTick(n))
///
/// LiveQuorumSpec == Spec /\ QuorumFairness
///
/// (* ========================================================================
///  * HARM INVARIANTS (OVER ALL PROCESSES, REGARDLESS OF COMMITTED PHASE)
///  * ======================================================================== *)
///
/// \* 1. Harm invariant (Owner Ruling #2, H-1):
/// \* No two live processes in a ring push concurrently — INCLUDING a head already committed DEPARTED.
/// AtMostOnePusherPerRing ==
///     \A r \in Rings :
///         Cardinality({n \in RingMembers(r) : procAlive[n] /\ procPushing[n]}) <= 1
///
/// \* 2. Harm invariant (Owner Ruling #2, M-3 structural restatement):
/// \* A copy may be lost ONLY through a permitted loss event (crash holding copy, AT_RISK drain,
/// \* or unplanned departure) covering ALL un-handed-off copy-holding lives in ringHadCopy[r].
/// \* Any copy seeded or received on a live/rejoined life AFTER an AT_RISK or crash event is NOT
/// \* in PermittedLostLives(r), so it is immediately protected by NoLastCopyLoss again!
/// PermittedLostLives(r) ==
///     crashDroppedCopy[r]
///     \cup { <<n, b>> \in RingMembers(r) \X (1..MaxBoot) : b \in rec[n].atRiskLives }
///
/// NoLastCopyLoss ==
///     \A r \in Rings :
///         (ringHadCopy[r] # {} /\ ~(ringHadCopy[r] \subseteq PermittedLostLives(r)))
///         => \E n \in RingMembers(r) :
///                procHasCopy[n] /\ rec[n].phase \in {"ACTIVE", "DRAINING"}
///
/// \* 3. Harm invariant (Owner Ruling #2, H-2, M-2, N-3):
/// \* A node serves ONLY while actually delivered Heartbeat ballots in msgs for its observed slot
/// \* (s > 0) show a majority of voters and ticks < QuorumTimeout.
/// DeliveredMajorityForSlot(s) ==
///     /\ s > 0
///     /\ \E m \in msgs :
///            /\ m.type \in {"Heartbeat", "MinorityHeartbeat"}
///            /\ m.slot = s
///            /\ IsMajority(m.ballots, m.voters)
///
/// NoServingWithoutQuorum ==
///     \A n \in Nodes :
///         procServing[n] =>
///             /\ NodeBallotsShowMajority(n)
///             /\ DeliveredMajorityForSlot(procLastBallotSlot[n])
///
/// \* 3b. Heartbeat slot ratchet (C-L9-2.am4): every heartbeat the leader emits has slot committedSlot+1,
/// \* so the next heartbeat passes every node's `m.slot > procLastBallotSlot[n]` check exactly when no node
/// \* has counted a slot above the leader's. A leader whose slot restarts below a counted slot (a new leader
/// \* resetting to 0) fails here: its heartbeats are dropped and the quorum halts, the safe direction that
/// \* NoServingWithoutQuorum cannot see.
/// NextHeartbeatCountable ==
///     \A n \in Nodes : procLastBallotSlot[n] <= committedSlot
///
/// \* 4. Harm invariant (Owner Ruling #7, CTO INV-P F1):
/// \* At most one node is commanded per ring, including across leader changes.
/// ActiveCommanded(r) ==
///     IF leader = 0 THEN {} ELSE leaderPins[leader][r]
///
/// AtMostOneCommandedPerRing ==
///     \A r \in Rings : Cardinality(ActiveCommanded(r)) <= 1
///
/// \* 5. Harm invariant (Owner Ruling #7, CTO INV-P F2):
/// \* No command targets a (node, boot) life already marked Dead.
/// NeverCommandDeadLife ==
///     \A r \in Rings : ActiveCommanded(r) \cap deadLives = {}
///
/// (* ========================================================================
///  * SUPPORTING SAFETY & REPRESENTATION INVARIANTS
///  * ======================================================================== *)
///
/// UniqueGenesisIncarnation ==
///     Cardinality(genesisIncarnations) <= 1
///
/// NoLeaseForDepartedNode ==
///     \A n \in Nodes : nodeLease[n] => rec[n].phase \in LivePhases
///
/// \* Two-writer persistent-state invariant (H-3)
/// NoEffectOwnedByDeparted ==
///     \A n \in Nodes : kvOwned[n] => rec[n].phase \in LivePhases
///
/// AtMostOneCreatePerNode ==
///     \A n \in Nodes : effectiveCreates[n] <= 1
///
/// \* N-1(a) & M-5: FREED record never coexists with a live running process/VM (zero oracle reads!)
/// FreedHasNoLiveInstance ==
///     \A n \in Nodes : rec[n].phase = "FREED" => ~procAlive[n]
///
/// \* M-3 (REPLACE): make-before-break replacement holds a replica copy before old node drains
/// ReplacementHasCopyBeforeDrain ==
///     \A n \in Nodes :
///         IF rec[n].phase = "DRAINING" /\ rec[n].replacedBy # 0
///         THEN LET repN == rec[n].replacedBy
///              IN \/ procHasCopy[repN]
///                 \/ crashDroppedCopy[RingOf(n)] # {}
///                 \/ rec[repN].phase \notin {"ACTIVE", "DRAINING"}
///         ELSE TRUE
///
/// \* Committed DHT view agreement for every observer
/// DhtMatchesCommittedActive ==
///     \A n \in Nodes :
///         IF procRingEpoch[n] = 0 THEN TRUE
///         ELSE /\ procRingEpoch[n] <= Len(ringWriteHist[RingOf(n)])
///              /\ procWriteView[n] = ringWriteHist[RingOf(n)][procRingEpoch[n]]
///              /\ procReadView[n]  = ringReadHist[RingOf(n)][procRingEpoch[n]]
///
/// \* Q-L5B-2: the committed ringEpoch indexes the committed view history, one epoch per view.
/// \* A ringEpoch lost or re-derived lower on activation re-issues an epoch nodes already applied.
/// RingEpochIndexesHistory ==
///     \A r \in Rings : ringEpoch[r] = Len(ringWriteHist[r]) /\ ringEpoch[r] = Len(ringReadHist[r])
///
/// \* Q-L5B-2: the next drainSeq of a ring stays above every drainSeq a receiver of that ring accepted,
/// \* so a new drain's PushReq passes the receiver ratchet (NodeReceiveDrainPush) across leader tenures.
/// NextDrainSeqAboveAccepted ==
///     \A n \in Nodes : procAcceptedSeq[n] < nextDrainSeq[RingOf(n)]
///
/// \* M-4: latest committed read view retains every ACTIVE/DRAINING copy holder
/// CopyHolderInCommittedReadView ==
///     \A r \in Rings :
///         IF ringEpoch[r] = 0 THEN TRUE
///         ELSE \A n \in RingMembers(r) :
///                 (procHasCopy[n] /\ rec[n].phase \in {"ACTIVE", "DRAINING"})
///                 => n \in ringReadHist[r][ringEpoch[r]]
///
/// \* Action properties (checked via PROPERTIES)
/// RecordEpochStepMonotonic ==
///     [][\A n \in Nodes :
///         (rec'[n] # rec[n]) => (rec'[n].ep = rec[n].ep + 1)]_vars
///
/// RecordTermMonotonic ==
///     [][\A n \in Nodes : rec'[n].term >= rec[n].term]_vars
///
/// DepartedNeverResurrects ==
///     [][\A n \in Nodes :
///         (rec[n].phase = "DEPARTED")
///         => (rec'[n].phase \in {"DEPARTED", "TERMINATED", "FREED"})]_vars
///
/// DepartedDrainOutcomeImmutable ==
///     [][\A n \in Nodes :
///         (rec[n].phase = "DEPARTED")
///         => (rec'[n].drainOutcome = rec[n].drainOutcome)]_vars
///
/// \* Monotonicity tripwire (L-7)
/// DhtViewMonotonic ==
///     [][\A n \in Nodes : procRingEpoch'[n] >= procRingEpoch[n]]_vars
///
/// (* ========================================================================
///  * NON-VACUOUS LIVENESS PROPERTIES (Owner Ruling #3)
///  * ======================================================================== *)
///
/// GenesisEventuallyCommits ==
///     <>genesisCommitted
///
/// DrainEventuallyCompletes ==
///     \A n \in Nodes :
///         []((rec[n].phase = "DRAINING") => <>(rec[n].phase \in {"ACTIVE", "DEPARTED"}))
///
/// SafeDrainEventuallySafeHalt ==
///     \A n \in Nodes :
///         []((rec[n].phase = "DRAINING")
///            => <>(rec[n].phase = "DEPARTED" /\ rec[n].drainOutcome = "SAFE_HALT"))
///
/// \* Non-vacuous: outer [], premise procAlive /\ procServing /\ []procLinkCut is reachable
/// MinorityEventuallyHalts ==
///     \A n \in Nodes :
///         []((procAlive[n] /\ procServing[n] /\ []procLinkCut[n])
///            => <>(~procServing[n]))
/// ```
///
/// ```tlacfg CommittedMembership:code_cancel
/// \* Passing safety config (split from code_drain, N-4):
/// \* Queued non-head drain cancellation and CancelActiveHead fast trace.
/// SPECIFICATION Spec
///
/// CONSTANTS
///     Nodes               = {1, 2, 3}
///     Rings               = {1}
///     RingAssign          <- SingleRingAssign
///     MaxEpoch            = 4
///     MaxTerm             = 2
///     MaxBoot             = 1
///     MaxDrainSeq         = 2
///     MaxSlot             = 1
///     QuorumTimeout       = 2
///     GenesisMode         = "full"
///     AllowDrain          = TRUE
///     AllowCancel         = TRUE
///     AllowTimeout        = FALSE
///     AllowAtRiskReport   = FALSE
///     AllowCrash          = FALSE
///     AllowUnplanned      = FALSE
///     AllowLeaderChange   = FALSE
///     AllowReplace        = FALSE
///     AllowKvEffects      = FALSE
///     AllowLinkCut        = FALSE
///     AllowMinorityBallot = FALSE
///
/// INVARIANTS
///     AtMostOnePusherPerRing
///     NoLastCopyLoss
///     NoServingWithoutQuorum
///     AtMostOneCommandedPerRing
///     NeverCommandDeadLife
///     UniqueGenesisIncarnation
///     DhtMatchesCommittedActive
///     CopyHolderInCommittedReadView
///     RingEpochIndexesHistory
///     NextDrainSeqAboveAccepted
///
/// PROPERTIES
///     RecordEpochStepMonotonic
///     RecordTermMonotonic
///     DepartedNeverResurrects
///     DepartedDrainOutcomeImmutable
///     DhtViewMonotonic
/// ```
///
/// ```tlacfg CommittedMembership:code_crash
/// \* Passing safety config: node crash + PeerDeadNotice (CTO INV-P F2 Dead-edge
/// \* clearing and NeverCommandDeadLife) + NoLastCopyLoss crash-ghost accounting + timeout.
/// SPECIFICATION Spec
///
/// CONSTANTS
///     Nodes               = {1, 2, 3}
///     Rings               = {1}
///     RingAssign          <- SingleRingAssign
///     MaxEpoch            = 4
///     MaxTerm             = 2
///     MaxBoot             = 1
///     MaxDrainSeq         = 1
///     MaxSlot             = 1
///     QuorumTimeout       = 2
///     GenesisMode         = "full"
///     AllowDrain          = TRUE
///     AllowCancel         = FALSE
///     AllowTimeout        = TRUE
///     AllowAtRiskReport   = TRUE
///     AllowCrash          = TRUE
///     AllowUnplanned      = FALSE
///     AllowLeaderChange   = FALSE
///     AllowReplace        = FALSE
///     AllowKvEffects      = FALSE
///     AllowLinkCut        = FALSE
///     AllowMinorityBallot = FALSE
///
/// INVARIANTS
///     AtMostOnePusherPerRing
///     NoLastCopyLoss
///     NoServingWithoutQuorum
///     AtMostOneCommandedPerRing
///     NeverCommandDeadLife
///     UniqueGenesisIncarnation
///     DhtMatchesCommittedActive
///     CopyHolderInCommittedReadView
///     RingEpochIndexesHistory
///     NextDrainSeqAboveAccepted
///
/// PROPERTIES
///     RecordEpochStepMonotonic
///     RecordTermMonotonic
///     DepartedNeverResurrects
///     DepartedDrainOutcomeImmutable
///     DhtViewMonotonic
/// ```
///
/// ```tlacfg CommittedMembership:code_drain
/// \* Passing safety config (split from cancel for fast completion, N-4):
/// \* Single-ring INV-L1 drain, timeout lease-fence, addressed PushReq (N-2),
/// \* NoLastCopyLoss over live holders, NoNodeLeaseStop & PromoteNoLeaseWait fast traces.
/// SPECIFICATION Spec
///
/// CONSTANTS
///     Nodes               = {1, 2, 3}
///     Rings               = {1}
///     RingAssign          <- SingleRingAssign
///     MaxEpoch            = 4
///     MaxTerm             = 2
///     MaxBoot             = 1
///     MaxDrainSeq         = 2
///     MaxSlot             = 1
///     QuorumTimeout       = 2
///     GenesisMode         = "full"
///     AllowDrain          = TRUE
///     AllowCancel         = FALSE
///     AllowTimeout        = TRUE
///     AllowAtRiskReport   = FALSE
///     AllowCrash          = FALSE
///     AllowUnplanned      = FALSE
///     AllowLeaderChange   = FALSE
///     AllowReplace        = FALSE
///     AllowKvEffects      = FALSE
///     AllowLinkCut        = FALSE
///     AllowMinorityBallot = FALSE
///
/// INVARIANTS
///     AtMostOnePusherPerRing
///     NoLastCopyLoss
///     NoServingWithoutQuorum
///     AtMostOneCommandedPerRing
///     NeverCommandDeadLife
///     UniqueGenesisIncarnation
///     DhtMatchesCommittedActive
///     CopyHolderInCommittedReadView
///     RingEpochIndexesHistory
///     NextDrainSeqAboveAccepted
///
/// PROPERTIES
///     RecordEpochStepMonotonic
///     RecordTermMonotonic
///     DepartedNeverResurrects
///     DepartedDrainOutcomeImmutable
///     DhtViewMonotonic
/// ```
///
/// ```tlacfg CommittedMembership:code_fences
/// \* Passing safety config: KV applier NodeLeaseKey fence (NoLeaseForDepartedNode)
/// \* and persistent KV external effect ownership fence (NoEffectOwnedByDeparted, H-3).
/// SPECIFICATION Spec
///
/// CONSTANTS
///     Nodes               = {1, 2, 3}
///     Rings               = {1}
///     RingAssign          <- SingleRingAssign
///     MaxEpoch            = 4
///     MaxTerm             = 2
///     MaxBoot             = 1
///     MaxDrainSeq         = 1
///     MaxSlot             = 1
///     QuorumTimeout       = 2
///     GenesisMode         = "full"
///     AllowDrain          = FALSE
///     AllowCancel         = FALSE
///     AllowTimeout        = FALSE
///     AllowAtRiskReport   = FALSE
///     AllowCrash          = FALSE
///     AllowUnplanned      = TRUE
///     AllowLeaderChange   = FALSE
///     AllowReplace        = FALSE
///     AllowKvEffects      = TRUE
///     AllowLinkCut        = FALSE
///     AllowMinorityBallot = FALSE
///
/// INVARIANTS
///     RingEpochIndexesHistory
///     NextDrainSeqAboveAccepted
///     NoLeaseForDepartedNode
///     NoEffectOwnedByDeparted
///     NoServingWithoutQuorum
///     UniqueGenesisIncarnation
///
/// PROPERTIES
///     RecordEpochStepMonotonic
///     RecordTermMonotonic
///     DepartedNeverResurrects
/// ```
///
/// ```tlacfg CommittedMembership:code_genesis
/// \* Passing safety config: message-based genesis majority pruning (GenesisMinorityPrune
/// \* now non-equivalent), durable per-seed vote, static admission, and StaleNodeReady.
/// SPECIFICATION Spec
///
/// CONSTANTS
///     Nodes               = {1, 2, 3}
///     Rings               = {1}
///     RingAssign          <- SingleRingAssign
///     MaxEpoch            = 3
///     MaxTerm             = 2
///     MaxBoot             = 1
///     MaxDrainSeq         = 1
///     MaxSlot             = 1
///     QuorumTimeout       = 2
///     GenesisMode         = "any"
///     AllowDrain          = FALSE
///     AllowCancel         = FALSE
///     AllowTimeout        = FALSE
///     AllowAtRiskReport   = FALSE
///     AllowCrash          = FALSE
///     AllowUnplanned      = TRUE
///     AllowLeaderChange   = FALSE
///     AllowReplace        = FALSE
///     AllowKvEffects      = FALSE
///     AllowLinkCut        = FALSE
///     AllowMinorityBallot = FALSE
///
/// INVARIANTS
///     RingEpochIndexesHistory
///     NextDrainSeqAboveAccepted
///     UniqueGenesisIncarnation
///     NoServingWithoutQuorum
///     AtMostOneCommandedPerRing
///     NeverCommandDeadLife
///     DhtMatchesCommittedActive
///
/// PROPERTIES
///     RecordEpochStepMonotonic
///     RecordTermMonotonic
///     DepartedNeverResurrects
///     DhtViewMonotonic
/// ```
///
/// ```tlacfg CommittedMembership:code_leader
/// \* Passing safety config (M-2/M-6):
/// \* 3-term leader failover (L1 -> L2 -> L1, MaxTerm=3) with active drain, CTO INV-P whole-set
/// \* pin re-projection (kills StalePinLeaderChange), and stagedTx term fencing (kills StaleStagedCommit).
/// SPECIFICATION Spec
///
/// CONSTANTS
///     Nodes               = {1, 2, 3}
///     Rings               = {1}
///     RingAssign          <- SingleRingAssign
///     MaxEpoch            = 3
///     MaxTerm             = 3
///     MaxBoot             = 1
///     MaxDrainSeq         = 1
///     MaxSlot             = 1
///     QuorumTimeout       = 2
///     GenesisMode         = "full"
///     AllowDrain          = TRUE
///     AllowCancel         = FALSE
///     AllowTimeout        = FALSE
///     AllowAtRiskReport   = FALSE
///     AllowCrash          = FALSE
///     AllowUnplanned      = FALSE
///     AllowLeaderChange   = TRUE
///     AllowReplace        = FALSE
///     AllowKvEffects      = FALSE
///     AllowLinkCut        = FALSE
///     AllowMinorityBallot = FALSE
///
/// INVARIANTS
///     AtMostOnePusherPerRing
///     NoLastCopyLoss
///     NoServingWithoutQuorum
///     AtMostOneCommandedPerRing
///     NeverCommandDeadLife
///     UniqueGenesisIncarnation
///     DhtMatchesCommittedActive
///     CopyHolderInCommittedReadView
///     RingEpochIndexesHistory
///     NextDrainSeqAboveAccepted
///
/// PROPERTIES
///     RecordEpochStepMonotonic
///     RecordTermMonotonic
///     DepartedNeverResurrects
///     DepartedDrainOutcomeImmutable
///     DhtViewMonotonic
/// ```
///
/// ```tlacfg CommittedMembership:code_leader_fence
/// \* Passing safety config (Q-L5B-2): leader failover with a head timeout and a 2-deep drain queue, so the
/// \* push-lease fence, nextDrainSeq and ringEpoch are all live across an activation. Base of the *LostOnFailover
/// \* and DrainSeqFromDraining mutants.
/// SPECIFICATION Spec
///
/// CONSTANTS
///     Nodes               = {1, 2, 3}
///     Rings               = {1}
///     RingAssign          <- SingleRingAssign
///     MaxEpoch            = 3
///     MaxTerm             = 2
///     MaxBoot             = 1
///     MaxDrainSeq         = 2
///     MaxSlot             = 1
///     QuorumTimeout       = 2
///     GenesisMode         = "full"
///     AllowDrain          = TRUE
///     AllowCancel         = FALSE
///     AllowTimeout        = TRUE
///     AllowAtRiskReport   = FALSE
///     AllowCrash          = FALSE
///     AllowUnplanned      = FALSE
///     AllowLeaderChange   = TRUE
///     AllowReplace        = FALSE
///     AllowKvEffects      = FALSE
///     AllowLinkCut        = FALSE
///     AllowMinorityBallot = FALSE
///
///
/// INVARIANTS
///     AtMostOnePusherPerRing
///     NoLastCopyLoss
///     NoServingWithoutQuorum
///     AtMostOneCommandedPerRing
///     NeverCommandDeadLife
///     UniqueGenesisIncarnation
///     DhtMatchesCommittedActive
///     CopyHolderInCommittedReadView
///     RingEpochIndexesHistory
///     NextDrainSeqAboveAccepted
///
/// PROPERTIES
///     RecordEpochStepMonotonic
///     RecordTermMonotonic
///     DepartedNeverResurrects
///     DepartedDrainOutcomeImmutable
///     DhtViewMonotonic
/// ```
///
/// ```tlacfg CommittedMembership:code_leader_fence_d1
/// \* Reduced exhaustive companion of code_leader_fence (C-L5B-4): same actions and flags, MaxDrainSeq 1 (1-deep queue).
/// \* Smaller Nodes or MaxEpoch hide CMmutDrainSeqFromAllRecords; this shrink keeps it RED. Gates the L5b merge.
/// SPECIFICATION Spec
///
/// CONSTANTS
///     Nodes               = {1, 2, 3}
///     Rings               = {1}
///     RingAssign          <- SingleRingAssign
///     MaxEpoch            = 3
///     MaxTerm             = 2
///     MaxBoot             = 1
///     MaxDrainSeq         = 1
///     MaxSlot             = 1
///     QuorumTimeout       = 2
///     GenesisMode         = "full"
///     AllowDrain          = TRUE
///     AllowCancel         = FALSE
///     AllowTimeout        = TRUE
///     AllowAtRiskReport   = FALSE
///     AllowCrash          = FALSE
///     AllowUnplanned      = FALSE
///     AllowLeaderChange   = TRUE
///     AllowReplace        = FALSE
///     AllowKvEffects      = FALSE
///     AllowLinkCut        = FALSE
///     AllowMinorityBallot = FALSE
///
///
/// INVARIANTS
///     AtMostOnePusherPerRing
///     NoLastCopyLoss
///     NoServingWithoutQuorum
///     AtMostOneCommandedPerRing
///     NeverCommandDeadLife
///     UniqueGenesisIncarnation
///     DhtMatchesCommittedActive
///     CopyHolderInCommittedReadView
///     RingEpochIndexesHistory
///     NextDrainSeqAboveAccepted
///
/// PROPERTIES
///     RecordEpochStepMonotonic
///     RecordTermMonotonic
///     DepartedNeverResurrects
///     DepartedDrainOutcomeImmutable
///     DhtViewMonotonic
/// ```
///
/// ```tlacfg CommittedMembership:code_leader_tx
/// \* Passing safety config (M-2 split from code_leader):
/// \* 3-term leader failover (L1 -> L2 -> L1, MaxTerm=3) + stagedTx term fencing
/// \* (RecordTermMonotonic falsifiable by StaleStagedCommit without drain state explosion).
/// SPECIFICATION Spec
///
/// CONSTANTS
///     Nodes               = {1, 2, 3}
///     Rings               = {1}
///     RingAssign          <- SingleRingAssign
///     MaxEpoch            = 3
///     MaxTerm             = 3
///     MaxBoot             = 1
///     MaxDrainSeq         = 1
///     MaxSlot             = 1
///     QuorumTimeout       = 2
///     GenesisMode         = "full"
///     AllowDrain          = FALSE
///     AllowCancel         = FALSE
///     AllowTimeout        = FALSE
///     AllowAtRiskReport   = FALSE
///     AllowCrash          = FALSE
///     AllowUnplanned      = FALSE
///     AllowLeaderChange   = TRUE
///     AllowReplace        = FALSE
///     AllowKvEffects      = FALSE
///     AllowLinkCut        = FALSE
///     AllowMinorityBallot = FALSE
///
/// INVARIANTS
///     RingEpochIndexesHistory
///     NextDrainSeqAboveAccepted
///     AtMostOneCommandedPerRing
///     NeverCommandDeadLife
///     UniqueGenesisIncarnation
///     DhtMatchesCommittedActive
///
/// PROPERTIES
///     RecordEpochStepMonotonic
///     RecordTermMonotonic
///     DhtViewMonotonic
/// ```
///
/// ```tlacfg CommittedMembership:code_lifecycle
/// \* Passing safety config (M-2 split — provisioning, termination & freed lifecycle):
/// \* Intent-before-RPC + idempotent retries (AtMostOneCreatePerNode),
/// \* real VM startup/termination observation (FreedHasNoLiveInstance over ~procAlive),
/// \* join-timeout and unplanned departure. Make-before-break REPLACE drain split into code_replace.cfg.
/// SPECIFICATION Spec
///
/// CONSTANTS
///     Nodes               = {1, 2, 3}
///     Rings               = {1}
///     RingAssign          <- SingleRingAssign
///     MaxEpoch            = 4
///     MaxTerm             = 1
///     MaxBoot             = 1
///     MaxDrainSeq         = 1
///     MaxSlot             = 1
///     QuorumTimeout       = 2
///     GenesisMode         = "two"
///     AllowDrain          = FALSE
///     AllowCancel         = FALSE
///     AllowTimeout        = FALSE
///     AllowAtRiskReport   = FALSE
///     AllowCrash          = FALSE
///     AllowUnplanned      = TRUE
///     AllowLeaderChange   = FALSE
///     AllowReplace        = TRUE
///     AllowKvEffects      = FALSE
///     AllowLinkCut        = FALSE
///     AllowMinorityBallot = FALSE
///
/// INVARIANTS
///     NoLastCopyLoss
///     AtMostOneCommandedPerRing
///     NeverCommandDeadLife
///     UniqueGenesisIncarnation
///     AtMostOneCreatePerNode
///     FreedHasNoLiveInstance
///     DhtMatchesCommittedActive
///     CopyHolderInCommittedReadView
///     RingEpochIndexesHistory
///     NextDrainSeqAboveAccepted
///
/// PROPERTIES
///     RecordEpochStepMonotonic
///     RecordTermMonotonic
///     DepartedNeverResurrects
///     DepartedDrainOutcomeImmutable
///     DhtViewMonotonic
/// ```
///
/// ```tlacfg CommittedMembership:code_multiring
/// \* Passing safety config: two disjoint storage rings (Ring 1 = {1,2}, Ring 2 = {3,4})
/// \* proving per-ring INV-L1 and INV-P isolation across concurrent rings.
/// SPECIFICATION Spec
///
/// CONSTANTS
///     Nodes               = {1, 2, 3, 4}
///     Rings               = {1, 2}
///     RingAssign          <- TwoRingAssign
///     MaxEpoch            = 4
///     MaxTerm             = 2
///     MaxBoot             = 1
///     MaxDrainSeq         = 1
///     MaxSlot             = 1
///     QuorumTimeout       = 2
///     GenesisMode         = "full"
///     AllowDrain          = TRUE
///     AllowCancel         = FALSE
///     AllowTimeout        = FALSE
///     AllowAtRiskReport   = FALSE
///     AllowCrash          = FALSE
///     AllowUnplanned      = FALSE
///     AllowLeaderChange   = FALSE
///     AllowReplace        = FALSE
///     AllowKvEffects      = FALSE
///     AllowLinkCut        = FALSE
///     AllowMinorityBallot = FALSE
///
/// INVARIANTS
///     AtMostOnePusherPerRing
///     NoLastCopyLoss
///     NoServingWithoutQuorum
///     AtMostOneCommandedPerRing
///     NeverCommandDeadLife
///     UniqueGenesisIncarnation
///     DhtMatchesCommittedActive
///     CopyHolderInCommittedReadView
///     RingEpochIndexesHistory
///     NextDrainSeqAboveAccepted
///
/// PROPERTIES
///     RecordEpochStepMonotonic
///     RecordTermMonotonic
///     DepartedNeverResurrects
///     DepartedDrainOutcomeImmutable
///     DhtViewMonotonic
/// ```
///
/// ```tlacfg CommittedMembership:code_quorum_echo
/// \* Passing safety config (N-3 / M-2): verifies NoServingWithoutQuorum across
/// \* AllowLeaderChange=TRUE + RecordUpdate after MinorityHeartbeat (CMprbRecordBallotEcho).
/// SPECIFICATION Spec
///
/// CONSTANTS
///     Nodes               = {1, 2, 3}
///     Rings               = {1}
///     RingAssign          <- SingleRingAssign
///     MaxEpoch            = 2
///     MaxTerm             = 2
///     MaxBoot             = 1
///     MaxDrainSeq         = 1
///     MaxSlot             = 2
///     QuorumTimeout       = 1
///     GenesisMode         = "full"
///     AllowDrain          = FALSE
///     AllowCancel         = FALSE
///     AllowTimeout        = FALSE
///     AllowAtRiskReport   = FALSE
///     AllowCrash          = FALSE
///     AllowUnplanned      = FALSE
///     AllowLeaderChange   = TRUE
///     AllowReplace        = FALSE
///     AllowKvEffects      = FALSE
///     AllowLinkCut        = TRUE
///     AllowMinorityBallot = TRUE
///
/// INVARIANTS
///     RingEpochIndexesHistory
///     NextDrainSeqAboveAccepted
///     NoServingWithoutQuorum
///     UniqueGenesisIncarnation
///     DhtMatchesCommittedActive
///     NextHeartbeatCountable
/// ```
///
/// ```tlacfg CommittedMembership:code_rejoin
/// \* Passing safety config (N-1 fixed): observed termination + second-life rejoin
/// \* (FREED -> ADMITTED, MaxBoot=2) with FreedHasNoLiveInstance over ~procAlive[n]
/// \* and NodeHaltSupersededLife under latest-only KV-watch delivery.
/// SPECIFICATION Spec
///
/// CONSTANTS
///     Nodes               = {1, 2}
///     Rings               = {1}
///     RingAssign          <- SingleRingAssign
///     MaxEpoch            = 6
///     MaxTerm             = 2
///     MaxBoot             = 2
///     MaxDrainSeq         = 1
///     MaxSlot             = 1
///     QuorumTimeout       = 2
///     GenesisMode         = "full"
///     AllowDrain          = TRUE
///     AllowCancel         = FALSE
///     AllowTimeout        = TRUE
///     AllowAtRiskReport   = FALSE
///     AllowCrash          = FALSE
///     AllowUnplanned      = FALSE
///     AllowLeaderChange   = FALSE
///     AllowReplace        = TRUE
///     AllowKvEffects      = FALSE
///     AllowLinkCut        = FALSE
///     AllowMinorityBallot = FALSE
///
/// INVARIANTS
///     RingEpochIndexesHistory
///     NextDrainSeqAboveAccepted
///     AtMostOnePusherPerRing
///     NoLastCopyLoss
///     AtMostOneCommandedPerRing
///     NeverCommandDeadLife
///     UniqueGenesisIncarnation
///     FreedHasNoLiveInstance
///     DhtMatchesCommittedActive
///
/// PROPERTIES
///     RecordEpochStepMonotonic
///     DepartedNeverResurrects
///     DepartedDrainOutcomeImmutable
///     DhtViewMonotonic
/// ```
///
/// ```tlacfg CommittedMembership:code_replace
/// \* Passing safety config (M-2 split from code_lifecycle — make-before-break REPLACE):
/// \* Provision replacement node 3 -> ACTIVE -> ReplicaCopy -> ReplicaReadyReport ->
/// \* LeaderStartReplacementDrain -> drain push -> SAFE_HALT (ReplacementHasCopyBeforeDrain).
/// SPECIFICATION Spec
///
/// CONSTANTS
///     Nodes               = {1, 2, 3}
///     Rings               = {1}
///     RingAssign          <- SingleRingAssign
///     MaxEpoch            = 4
///     MaxTerm             = 1
///     MaxBoot             = 1
///     MaxDrainSeq         = 1
///     MaxSlot             = 1
///     QuorumTimeout       = 2
///     GenesisMode         = "two"
///     AllowDrain          = FALSE
///     AllowCancel         = FALSE
///     AllowTimeout        = FALSE
///     AllowAtRiskReport   = FALSE
///     AllowCrash          = FALSE
///     AllowUnplanned      = FALSE
///     AllowLeaderChange   = FALSE
///     AllowReplace        = TRUE
///     AllowKvEffects      = FALSE
///     AllowLinkCut        = FALSE
///     AllowMinorityBallot = FALSE
///
/// INVARIANTS
///     AtMostOnePusherPerRing
///     NoLastCopyLoss
///     AtMostOneCommandedPerRing
///     NeverCommandDeadLife
///     UniqueGenesisIncarnation
///     AtMostOneCreatePerNode
///     FreedHasNoLiveInstance
///     ReplacementHasCopyBeforeDrain
///     DhtMatchesCommittedActive
///     CopyHolderInCommittedReadView
///     RingEpochIndexesHistory
///     NextDrainSeqAboveAccepted
///
/// PROPERTIES
///     RecordEpochStepMonotonic
///     DepartedNeverResurrects
///     DepartedDrainOutcomeImmutable
///     DhtViewMonotonic
/// ```
///
/// ```tlacfg CommittedMembership:code_two_unplanned
/// \* Passing safety config (OD-14(a) / M-3): two unplanned departures (timeout + crash)
/// \* with per-life NoLastCopyLoss (everHeld \ reclaimed \subseteq lostUnplanned);
/// \* copies seeded or received on surviving/rejoined lives remain protected.
/// SPECIFICATION Spec
///
/// CONSTANTS
///     Nodes               = {1, 2, 3}
///     Rings               = {1}
///     RingAssign          <- SingleRingAssign
///     MaxEpoch            = 3
///     MaxTerm             = 1
///     MaxBoot             = 1
///     MaxDrainSeq         = 1
///     MaxSlot             = 1
///     QuorumTimeout       = 2
///     GenesisMode         = "full"
///     AllowDrain          = TRUE
///     AllowCancel         = FALSE
///     AllowTimeout        = TRUE
///     AllowAtRiskReport   = FALSE
///     AllowCrash          = TRUE
///     AllowUnplanned      = FALSE
///     AllowLeaderChange   = FALSE
///     AllowReplace        = FALSE
///     AllowKvEffects      = FALSE
///     AllowLinkCut        = FALSE
///     AllowMinorityBallot = FALSE
///
/// INVARIANTS
///     AtMostOnePusherPerRing
///     NoLastCopyLoss
///     AtMostOneCommandedPerRing
///     NeverCommandDeadLife
///     UniqueGenesisIncarnation
///     DhtMatchesCommittedActive
///     CopyHolderInCommittedReadView
///     RingEpochIndexesHistory
///     NextDrainSeqAboveAccepted
///
/// PROPERTIES
///     RecordEpochStepMonotonic
///     DepartedNeverResurrects
///     DepartedDrainOutcomeImmutable
///     DhtViewMonotonic
/// ```
///
/// ```tlacfg CommittedMembership:live_drain
/// \* Passing liveness config (M-5 fixed — MaxTerm=2 enables LeaderElectReplacement):
/// \* Premise: a replacement leader can be elected if the current leader departs as drain head
/// \* (earned by WF_vars(LeaderElectReplacement) in DrainFairness at MaxTerm=2; spontaneous
/// \* LeaderFailover/LeaderStageTx stays AllowLeaderChange=FALSE and is verified in code_leader).
/// \* Checks GenesisEventuallyCommits and DrainEventuallyCompletes with head timeouts & lease-window expiry.
/// \* (2-deep drain queue liveness is verified in live_safedrain.cfg at MaxDrainSeq=2, MaxEpoch=4.)
/// SPECIFICATION LiveDrainSpec
///
/// CONSTANTS
///     Nodes               = {1, 2, 3}
///     Rings               = {1}
///     RingAssign          <- SingleRingAssign
///     MaxEpoch            = 3
///     MaxTerm             = 2
///     MaxBoot             = 1
///     MaxDrainSeq         = 1
///     MaxSlot             = 1
///     QuorumTimeout       = 2
///     GenesisMode         = "full"
///     AllowDrain          = TRUE
///     AllowCancel         = FALSE
///     AllowTimeout        = TRUE
///     AllowAtRiskReport   = FALSE
///     AllowCrash          = FALSE
///     AllowUnplanned      = FALSE
///     AllowLeaderChange   = FALSE
///     AllowReplace        = FALSE
///     AllowKvEffects      = FALSE
///     AllowLinkCut        = FALSE
///     AllowMinorityBallot = FALSE
///
/// INVARIANTS
///     AtMostOnePusherPerRing
///     NoLastCopyLoss
///     AtMostOneCommandedPerRing
///     NeverCommandDeadLife
///     UniqueGenesisIncarnation
///     DhtMatchesCommittedActive
///     CopyHolderInCommittedReadView
///
/// PROPERTIES
///     GenesisEventuallyCommits
///     DrainEventuallyCompletes
/// ```
///
/// ```tlacfg CommittedMembership:live_quorum
/// \* Passing safety + non-vacuous liveness config for the node-side quorum monitor (M-2):
/// \* Restored fast bounds (AllowLeaderChange=FALSE, MaxEpoch=2, MaxTerm=1); leader-change
/// \* RecordUpdate echo check moved to dedicated CommittedMembership_code_quorum_echo.cfg.
/// SPECIFICATION LiveQuorumSpec
///
/// CONSTANTS
///     Nodes               = {1, 2, 3}
///     Rings               = {1}
///     RingAssign          <- SingleRingAssign
///     MaxEpoch            = 2
///     MaxTerm             = 1
///     MaxBoot             = 1
///     MaxDrainSeq         = 1
///     MaxSlot             = 2
///     QuorumTimeout       = 2
///     GenesisMode         = "full"
///     AllowDrain          = FALSE
///     AllowCancel         = FALSE
///     AllowTimeout        = FALSE
///     AllowAtRiskReport   = FALSE
///     AllowCrash          = FALSE
///     AllowUnplanned      = FALSE
///     AllowLeaderChange   = FALSE
///     AllowReplace        = FALSE
///     AllowKvEffects      = FALSE
///     AllowLinkCut        = TRUE
///     AllowMinorityBallot = TRUE
///
/// INVARIANTS
///     NoServingWithoutQuorum
///     UniqueGenesisIncarnation
///     DhtMatchesCommittedActive
///
/// PROPERTIES
///     GenesisEventuallyCommits
///     MinorityEventuallyHalts
/// ```
///
/// ```tlacfg CommittedMembership:live_safedrain
/// \* Passing liveness config (N-2 fixed via addressed PushReq):
/// \* SafeDrainEventuallySafeHalt at MaxDrainSeq=2.
/// SPECIFICATION LiveDrainSpec
///
/// CONSTANTS
///     Nodes               = {1, 2, 3}
///     Rings               = {1}
///     RingAssign          <- SingleRingAssign
///     MaxEpoch            = 4
///     MaxTerm             = 3
///     MaxBoot             = 1
///     MaxDrainSeq         = 2
///     MaxSlot             = 1
///     QuorumTimeout       = 2
///     GenesisMode         = "full"
///     AllowDrain          = TRUE
///     AllowCancel         = FALSE
///     AllowTimeout        = FALSE
///     AllowAtRiskReport   = FALSE
///     AllowCrash          = FALSE
///     AllowUnplanned      = FALSE
///     AllowLeaderChange   = FALSE
///     AllowReplace        = FALSE
///     AllowKvEffects      = FALSE
///     AllowLinkCut        = FALSE
///     AllowMinorityBallot = FALSE
///
/// INVARIANTS
///     AtMostOnePusherPerRing
///     NoLastCopyLoss
///     NoServingWithoutQuorum
///     AtMostOneCommandedPerRing
///     NeverCommandDeadLife
///     UniqueGenesisIncarnation
///     DhtMatchesCommittedActive
///     CopyHolderInCommittedReadView
///
/// PROPERTIES
///     GenesisEventuallyCommits
///     SafeDrainEventuallySafeHalt
///     RecordEpochStepMonotonic
///     DepartedNeverResurrects
///     DepartedDrainOutcomeImmutable
/// ```
package org.pragmatica.aether.deployment.membership.committed;
