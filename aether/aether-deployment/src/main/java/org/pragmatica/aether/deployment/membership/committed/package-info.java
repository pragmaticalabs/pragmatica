// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
/// Committed membership (#3944): a node's lifecycle is one committed record per NodeId (membership.md §7.2.1 and its
/// implementation amendments A-1..A-4), and the leader moves it with the pure step [NodeLifecycle] over [MembershipState].
///
/// The TLA+ model `CommittedMembership` lives in doc-comment fragments, verbatim from the accepted model
/// (`oss/internal/membership-redesign-tla/CommittedMembership.tla`, md5 0a4a0894db23e64c0a4a038da7836635, Round 012) and its 16
/// configs. This skeleton carries the constants, the 44 variables, the helpers, `Init`, `Next`, the fairness conditions,
/// every invariant and property, and every action that has no code in this package, each marked with what implements it;
/// every coded action sits on the method of [NodeLifecycle] that implements it. The extracted module equals the accepted
/// one modulo comments, whitespace and the order of its definitions (the extractor assembles head, actions by source
/// position, then tail). `tools/tla/check.sh CommittedMembership <variant> aether/aether-deployment/src/main/java` extracts
/// and checks one config; `tools/tla/run.sh` runs all 16 with their expected verdicts (`tools/tla/models.tsv`). Results are
/// bounds, not proofs: a passing config says no violation exists within its constants.
///
/// Markers on the actions without code here:
/// - `PENDING-CODE L3b`: the leader's drain-path actions, the follow-up lane of this package.
/// - `PENDING-CODE L4`: the node-side decisions (`NodeRecordApplier`, `NodeDrainGate`, `QuorumServingRule`).
/// - `PENDING-CODE Wave 2`: provisioning, reap and termination, proposed by `TopologySlice` (plan Q2).
/// - `PENDING-CODE Q4`: genesis.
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
/// LeaderGenesisAttempt: PENDING-CODE Q4: genesis.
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
/// LeaderRequestDrain: PENDING-CODE L3b: a leader drain-path action; the follow-up lane codes it in [NodeLifecycle].
///
/// ```tla CommittedMembership:LeaderRequestDrain
/// \* SIDE: leader
/// LeaderRequestDrain(n) ==
///     \* Covers both COMMANDED and MOVEMENT drains entering per-ring INV-L1 order (spec §7.2.3)
///     /\ AllowDrain
///     /\ LeaderReady
///     /\ rec[n].phase = "ACTIVE"
///     /\ rec[n].replacedBy = 0
///     /\ rec[n].ep < MaxEpoch
///     /\ LET r == RingOf(n)
///        IN
///        /\ nextDrainSeq[r] <= MaxDrainSeq
///        \* Admission guard (M-B, L-3): ring retains >= 1 non-draining ACTIVE node
///        /\ \E other \in RingMembers(r) \ {n} : rec[other].phase = "ACTIVE"
///        /\ LET seq == nextDrainSeq[r]
///               newR == [rec[n] EXCEPT !.phase = "DRAINING", !.ep = @ + 1,
///                                      !.term = leaderTerm, !.drainSeq = seq]
///               newRec == [rec EXCEPT ![n] = newR]
///               newREp == ringEpoch[r] + 1
///               wV == WriteViewOf(newRec, r)
///               rV == ReadViewOf(newRec, r)
///               newPins == ProjectAllCommanded(newRec, deadLives, ringFenceHolder)
///               m1 == PutRecordUpdate(msgs, n, newR)
///               m2 == PutRingViewUpdate(m1, r, newREp, wV, rV)
///               m3 == IF <<n, newR.boot>> \in newPins[r]
///                     THEN PutDrainCommand(m2, n, newR, newREp)
///                     ELSE m2
///           IN
///           /\ rec'           = newRec
///           /\ nextDrainSeq'  = [nextDrainSeq EXCEPT ![r] = seq + 1]
///           /\ leaderPins'    = [leaderPins EXCEPT ![leader] = newPins]
///           /\ ringEpoch'     = [ringEpoch EXCEPT ![r] = newREp]
///           /\ ringWriteHist' = [ringWriteHist EXCEPT ![r] = Append(@, wV)]
///           /\ ringReadHist'  = [ringReadHist EXCEPT ![r] = Append(@, rV)]
///           /\ msgs'          = m3
///           /\ UNCHANGED <<genesisCommitted, genesisIncarnations, deadLives,
///                          leader, leaderTerm, ringFenceHolder, stagedTx, nodeLease, kvOwned,
///                          nextBoot, committedSlot,
///                          providerKeys, effectiveCreates, providerLive, replicaReported>>
///           /\ UNCHANGED nodeVars
/// ```
///
/// LeaderStartReplacementDrain: PENDING-CODE L3b: a leader drain-path action; the follow-up lane codes it in [NodeLifecycle].
///
/// ```tla CommittedMembership:LeaderStartReplacementDrain
/// \* SIDE: leader
/// LeaderStartReplacementDrain(n) ==
///     /\ AllowReplace
///     /\ LeaderReady
///     /\ rec[n].phase = "ACTIVE"
///     /\ rec[n].replacedBy # 0
///     /\ rec[n].ep < MaxEpoch
///     /\ LET r == RingOf(n)
///            repN == rec[n].replacedBy
///        IN
///        /\ nextDrainSeq[r] <= MaxDrainSeq
///        /\ rec[repN].phase = "ACTIVE"
///        \* Make-before-break guard (H-1): learned strictly from ReplicaReadyReport message
///        /\ replicaReported[repN]
///        /\ \E other \in RingMembers(r) \ {n} : rec[other].phase = "ACTIVE"
///        /\ LET seq == nextDrainSeq[r]
///               newR == [rec[n] EXCEPT !.phase = "DRAINING", !.ep = @ + 1,
///                                      !.term = leaderTerm, !.drainSeq = seq]
///               newRec == [rec EXCEPT ![n] = newR]
///               newREp == ringEpoch[r] + 1
///               wV == WriteViewOf(newRec, r)
///               rV == ReadViewOf(newRec, r)
///               newPins == ProjectAllCommanded(newRec, deadLives, ringFenceHolder)
///               m1 == PutRecordUpdate(msgs, n, newR)
///               m2 == PutRingViewUpdate(m1, r, newREp, wV, rV)
///               m3 == IF <<n, newR.boot>> \in newPins[r]
///                     THEN PutDrainCommand(m2, n, newR, newREp)
///                     ELSE m2
///           IN
///           /\ rec'           = newRec
///           /\ nextDrainSeq'  = [nextDrainSeq EXCEPT ![r] = seq + 1]
///           /\ leaderPins'    = [leaderPins EXCEPT ![leader] = newPins]
///           /\ ringEpoch'     = [ringEpoch EXCEPT ![r] = newREp]
///           /\ ringWriteHist' = [ringWriteHist EXCEPT ![r] = Append(@, wV)]
///           /\ ringReadHist'  = [ringReadHist EXCEPT ![r] = Append(@, rV)]
///           /\ msgs'          = m3
///           /\ UNCHANGED <<genesisCommitted, genesisIncarnations, deadLives,
///                          leader, leaderTerm, ringFenceHolder, stagedTx, nodeLease, kvOwned,
///                          nextBoot, committedSlot,
///                          providerKeys, effectiveCreates, providerLive, replicaReported>>
///           /\ UNCHANGED nodeVars
/// ```
///
/// LeaderCancelQueuedDrain: PENDING-CODE L3b: a leader drain-path action; the follow-up lane codes it in [NodeLifecycle].
///
/// ```tla CommittedMembership:LeaderCancelQueuedDrain
/// \* SIDE: leader
/// LeaderCancelQueuedDrain(n) ==
///     /\ AllowDrain
///     /\ AllowCancel
///     /\ LeaderReady
///     /\ rec[n].phase = "DRAINING"
///     /\ rec[n].ep < MaxEpoch
///     /\ LET r == RingOf(n)
///        IN
///        \* Active head rejects cancel; only queued non-head may cancel
///        /\ n # RingDrainHead(rec, r)
///        /\ LET newR == [rec[n] EXCEPT !.phase = "ACTIVE", !.ep = @ + 1,
///                                      !.term = leaderTerm, !.drainSeq = 0]
///               newRec == [rec EXCEPT ![n] = newR]
///               newREp == ringEpoch[r] + 1
///               wV == WriteViewOf(newRec, r)
///               rV == ReadViewOf(newRec, r)
///               m1 == PutRecordUpdate(msgs, n, newR)
///               m2 == PutRingViewUpdate(m1, r, newREp, wV, rV)
///           IN
///           /\ rec'           = newRec
///           /\ leaderPins'    = [leaderPins EXCEPT ![leader] = ProjectAllCommanded(newRec, deadLives, ringFenceHolder)]
///           /\ ringEpoch'     = [ringEpoch EXCEPT ![r] = newREp]
///           /\ ringWriteHist' = [ringWriteHist EXCEPT ![r] = Append(@, wV)]
///           /\ ringReadHist'  = [ringReadHist EXCEPT ![r] = Append(@, rV)]
///           /\ msgs'          = m2
///           /\ UNCHANGED <<genesisCommitted, genesisIncarnations, deadLives,
///                          leader, leaderTerm, ringFenceHolder, stagedTx, nodeLease, kvOwned,
///                          nextBoot, nextDrainSeq, committedSlot,
///                          providerKeys, effectiveCreates, providerLive, replicaReported>>
///           /\ UNCHANGED nodeVars
/// ```
///
/// LeaderHandleDrainReport: PENDING-CODE L3b: a leader drain-path action; the follow-up lane codes it in [NodeLifecycle].
///
/// ```tla CommittedMembership:LeaderHandleDrainReport
/// \* SIDE: leader
/// LeaderHandleDrainReport(m) ==
///     /\ LeaderReady
///     /\ m \in msgs
///     /\ m.type = "DrainReport"
///     /\ LET n == m.from
///            r == RingOf(n)
///            valid == /\ rec[n].phase = "DRAINING"
///                     /\ n = RingDrainHead(rec, r)
///                     /\ rec[n].boot = m.boot
///                     /\ rec[n].ep = m.ep
///                     /\ rec[n].drainSeq = m.drainSeq
///                     /\ rec[n].ep < MaxEpoch
///                     /\ m.outcome \in {"SAFE_HALT", "AT_RISK"}
///        IN
///        IF ~valid THEN
///            /\ msgs' = msgs \ {m}
///            /\ UNCHANGED leaderVars
///            /\ UNCHANGED nodeVars
///        ELSE
///            LET depR == [rec[n] EXCEPT !.phase = "DEPARTED", !.ep = @ + 1,
///                                       !.term = leaderTerm, !.drainSeq = 0,
///                                       !.drainOutcome = m.outcome,
///                                       !.atRiskLives = IF m.outcome = "AT_RISK" THEN @ \cup {rec[n].boot} ELSE @]
///                baseRec == [rec EXCEPT ![n] = depR]
///                nextH == RingDrainHead(baseRec, r)
///            IN
///            \* M-6: never silently skip promotion at epoch bound
///            /\ IF nextH = 0 THEN TRUE ELSE baseRec[nextH].ep < MaxEpoch
///            /\ LET newDead == deadLives \cup {<<n, rec[n].boot>>}
///                   promR == IF nextH = 0 THEN EmptyRecord
///                            ELSE [baseRec[nextH] EXCEPT !.ep = @ + 1, !.term = leaderTerm]
///                   newRec == IF nextH = 0 THEN baseRec
///                             ELSE [baseRec EXCEPT ![nextH] = promR]
///                   newREp == ringEpoch[r] + 1
///                   wV == WriteViewOf(newRec, r)
///                   rV == ReadViewOf(newRec, r)
///                   \* Node stopped pushing before emitting DrainReport, so next head can promote immediately
///                   newPins == ProjectAllCommanded(newRec, newDead, ringFenceHolder)
///                   m1 == PutRecordUpdate(msgs \ {m}, n, depR)
///                   m2 == IF nextH = 0 THEN m1 ELSE PutRecordUpdate(m1, nextH, promR)
///                   m3 == PutRingViewUpdate(m2, r, newREp, wV, rV)
///                   m4 == IF nextH # 0 /\ <<nextH, promR.boot>> \in newPins[r]
///                         THEN PutDrainCommand(m3, nextH, promR, newREp)
///                         ELSE m3
///               IN
///               /\ rec'           = newRec
///               /\ deadLives'     = newDead
///               /\ nodeLease'     = [nodeLease EXCEPT ![n] = FALSE]
///               /\ kvOwned'       = [kvOwned EXCEPT ![n] = FALSE]
///               /\ leaderPins'    = [leaderPins EXCEPT ![leader] = newPins]
///               /\ ringEpoch'     = [ringEpoch EXCEPT ![r] = newREp]
///               /\ ringWriteHist' = [ringWriteHist EXCEPT ![r] = Append(@, wV)]
///               /\ ringReadHist'  = [ringReadHist EXCEPT ![r] = Append(@, rV)]
///               /\ msgs'          = m4
///               /\ UNCHANGED <<genesisCommitted, genesisIncarnations,
///                              leader, leaderTerm, ringFenceHolder, stagedTx,
///                              nextBoot, nextDrainSeq, committedSlot,
///                              providerKeys, effectiveCreates, providerLive, replicaReported>>
///               /\ UNCHANGED nodeVars
/// ```
///
/// LeaderDrainHeadTimeout: PENDING-CODE L3b: a leader drain-path action; the follow-up lane codes it in [NodeLifecycle].
///
/// ```tla CommittedMembership:LeaderDrainHeadTimeout
/// \* SIDE: leader
/// LeaderDrainHeadTimeout(n) ==
///     /\ AllowDrain
///     /\ AllowTimeout
///     /\ LeaderReady
///     /\ rec[n].phase = "DRAINING"
///     /\ rec[n].ep < MaxEpoch
///     /\ LET r == RingOf(n)
///        IN
///        /\ n = RingDrainHead(rec, r)
///        /\ ringFenceHolder[r] = NoFence
///        /\ LET depR == [rec[n] EXCEPT !.phase = "DEPARTED", !.ep = @ + 1,
///                                      !.term = leaderTerm, !.drainSeq = 0,
///                                      !.drainOutcome = "AT_RISK",
///                                      !.atRiskLives = @ \cup {rec[n].boot}]
///               newRec == [rec EXCEPT ![n] = depR]
///               newDead == deadLives \cup {<<n, rec[n].boot>>}
///               \* H-1 option (b): hold promotion until old head's push lease window expires
///               fenceRec == [node |-> n, boot |-> rec[n].boot, drainSeq |-> rec[n].drainSeq]
///               newFence == [ringFenceHolder EXCEPT ![r] = fenceRec]
///               newREp == ringEpoch[r] + 1
///               wV == WriteViewOf(newRec, r)
///               rV == ReadViewOf(newRec, r)
///               newPins == ProjectAllCommanded(newRec, newDead, newFence)
///               m1 == PutRecordUpdate(msgs, n, depR)
///               m2 == PutRingViewUpdate(m1, r, newREp, wV, rV)
///               fenceMsg == [type |-> "FenceRequest", ring |-> r, node |-> n,
///                            boot |-> rec[n].boot, drainSeq |-> rec[n].drainSeq]
///           IN
///           /\ rec'             = newRec
///           /\ deadLives'       = newDead
///           /\ nodeLease'       = [nodeLease EXCEPT ![n] = FALSE]
///           /\ kvOwned'         = [kvOwned EXCEPT ![n] = FALSE]
///           /\ ringFenceHolder' = newFence
///           /\ leaderPins'      = [leaderPins EXCEPT ![leader] = newPins]
///           /\ ringEpoch'       = [ringEpoch EXCEPT ![r] = newREp]
///           /\ ringWriteHist'   = [ringWriteHist EXCEPT ![r] = Append(@, wV)]
///           /\ ringReadHist'    = [ringReadHist EXCEPT ![r] = Append(@, rV)]
///           /\ msgs'            = m2 \cup {fenceMsg}
///           /\ UNCHANGED <<genesisCommitted, genesisIncarnations,
///                          leader, leaderTerm, stagedTx, nextBoot, nextDrainSeq, committedSlot,
///                          providerKeys, effectiveCreates, providerLive, replicaReported>>
///           /\ UNCHANGED nodeVars
/// ```
///
/// LeaderPromoteAfterLeaseExpiry: PENDING-CODE L3b: a leader drain-path action; the follow-up lane codes it in [NodeLifecycle].
///
/// ```tla CommittedMembership:LeaderPromoteAfterLeaseExpiry
/// \* SIDE: leader
/// LeaderPromoteAfterLeaseExpiry(r, m) ==
///     /\ LeaderReady
///     /\ ringFenceHolder[r] # NoFence
///     /\ m \in msgs
///     /\ m.type = "LeaseWindowElapsed"
///     /\ m.ring = r
///     /\ m.node = ringFenceHolder[r].node
///     /\ m.boot = ringFenceHolder[r].boot
///     /\ m.drainSeq = ringFenceHolder[r].drainSeq
///     /\ LET nextH == RingDrainHead(rec, r)
///        IN
///        \* M-6: disable rather than silently skipping promotion at MaxEpoch
///        /\ IF nextH = 0 THEN TRUE ELSE rec[nextH].ep < MaxEpoch
///        /\ LET newFence == [ringFenceHolder EXCEPT ![r] = NoFence]
///               promR == IF nextH = 0 THEN EmptyRecord
///                        ELSE [rec[nextH] EXCEPT !.ep = @ + 1, !.term = leaderTerm]
///               newRec == IF nextH = 0 THEN rec
///                         ELSE [rec EXCEPT ![nextH] = promR]
///               newPins == ProjectAllCommanded(newRec, deadLives, newFence)
///               m1 == IF nextH = 0 THEN msgs \ {m}
///                     ELSE PutRecordUpdate(msgs \ {m}, nextH, promR)
///               m2 == IF nextH # 0 /\ <<nextH, promR.boot>> \in newPins[r]
///                     THEN PutDrainCommand(m1, nextH, promR, ringEpoch[r])
///                     ELSE m1
///           IN
///           /\ rec'             = newRec
///           /\ ringFenceHolder' = newFence
///           /\ leaderPins'      = [leaderPins EXCEPT ![leader] = newPins]
///           /\ msgs'            = m2
///           /\ UNCHANGED <<genesisCommitted, genesisIncarnations, deadLives,
///                          leader, leaderTerm, stagedTx, nodeLease, kvOwned,
///                          nextBoot, nextDrainSeq, ringEpoch, ringWriteHist, ringReadHist,
///                          committedSlot, providerKeys, effectiveCreates, providerLive, replicaReported>>
///           /\ UNCHANGED nodeVars
/// ```
///
/// LeaderQueuedDrainFail: PENDING-CODE L3b: a leader drain-path action; the follow-up lane codes it in [NodeLifecycle].
///
/// ```tla CommittedMembership:LeaderQueuedDrainFail
/// \* SIDE: leader
/// LeaderQueuedDrainFail(n) ==
///     /\ AllowDrain
///     /\ AllowUnplanned
///     /\ LeaderReady
///     /\ rec[n].phase = "DRAINING"
///     /\ rec[n].ep < MaxEpoch
///     /\ LET r == RingOf(n)
///        IN
///        /\ n # RingDrainHead(rec, r)
///        /\ LET depR == [rec[n] EXCEPT !.phase = "DEPARTED", !.ep = @ + 1,
///                                      !.term = leaderTerm, !.drainSeq = 0,
///                                      !.drainOutcome = "NONE_UNPLANNED_FAILURE",
///                                      !.atRiskLives = @ \cup {rec[n].boot}]
///               newRec == [rec EXCEPT ![n] = depR]
///               newDead == deadLives \cup {<<n, rec[n].boot>>}
///               newREp == ringEpoch[r] + 1
///               wV == WriteViewOf(newRec, r)
///               rV == ReadViewOf(newRec, r)
///               m1 == PutRecordUpdate(msgs, n, depR)
///               m2 == PutRingViewUpdate(m1, r, newREp, wV, rV)
///           IN
///           /\ rec'           = newRec
///           /\ deadLives'     = newDead
///           /\ nodeLease'     = [nodeLease EXCEPT ![n] = FALSE]
///           /\ kvOwned'       = [kvOwned EXCEPT ![n] = FALSE]
///           /\ leaderPins'    = [leaderPins EXCEPT ![leader] = ProjectAllCommanded(newRec, newDead, ringFenceHolder)]
///           /\ ringEpoch'     = [ringEpoch EXCEPT ![r] = newREp]
///           /\ ringWriteHist' = [ringWriteHist EXCEPT ![r] = Append(@, wV)]
///           /\ ringReadHist'  = [ringReadHist EXCEPT ![r] = Append(@, rV)]
///           /\ msgs'          = m2
///           /\ UNCHANGED <<genesisCommitted, genesisIncarnations,
///                          leader, leaderTerm, ringFenceHolder, stagedTx,
///                          nextBoot, nextDrainSeq, committedSlot,
///                          providerKeys, effectiveCreates, providerLive, replicaReported>>
///           /\ UNCHANGED nodeVars
/// ```
///
/// LeaderHandleReplicaReady: PENDING-CODE L3b: a leader drain-path action; the follow-up lane codes it in [NodeLifecycle].
///
/// ```tla CommittedMembership:LeaderHandleReplicaReady
/// \* SIDE: leader
/// LeaderHandleReplicaReady(m) ==
///     /\ AllowReplace
///     /\ LeaderReady
///     /\ m \in msgs
///     /\ m.type = "ReplicaReadyReport"
///     /\ LET n == m.from
///            ok == rec[n].phase = "ACTIVE" /\ rec[n].boot = m.boot
///        IN
///        /\ replicaReported' = IF ok THEN [replicaReported EXCEPT ![n] = TRUE] ELSE replicaReported
///        /\ msgs'            = msgs \ {m}
///        /\ UNCHANGED <<genesisCommitted, genesisIncarnations, rec, deadLives,
///                       leader, leaderTerm, leaderPins, ringFenceHolder, stagedTx,
///                       nodeLease, kvOwned, nextBoot, nextDrainSeq, ringEpoch,
///                       ringWriteHist, ringReadHist, committedSlot,
///                       providerKeys, effectiveCreates, providerLive>>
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
/// LeaderElectReplacement: PENDING-CODE L3b: a leader drain-path action; the follow-up lane codes it in [NodeLifecycle].
///
/// ```tla CommittedMembership:LeaderElectReplacement
/// \* --- Leader Election, Failover & Staged Transaction Fencing ---
///
/// \* SIDE: leader
/// LeaderElectReplacement(newL) ==
///     /\ genesisCommitted
///     /\ leader \notin CommittedVoters(rec)
///     /\ newL \in CommittedVoters(rec)
///     /\ leaderTerm < MaxTerm
///     /\ LET newPins == ProjectAllCommanded(rec, deadLives, ringFenceHolder)
///        IN
///        /\ leader'     = newL
///        /\ leaderTerm' = leaderTerm + 1
///        /\ leaderPins' = [leaderPins EXCEPT ![newL] = newPins]
///        /\ UNCHANGED <<genesisCommitted, genesisIncarnations, rec, deadLives,
///                       ringFenceHolder, stagedTx, nodeLease, kvOwned, nextBoot, nextDrainSeq,
///                       ringEpoch, ringWriteHist, ringReadHist, committedSlot,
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
/// NodeVoteGenesis: PENDING-CODE Q4: genesis.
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
/// NodeApplyRecord: PENDING-CODE L4: a node-side decision (`NodeRecordApplier`, `NodeDrainGate` or `QuorumServingRule`).
///
/// ```tla CommittedMembership:NodeApplyRecord
/// \* SIDE: node
/// NodeApplyRecord(n, m) ==
///     \* N-3: RecordUpdate carries NO quorum proof; NodeApplyRecord NEVER sets procServing := TRUE.
///     \* N-1(b): an active old life with m.boot > procBoot[n] must halt via NodeHaltSupersededLife first.
///     /\ ~procLinkCut[n]
///     /\ m \in msgs
///     /\ m.type = "RecordUpdate"
///     /\ m.to = n
///     /\ m.ep > procAppliedEp[n]
///     /\ ~(procAlive[n] /\ procBoot[n] > 0 /\ m.boot > procBoot[n])
///     /\ (~procCrashed[n] \/ (m.phase \in LivePhases /\ m.boot > procBoot[n]))
///     /\ LET livePhase == m.phase \in LivePhases
///            servePhase == m.phase \in {"ACTIVE", "DRAINING"}
///            departed == m.phase \in {"DEPARTED", "TERMINATED", "FREED"}
///            newLife == m.boot > procBoot[n]
///        IN
///        /\ procAppliedEp'  = [procAppliedEp EXCEPT ![n] = m.ep]
///        /\ procPhase'      = [procPhase EXCEPT ![n] = m.phase]
///        /\ procBoot'       = [procBoot EXCEPT ![n] = m.boot]
///        /\ procDrainSeq'   = [procDrainSeq EXCEPT ![n] = m.drainSeq]
///        /\ procCrashed'    = [procCrashed EXCEPT ![n] = IF newLife /\ livePhase THEN FALSE ELSE @]
///        \* M-1(ii): activate process on first applied live phase (even if already DRAINING)
///        /\ procAlive'      = [procAlive EXCEPT ![n] = IF livePhase THEN TRUE
///                                                      ELSE IF departed THEN FALSE ELSE @]
///        /\ procServing'    = [procServing EXCEPT ![n] = IF ~servePhase THEN FALSE ELSE @]
///        /\ procPushing'    = [procPushing EXCEPT ![n] = IF departed \/ (newLife /\ livePhase) THEN FALSE ELSE @]
///        /\ procExpiredSeq' = [procExpiredSeq EXCEPT ![n] = IF newLife /\ livePhase THEN 0 ELSE @]
///        \* Only SAFE_HALT authorizes releasing local volume; AT_RISK retains volume until crash/reap
///        /\ procHasCopy'    = [procHasCopy EXCEPT ![n] = IF departed /\ m.drainOutcome = "SAFE_HALT"
///                                                        THEN FALSE ELSE @]
///        /\ UNCHANGED <<genesisVotes, procLinkCut, procRingEpoch, procWriteView, procReadView,
///                       procAcceptedSeq, ringHadCopy, crashDroppedCopy,
///                       procLastBallotSlot, procObservedVoters, procObservedBallots,
///                       procNoProgressTicks, msgs>>
///        /\ UNCHANGED leaderVars
/// ```
///
/// NodeApplyRingView: PENDING-CODE L4: a node-side decision (`NodeRecordApplier`, `NodeDrainGate` or `QuorumServingRule`).
///
/// ```tla CommittedMembership:NodeApplyRingView
/// \* SIDE: node
/// NodeApplyRingView(n, m) ==
///     /\ procAlive[n]
///     /\ ~procCrashed[n]
///     /\ ~procLinkCut[n]              \* L-1: partition guard on ring view apply
///     /\ m \in msgs
///     /\ m.type = "RingViewUpdate"
///     /\ m.ring = RingOf(n)
///     /\ m.ringEp > procRingEpoch[n]  \* Monotonic catch-up jump
///     /\ procRingEpoch' = [procRingEpoch EXCEPT ![n] = m.ringEp]
///     /\ procWriteView' = [procWriteView EXCEPT ![n] = m.writeView]
///     /\ procReadView'  = [procReadView EXCEPT ![n] = m.readView]
///     /\ UNCHANGED <<genesisVotes, procAlive, procCrashed, procServing, procLinkCut, procBoot,
///                    procAppliedEp, procPhase, procDrainSeq, procPushing, procExpiredSeq,
///                    procAcceptedSeq, procHasCopy, ringHadCopy, crashDroppedCopy,
///                    procLastBallotSlot, procObservedVoters, procObservedBallots,
///                    procNoProgressTicks, msgs>>
///     /\ UNCHANGED leaderVars
/// ```
///
/// NodeSendNodeReady: PENDING-CODE L4: a node-side decision (`NodeRecordApplier`, `NodeDrainGate` or `QuorumServingRule`).
///
/// ```tla CommittedMembership:NodeSendNodeReady
/// \* SIDE: node
/// NodeSendNodeReady(n) ==
///     /\ procAlive[n]
///     /\ ~procCrashed[n]
///     /\ ~procLinkCut[n]
///     /\ procPhase[n] = "ADMITTED"
///     /\ LET req == [type |-> "NodeReady", from |-> n, boot |-> procBoot[n], ep |-> procAppliedEp[n]]
///        IN
///        /\ req \notin msgs
///        /\ msgs' = msgs \cup {req}
///        /\ UNCHANGED nodeVars
///        /\ UNCHANGED leaderVars
/// ```
///
/// NodeSeedCopy: ENVIRONMENT: the world the code reacts to (failures, the network, data movement, node requests); no code.
///
/// ```tla CommittedMembership:NodeSeedCopy
/// \* SIDE: node
/// NodeSeedCopy(n) ==
///     \* H-1: reads ONLY node n's own vars (NEVER reads ghost ringHadCopy!)
///     /\ (AllowDrain \/ (AllowReplace /\ ~AllowUnplanned))
///     /\ ~AllowLeaderChange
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
/// NodeStartDrainPush: PENDING-CODE L4: a node-side decision (`NodeRecordApplier`, `NodeDrainGate` or `QuorumServingRule`).
///
/// ```tla CommittedMembership:NodeStartDrainPush
/// \* SIDE: node
/// NodeStartDrainPush(n, cmd) ==
///     \* N-2: emits one addressed PushReq (with `to |-> dst`) per target in procWriteView[n] \ {n}
///     /\ procAlive[n]
///     /\ ~procCrashed[n]
///     /\ ~procLinkCut[n]
///     /\ ~procPushing[n]
///     /\ procPhase[n] = "DRAINING"
///     /\ cmd \in msgs
///     /\ cmd.type = "DrainCommand"
///     /\ cmd.to = n
///     /\ cmd.boot = procBoot[n]
///     /\ cmd.ep = procAppliedEp[n]
///     /\ cmd.drainSeq = procDrainSeq[n]
///     /\ cmd.drainSeq > procExpiredSeq[n]         \* Local push-lease expiry fence
///     /\ procRingEpoch[n] >= cmd.ringEp           \* M-1(i): apply committed ring view first
///     /\ LET pushMsgs == IF procHasCopy[n]
///                        THEN {[type |-> "PushReq", from |-> n, to |-> dst, ring |-> RingOf(n),
///                               boot |-> procBoot[n], drainSeq |-> cmd.drainSeq,
///                               ringEp |-> procRingEpoch[n]] : dst \in (procWriteView[n] \ {n})}
///                        ELSE {}
///        IN
///        /\ procPushing' = [procPushing EXCEPT ![n] = TRUE]
///        /\ msgs'        = (msgs \ {cmd}) \cup pushMsgs
///        /\ UNCHANGED <<genesisVotes, procAlive, procCrashed, procServing, procLinkCut, procBoot,
///                       procAppliedEp, procPhase, procDrainSeq, procRingEpoch,
///                       procWriteView, procReadView, procExpiredSeq, procAcceptedSeq,
///                       procHasCopy, ringHadCopy, crashDroppedCopy, procLastBallotSlot,
///                       procObservedVoters, procObservedBallots, procNoProgressTicks>>
///        /\ UNCHANGED leaderVars
/// ```
///
/// NodeDropStaleDrainCommand: PENDING-CODE L4: a node-side decision (`NodeRecordApplier`, `NodeDrainGate` or `QuorumServingRule`).
///
/// ```tla CommittedMembership:NodeDropStaleDrainCommand
/// \* SIDE: node
/// NodeDropStaleDrainCommand(n, cmd) ==
///     \* H-2: addressee consumes and drops stale DrainCommand on receipt (never recalled by sender)
///     /\ procAlive[n]
///     /\ ~procCrashed[n]
///     /\ ~procLinkCut[n]
///     /\ cmd \in msgs
///     /\ cmd.type = "DrainCommand"
///     /\ cmd.to = n
///     /\ \/ cmd.boot < procBoot[n]
///        \/ cmd.drainSeq <= procExpiredSeq[n]
///        \/ (cmd.ep < procAppliedEp[n] /\ procPhase[n] # "DRAINING")
///     /\ msgs' = msgs \ {cmd}
///     /\ UNCHANGED nodeVars
///     /\ UNCHANGED leaderVars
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
/// NodeSendDrainReportSafe: PENDING-CODE L4: a node-side decision (`NodeRecordApplier`, `NodeDrainGate` or `QuorumServingRule`).
///
/// ```tla CommittedMembership:NodeSendDrainReportSafe
/// \* SIDE: node
/// NodeSendDrainReportSafe(n) ==
///     /\ procAlive[n]
///     /\ ~procCrashed[n]
///     /\ ~procLinkCut[n]
///     /\ procPushing[n]
///     /\ procPhase[n] = "DRAINING"
///     /\ LET acks == {m \in msgs : m.type = "PushAck" /\ m.to = n /\ m.drainSeq = procDrainSeq[n]}
///        IN
///        /\ (~procHasCopy[n]) \/ (acks # {})
///        /\ LET rep == [type |-> "DrainReport", from |-> n, boot |-> procBoot[n],
///                       ep |-> procAppliedEp[n], drainSeq |-> procDrainSeq[n],
///                       outcome |-> "SAFE_HALT"]
///               newExp == IF procDrainSeq[n] > procExpiredSeq[n] THEN procDrainSeq[n] ELSE procExpiredSeq[n]
///           IN
///           \* Stop pushing BEFORE emitting DrainReport; consume ONLY PushAcks addressed to n.
///           \* M-3: remove <<n, boot>> from ringHadCopy ONLY when a receiver actually acked the copy!
///           /\ procPushing'    = [procPushing EXCEPT ![n] = FALSE]
///           /\ procExpiredSeq' = [procExpiredSeq EXCEPT ![n] = newExp]
///           /\ ringHadCopy'    = [ringHadCopy EXCEPT ![RingOf(n)] = IF acks # {} THEN @ \ {<<n, procBoot[n]>>} ELSE @]
///           /\ msgs'           = (msgs \ acks) \cup {rep}
///           /\ UNCHANGED <<genesisVotes, procAlive, procCrashed, procServing, procLinkCut, procBoot,
///                          procAppliedEp, procPhase, procDrainSeq, procRingEpoch,
///                          procWriteView, procReadView, procAcceptedSeq, procHasCopy,
///                          crashDroppedCopy, procLastBallotSlot,
///                          procObservedVoters, procObservedBallots, procNoProgressTicks>>
///           /\ UNCHANGED leaderVars
/// ```
///
/// NodeSendDrainReportAtRisk: PENDING-CODE L4: a node-side decision (`NodeRecordApplier`, `NodeDrainGate` or `QuorumServingRule`).
///
/// ```tla CommittedMembership:NodeSendDrainReportAtRisk
/// \* SIDE: node
/// NodeSendDrainReportAtRisk(n) ==
///     \* H-2: NEVER recalls previously sent PushReq from msgs
///     /\ AllowAtRiskReport
///     /\ AllowTimeout
///     /\ procAlive[n]
///     /\ ~procCrashed[n]
///     /\ ~procLinkCut[n]
///     /\ procPushing[n]
///     /\ procPhase[n] = "DRAINING"
///     /\ procHasCopy[n]
///     /\ LET acks == {m \in msgs : m.type = "PushAck" /\ m.to = n /\ m.drainSeq = procDrainSeq[n]}
///        IN
///        /\ acks = {}
///        /\ LET rep == [type |-> "DrainReport", from |-> n, boot |-> procBoot[n],
///                       ep |-> procAppliedEp[n], drainSeq |-> procDrainSeq[n],
///                       outcome |-> "AT_RISK"]
///               newExp == IF procDrainSeq[n] > procExpiredSeq[n] THEN procDrainSeq[n] ELSE procExpiredSeq[n]
///           IN
///           /\ procPushing'    = [procPushing EXCEPT ![n] = FALSE]
///           /\ procExpiredSeq' = [procExpiredSeq EXCEPT ![n] = newExp]
///           /\ msgs'           = msgs \cup {rep}
///           /\ UNCHANGED <<genesisVotes, procAlive, procCrashed, procServing, procLinkCut, procBoot,
///                          procAppliedEp, procPhase, procDrainSeq, procRingEpoch,
///                          procWriteView, procReadView, procAcceptedSeq, procHasCopy,
///                          ringHadCopy, crashDroppedCopy, procLastBallotSlot,
///                          procObservedVoters, procObservedBallots, procNoProgressTicks>>
///           /\ UNCHANGED leaderVars
/// ```
///
/// NodeDropStalePushAck: PENDING-CODE L4: a node-side decision (`NodeRecordApplier`, `NodeDrainGate` or `QuorumServingRule`).
///
/// ```tla CommittedMembership:NodeDropStalePushAck
/// \* SIDE: node
/// NodeDropStalePushAck(n, m) ==
///     \* H-2: addressee consumes stale PushAck on receipt (never recalled by sender)
///     /\ m \in msgs
///     /\ m.type = "PushAck"
///     /\ m.to = n
///     /\ (~procPushing[n] \/ m.drainSeq # procDrainSeq[n])
///     /\ msgs' = msgs \ {m}
///     /\ UNCHANGED nodeVars
///     /\ UNCHANGED leaderVars
/// ```
///
/// NodeExpireDrainLease: PENDING-CODE L4: a node-side decision (`NodeRecordApplier`, `NodeDrainGate` or `QuorumServingRule`).
///
/// ```tla CommittedMembership:NodeExpireDrainLease
/// \* SIDE: node
/// NodeExpireDrainLease(n, m) ==
///     \* Local push-lease expiry (wall-clock expiry bound).
///     \* H-2: consumes ONLY FenceRequest m addressed to n; NEVER recalls DrainCommand/PushReq/PushAck!
///     /\ m \in msgs
///     /\ m.type = "FenceRequest"
///     /\ m.node = n
///     /\ LET newExp == IF m.drainSeq > procExpiredSeq[n] THEN m.drainSeq ELSE procExpiredSeq[n]
///            doneMsg == [type |-> "LeaseWindowElapsed", ring |-> m.ring,
///                        node |-> n, boot |-> m.boot, drainSeq |-> m.drainSeq]
///        IN
///        /\ procPushing'    = [procPushing EXCEPT ![n] = FALSE]
///        /\ procExpiredSeq' = [procExpiredSeq EXCEPT ![n] = newExp]
///        /\ msgs'           = (msgs \ {m}) \cup {doneMsg}
///        /\ UNCHANGED <<genesisVotes, procAlive, procCrashed, procServing, procLinkCut, procBoot,
///                       procAppliedEp, procPhase, procDrainSeq, procRingEpoch,
///                       procWriteView, procReadView, procAcceptedSeq, procHasCopy,
///                       ringHadCopy, crashDroppedCopy, procLastBallotSlot,
///                       procObservedVoters, procObservedBallots, procNoProgressTicks>>
///        /\ UNCHANGED leaderVars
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
/// NodeReceiveHeartbeat: PENDING-CODE L4: a node-side decision (`NodeRecordApplier`, `NodeDrainGate` or `QuorumServingRule`).
///
/// ```tla CommittedMembership:NodeReceiveHeartbeat
/// \* --- Node-Side Quorum Monitor (H-2 & N-3: SOLE writer setting procServing := TRUE) ---
///
/// \* SIDE: node
/// NodeReceiveHeartbeat(n, m) ==
///     /\ AllowLinkCut
///     /\ procAlive[n]
///     /\ ~procCrashed[n]
///     /\ ~procLinkCut[n]
///     /\ m \in msgs
///     /\ m.type \in {"Heartbeat", "MinorityHeartbeat"}
///     /\ m.slot > procLastBallotSlot[n]
///     /\ LET majOk == IsMajority(m.ballots, m.voters)
///            servePhase == procPhase[n] \in {"ACTIVE", "DRAINING"}
///        IN
///        /\ procLastBallotSlot'  = [procLastBallotSlot EXCEPT ![n] = m.slot]
///        /\ procObservedVoters'  = [procObservedVoters EXCEPT ![n] = m.voters]
///        /\ procObservedBallots' = [procObservedBallots EXCEPT ![n] = m.ballots]
///        /\ procNoProgressTicks' = IF majOk THEN [procNoProgressTicks EXCEPT ![n] = 0] ELSE procNoProgressTicks
///        /\ procServing'         = [procServing EXCEPT ![n] = IF majOk /\ servePhase THEN TRUE ELSE FALSE]
///        /\ UNCHANGED <<genesisVotes, procAlive, procCrashed, procLinkCut, procBoot, procAppliedEp,
///                       procPhase, procDrainSeq, procRingEpoch, procWriteView, procReadView,
///                       procPushing, procExpiredSeq, procAcceptedSeq, procHasCopy,
///                       ringHadCopy, crashDroppedCopy, msgs>>
///        /\ UNCHANGED leaderVars
/// ```
///
/// NodeQuorumTick: PENDING-CODE L4: a node-side decision (`NodeRecordApplier`, `NodeDrainGate` or `QuorumServingRule`).
///
/// ```tla CommittedMembership:NodeQuorumTick
/// \* SIDE: node
/// NodeQuorumTick(n) ==
///     /\ AllowLinkCut
///     /\ procAlive[n]
///     /\ ~procCrashed[n]
///     /\ procLinkCut[n]
///     /\ procNoProgressTicks[n] < QuorumTimeout
///     /\ LET nextTicks == procNoProgressTicks[n] + 1
///        IN
///        /\ procNoProgressTicks' = [procNoProgressTicks EXCEPT ![n] = nextTicks]
///        /\ procServing'         = [procServing EXCEPT ![n] = IF nextTicks >= QuorumTimeout THEN FALSE ELSE @]
///        /\ UNCHANGED <<genesisVotes, procAlive, procCrashed, procLinkCut, procBoot, procAppliedEp,
///                       procPhase, procDrainSeq, procRingEpoch, procWriteView, procReadView,
///                       procPushing, procExpiredSeq, procAcceptedSeq, procHasCopy,
///                       ringHadCopy, crashDroppedCopy, procLastBallotSlot,
///                       procObservedVoters, procObservedBallots, msgs>>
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
///     NoServingWithoutQuorum
///     UniqueGenesisIncarnation
///     DhtMatchesCommittedActive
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
