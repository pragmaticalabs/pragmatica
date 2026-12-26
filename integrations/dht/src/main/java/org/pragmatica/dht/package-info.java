/*
 *  Copyright (c) 2020-2025 Sergiy Yevtushenko.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */
/// Distributed hash table: ring placement, replication, anti-entropy and the graceful-departure push.
///
/// The TLA+ model `DHTDepartureDrain` (#3049) of the departure drain lives in doc-comment fragments: this skeleton carries
/// the state, the ring and placement helpers, the environment (drain commands and the leader's drain set, raised outside this
/// module), `Init`, `Next`, fairness and the properties; each action sits on the code that implements it
/// ([DHTTopologyListener] for departure detection, [DeparturePushRun] for the push, [DHTAntiEntropy] for the receiver).
/// `tools/tla/check.sh DHTDepartureDrain <variant> integrations/dht/src/main/java` extracts and checks one config;
/// `tools/tla/run.sh` runs every config with its expected verdict (`tools/tla/models.tsv`). Results are bounds, not proofs: a
/// passing config says no violation exists within its constants.
///
/// What the model leaves out, so a pass says nothing about it: the survivor-side rebalance ([DHTRebalancer#onNodeRemoved]),
/// anti-entropy, joins, client writes except one put of a new key in the `write*` rows (an overwrite, a remove and the rollback of a
/// failed put are not in them; that the close waits for the writes in progress is pinned by Java tests), reads,
/// deletes and versions (one key, one value), the page windows except as the `Deadline` switch, the at-risk events except as the `delivered` report, node crashes, and the failures that halt a page with its keys at risk
/// (a page read that fails, an encode failure, an inventory not enumerated in time: in the abstract each is the `Deadline`
/// arm, which `abandon` shows red). The two left-out copy paths act in opposite directions:
/// - The survivor-side rebalance only ADDS copies: the primary replica pushes the key to its co-replicas. It needs a copy on a
///   final replica to start from, so it can never undo a NoLastCopyLoss or ReplicaPlacement violation. Leaving out a path that
///   only adds copies can only make the model report a loss the system would repair, never hide one; this one cannot even do that.
/// - Anti-entropy REMOVES copies: `purgeStrays` drops every value of a partition a node stopped replicating once the stray
///   horizon has passed ([DHTAntiEntropy] `synchronizePartitions`, [DHTNode] `dropStray`). Leaving it out can HIDE a loss: a
///   copy that NoLastCopyLoss counts may sit on a node that is not a replica in the final ring, where no read finds it and
///   where a purge may later drop it. ReplicaPlacement is the invariant that does not count such a copy.
///
/// The plan is one step, while the code reads the ring several times in [DeparturePushRun] `drainTargets` (three times in
/// `departureTargets`, once more in `finalPrimaryCandidates`); torn reads are not modelled. A send, its receipt and its ack
/// are one step: the receiver judges the page against its state at receipt, and the pusher's carried leaving set and view
/// are the pusher's state at that step. `Deadline = FALSE` assumes every page settles inside its window; halting with pages
/// unacknowledged is the code's normal deadline path ([DeparturePushRun] `onDeadline` closes the run at `attemptsDeadline`,
/// `shouldStop` stops pages there), so the `code` pass holds only for drains whose pages all settle in time. `Waves = FALSE` assumes the ping that commands the first drainer names every co-drainer (DhtDeparturePush reads
/// the drain set at push time); two operator drains issued minutes apart are the `waves` case, which is red. `Flap` says
/// which stale-entry flaps happen; `code` allows flaps seen by other nodes ("peer").
///
/// Bounds: every run record (constants, distinct states, depth, and whether TLC finished with an empty queue) is in this
/// model's `tools/tla/models.tsv` rows; a run that did not finish is recorded there as bounded, never as a pass.
///
/// #3208 and #3209, fixed by #3225, are pinned both ways: `allnamed` and `strand` pass at the code, and `allnamedpre` and
/// `strandpre` (the final-primary targeting removed) are red; `nonamedself` pins the receiver half of #3208 and
/// `nodeliverer` the deliverer rule. Two flap shapes remain red at the code, see `Flap`: `allnamedflap` (NoLastCopyLoss,
/// at-risk raised) and `flap` (ReceiverAgrees).
///
/// What the passing `code` row does NOT exercise (its invariants are vacuous or its paths unreached there):
/// - ReportTruthful without `Deadline` or `Waves`: a deliverer is a node no drainer names, so it never drains, and it stores the
///   copy in the step that delivers the key. It has content in `report` (pass), `nodeliverer` and `wavesset` (red).
/// - A non-holder credit: the model does not distinguish it at these bounds (#3590). A receiver that acks a page it dropped as
///   strays (the credit #3576 removes) leaves `code`-shaped runs green at N=4 RF=2 and RF=3 with MaxDrain=1 (a mutant of the
///   `Deliver` ack, probed 2026-11-23), so #3576's defect is pinned by its Java tests only.
/// - `Replan` fires in `code` and `live` (TLC action coverage): a page to a named node is re-planned when that node's
///   DEPARTING edge or flap prunes it from the pusher's ring (a view change, `onViewChange`). Whether a re-plan ever delivers
///   the key at once through a deliverer that had already acked is not measured. With MaxDrain = 1 every `Halt` leads to a state
///   outside CONSTRAINT `Active`: TLC checks the invariants there but does not count it, so `report` and `code` count the
///   same distinct states although `Deadline` adds halts (a probe adding NoLastCopyLoss to `report` is red at `Halt`).
/// - `exhaust`, `selfcheck` and `pruned` choose no page since the former replicas are paged too (#4457): every member of the
///   post-departure set gets one whatever they say, so no data invariant can see them at the code. They still choose the gaining
///   members, and so what makes a key Safe. `noexhaust`, `noselfcheck`, `nofallback` and `nopruned` therefore switch `former`
///   off with their guard: they pin it for the code before #4457 only.
/// - At the code, `noexhaustreport` pins `exhaust`: without it no holder makes the key Safe, and the drainer halts with the key
///   reported at risk while every survivor holds it (`reported` passes at the same bounds).
/// - At the code, `noselfcheckreport` pins `selfcheck` the same way: a drainer outside the key's replica set (a stray copy) gains
///   no member, so the key is reported at risk though every replica acked it (`strayreported` passes at the same bounds).
/// - At the code, `noprunedsafe` pins `pruned`: the node in a pruned co-drainer's slot counts as a former replica, so its ack does
///   not make the key Safe and a deadline would report the key owed (`closed` holds NewCopySafe at the same bounds). The copies
///   themselves are not at stake there: that node is paged either way, only later, and the model has no clock.
/// - Without `former`, the `exhaust` fallback matters for NoLastCopyLoss only when no named node lies within the first rf nodes
///   of the walk (otherwise the final-primary candidates give a target, #3225): `noexhaust` is red at N=3 RF=3 MaxStale=0, where
///   rf equals the ring size and a drainer holding an under-replicated key counts the existing replicas as holders.
/// - `nopruned` cannot turn NoLastCopyLoss red at any bound: with `selfcheck` and `exhaust` the delta branch always has a
///   target and, without `Deadline`, a pending page keeps its drainer alive. The `pruned` guard protects replica degree;
///   ReplicaDegree is the invariant under which `nopruned` is red.
/// - `wideaccept` is not expressible: dropping a refusal only adds deliveries, and the guard refuses a departure push from a
///   sender that is neither departing nor a replica, which this model never produces (every pusher is a commanded drainer,
///   no drain is cancelled, and one unversioned value makes a stray write invisible). Its only modelled effect is a delay.
/// - DrainCompletes has its negative control in `nohaltfair` (no fairness on `Halt`). A liveness twin of `noview` was never
///   red and was removed: the safety config `noview` is the red one.
///
/// ```tla DHTDepartureDrain:head
/// EXTENDS Naturals, FiniteSets, Sequences
///
/// \* One key on a ring of N nodes; the key's partition walks the ring in the order 1..N (ConsistentHashRing.nodesFor: the
/// \* first rf distinct nodes clockwise). Every ring geometry of one key is reached by choosing, in Init, which nodes drain,
/// \* which stale entries the drain set carries and which nodes hold the key (any non-empty set: under-replicated, strays).
/// \* RF is DHTConfig.replicationFactor; the effective factor is min(RF, ring size) on the node that computes it.
/// \* MaxDrain bounds the co-drainers, MaxStale the stale drain-set entries (named by the leader, never draining; one may
/// \* flap: enter DEPARTING on an observer and recover). At least one node does not drain: draining every node is a cluster
/// \* shutdown, not a departure. A stale entry is a live member that never halts, so a drain set that names every other node
/// \* still leaves a survivor: N=3 RF=2 with two drainers and one stale entry lost the last copy before #3225 (#3208, `allnamed`).
/// \* Waves: drain commands arrive in separate leader pings, so a drainer may plan before a later co-drainer is named.
/// \* FALSE models the drain DhtDeparturePush documents: every co-drainer is named in the ping that commands the first. Every
/// \* re-plan re-reads the drain set the drainer last received (DeparturePushRun.observeView -> leavingSet), the exit's included,
/// \* so a co-drainer named before the exit is excluded there; one the drainer has not yet learned of is not (`wavesset`, red).
/// \* Deadline: a drainer may close with keys owed at any point: the attempts deadline (onDeadline: one probe round, then
/// \* closeUnder with what is owed), a halted window, or a page that fails for good. FALSE assumes every page settles inside its
/// \* window: a run then ends by its exit (claimExit, closeIfClean) or, with nothing left that it could send, at its deadline.
/// \* HaltFair: Halt is weakly fair. FALSE is the negative control of DrainCompletes (`nohaltfair`).
/// \* Flap: which stale-entry flaps happen ("none", "peer": seen by other nodes, "self": also by the entry itself). A flap
/// \* prunes the entry from the observer's ring until it recovers, which may never happen. Pages reach named nodes only since
/// \* #3225, so two flap shapes matter there: a drainer that sees its only surviving candidate flap no longer has it in its
/// \* view, so it has no page to it and nothing it can send, and its deadline may close it with the copy before the entry
/// \* recovers (`allnamedflap`, red); and an entry that pruned itself is in no walk of its own ring, so it refuses the page even
/// \* when the pusher names it (`flap`, red).
/// \* Fixed: the protections the code carries (AllFixes). A config that drops one models the code without it:
/// \*   drainset  - the leader's drain set exists and reaches nodes (the test's empty-set arm drops it)
/// \*   codrain   - the push excludes the co-drainers it knows (#1818: DeparturePushRun.leavingSet)
/// \*   exhaust   - the push falls back to the whole post-departure set when the exclusion exhausts the ring (#1818)
/// \*   selfcheck - ... and when self is not in the key's current set (a stray copy: no newcomer can be identified)
/// \*   pruned    - ... and when an excluded node already left the ring (#2684 F3)
/// \*   view      - the receiver judges placement in the pusher's view without the pusher's leaving set (#1818 L1)
/// \*   accept    - the receiver accepts a push only from a sender it knows to be departing or that is a current replica
/// \*   primary   - the push also targets the final replica set's primary candidates: the drain-set-named prefix of the walk
/// \*               without self, plus the first unnamed node (#3208, #3209: DeparturePushRun.finalPrimaryCandidates)
/// \*   deliverer - only a holder that is one of the key's deliverers makes it safe (DeparturePushRun.isSafe over
/// \*               drainTargets' deliverers); without it any holder does, as before #3225
/// \*   namedself - a receiver the pusher names in its leaving set keeps itself in its post-departure view (#3208:
/// \*               DHTAntiEntropy.leftInDepartureView), so it places the rescue copy instead of refusing it as a stray
/// \*   replan    - every re-plan observes the view and the drain set afresh and recomputes the key's targets and deliverers
/// \*               from them, paging every target that is not a holder (#3576: replan, observeView, owedTargets); without it,
/// \*               the code before #3576: the leaving set frozen at the plan, a target that left the ring joins it and the key
/// \*               is paged only to targets not claimed before (Retarget), the deliverers only accumulate
/// \*   exit      - the run closes cleanly only by its exit: nothing sendable is owed, the inventory is re-read and re-planned,
/// \*               and every key is Safe at a holder that passes a probe; the report is Safe at the close (#3576: claimExit,
/// \*               afterReread, probeTargets, closeIfClean, owed(true)); without it, the code before #3576: halts once every
/// \*               page is acknowledged, and the report is set by a deliverer's ack and never withdrawn
/// \*   revoke    - a holder that leaves the view no longer counts (#3576: safe() asks V and the tenure); without it, an ack
/// \*               counts for the rest of the run
/// \*   close     - a drainer closes its store when its push starts (#3256): from then on it refuses every page and probe with a
/// \*               "draining" nack (phase "pushing" is the closed state); without it, it stores and acks until it halts
/// \*   lostleaves - a target that refused with a "draining" nack joins the pusher's leaving set (DeparturePushRun.leavingSet), so
/// \*               the re-plan that follows picks the next node; without it, the refused target stays the key's deliverer, is
/// \*               never paged again, and the key has no target until the drain set names it (`closenolearn`, red)
/// \*   closefirst - the close comes before the first inventory, and a write in progress at the close is waited for
/// \*               (DHTRebalancer.pushOnDeparture), so the inventory holds every key the store will ever hold; without it (with
/// \*               `close`), a page can still land between the inventory and the close (phase "listed", action Close), and the
/// \*               exit re-read does not add its key (`closelate`, red). A close that did not wait would look the same here
/// \*   nackrefuses - a "draining" nack is a refusal; without it (with `close`), it counts as an ack of a page and as a passed
/// \*               probe (`nackasack`, red)
/// \*   probefirst - the exit attempt waits for the pages of the first part only (#4457: claimExit); without it, it waits for the
/// \*               former replicas' pages too, so a silent one keeps a refusing holder unnoticed (`probewaits`, red)
/// \*   former    - the former replicas are paged too (#4457: drainTargets' second part); without it, only the gaining members and
/// \*               the candidates are. It hides `exhaust`, `selfcheck` and `pruned` from every data invariant, so a row that
/// \*               checks one without them drops it too
/// \*   writeleaving - a put counts a departing ring member as a target until it refuses (#4457); without it, the writer leaves out
/// \*               every node it knows to be departing, and a put is refused while enough replicas would take it (`writeskips`, red)
/// \*   pinned    - a departure push is accepted from a node whose drain was commanded also after its record was withdrawn: the leader
/// \*               asks the command it still sends, not only its membership (#4457); without it such a node outside the key's
/// \*               replica set is refused until its deadline (`withdrawstuck`, red). Read only by the `withdraw*` rows
/// \* A known-bad models the code its defect lived in, so a fix named after it stays off there: every fail row that drops a
/// \* fix, and `waves`, omits replan, exit and revoke (#3580: with exit on, emptyset, nocodrain and waves find no violation
/// \* in 900 s, measured when the exit re-read could still add a key; with replan or revoke alone on, each still fails).
/// CONSTANTS N, RF, MaxDrain, MaxStale, Waves, Deadline, HaltFair, Flap, Fixed
///
/// AllFixes == {"drainset", "codrain", "exhaust", "selfcheck", "pruned", "view", "accept", "primary", "deliverer", "namedself",
///              "replan", "exit", "revoke", "close", "lostleaves", "closefirst", "nackrefuses",
///              "probefirst", "former", "writeleaving",
///              "pinned"}
/// ASSUME Fixed \subseteq AllFixes /\ Flap \in {"none", "peer", "self", "settle"}
/// Fix(f) == f \in Fixed
///
/// \* Definitions a config overrides (`WQ <- Two`), so the rows without a write keep their constants and their state counts.
/// \* WQ: DHTConfig.writeQuorum; 0 = no write, the key is in the store from Init. Above 0 the key is NOT there at Init and one put of
/// \* it may start at any time: what the drain does with a copy that arrives while it runs. Readers see the newest version, so a put
/// \* over an older copy differs from this only in the older copy, which no `write*` invariant counts.
/// WQ == 0
/// Two == 2
/// \* Withdraws: the record of a commanded drain may be withdrawn while the drainer goes on draining.
/// Withdraws == FALSE
/// On == TRUE
/// Nodes == 1..N
/// Order == [i \in 1..N |-> i]
/// Min(a, b) == IF a < b THEN a ELSE b
///
/// VARIABLES
///     drainers,   \* the nodes that drain (fixed in Init)
///     held0,      \* held0[n]: n held the key in Init (history, read only by ReplicaPlacement and ReplicaDegree)
///     stale,      \* drain-set entries that never drain (fixed in Init)
///     drainSet,   \* the leader's drain set (ClusterSyncCollector.commandedDrainNodes as the leader sends it)
///     known,      \* known[n]: the drain set as node n last received it (DeparturePushRun.drainSet supplier)
///     pruned,     \* pruned[n]: nodes removed from n's ring (DEPARTING edge or NodeRemoved); n's ring is Nodes \ pruned[n]
///     flapped,    \* flapped[n]: stale nodes n has already seen enter DEPARTING (one flap each)
///     store,      \* store[n]: n holds the key
///     phase,      \* "member" | "draining" (commanded) | "listed" (`closelate`) | "pushing" (the run started) | "halted"
///     view,       \* view[d]: DeparturePushRun.view, the ring d observed at its last re-plan (V)
///     leaving,    \* leaving[d]: DeparturePushRun.observedLeaving, the leaving set of that observation (L)
///     inv,        \* inv[d]: the key is in DeparturePushRun.inventory (enumerated at start; an exit re-read only drops keys)
///     rfAt,       \* rfAt[d]: the replication factor the push was built with
///     pages,      \* registered, unacknowledged, live departure pages [from, to]
///     claimed,    \* claimed[d]: the targets planned so far (read only without `replan`: the code before #3576)
///     strayNack,  \* a receiver refused, as a stray, a page from a sender it accepted (history)
///     deliverers, \* deliverers[d]: drainTargets' deliverers in the last observation (the targets whose holding makes it safe)
///     lost,       \* lost[d]: DeparturePushRun.lost, the targets that refused d with a "draining" nack (terminal within the run)
///     acked,      \* acked[d]: DeparturePushRun.holders (the targets with a counted applied ack in their current tenure)
///     delivered,  \* delivered[d]: d's report: the key is delivered (kept after d halts)
///     write,      \* the put: "none" | "open" | "acked" (its quorum answered) | "refused" (at once, though enough replicas take writes)
///     wTo,        \* the replicas the put was sent to and that have not applied it
///     wNeed,      \* its quorum, sized by the writer's ring when it started
///     wGot,       \* how many replicas applied it while it was open
///     wLeft       \* a node that was leaving is among them (history, read only by `writereach`)
///
/// wvars == <<write, wTo, wNeed, wGot, wLeft>>
/// vars == <<drainers, held0, stale, drainSet, known, pruned, flapped, store, phase, view, leaving, inv, rfAt, pages, claimed,
///           strayNack, deliverers, lost, acked, delivered, wvars>>
///
/// \* ConsistentHashRing.nodesFor(key, rf[, filter]) as a set: the first rf members of `set` met in ring order.
/// Walk(set, rf) == LET s == SelectSeq(Order, LAMBDA x : x \in set) IN {s[i] : i \in 1..Min(rf, Len(s))}
/// Ring(n) == Nodes \ pruned[n]
/// \* DHTConfig.effectiveReplicationFactor(nodeCount)
/// RFOf(ring) == Min(RF, Cardinality(ring))
/// \* n's current responsible set for the key (replicaOfEntry)
/// Cur(n) == Walk(Ring(n), RFOf(Ring(n)))
/// \* DhtDeparturePush.departingSenders on n: named by the drain set n received, or seen entering DEPARTING. Its third
/// \* source, the drain n itself commands as the leader (DrainCommandRegistry.drainTargets), is StillCommanded: it matters only after the
/// \* record of a commanded drain was withdrawn, because until then n's membership holds the drainer as DEPARTING.
/// \* DHTTopologyListener.departing is read as pruned[n]: they differ only on a drainer n learned of by NodeRemoved alone, which
/// \* has halted (it sends nothing) and is outside n's ring (no walk meets it), so no judgement can tell them apart.
/// Departing(n, x) == x \in known[n] \/ x \in pruned[n]
///
/// \* The push helpers read one observation: the ring R (DeparturePushRun.observed, whose members are V) and the leaving set
/// \* `excl` (L), both taken together by observeView.
/// \* DeparturePushRun.gainingTargets: newSet is the post-departure set, `before` the set with d on the ring, whether or not d's
/// \* ring already dropped it. The members that gain the key are the newcomers of newSet when d is in `before`, the exclusion
/// \* leaves a full newSet and every other excluded node is still in the ring; otherwise all of newSet. Only they are owed the key.
/// GainingTargets(R, d, excl, rf) ==
///     LET newSet == Walk(R \ excl, rf)
///         before == Walk(R \cup {d}, rf)
///         delta  == /\ (Fix("selfcheck") => d \in before)
///                   /\ (Fix("exhaust") => Cardinality(newSet) >= rf)
///                   /\ (Fix("pruned") => excl \subseteq (R \cup {d}))
///     IN IF delta THEN newSet \ (before \ excl) ELSE newSet
///
/// \* DeparturePushRun.finalPrimaryCandidates walks the whole ring without self (nodesFor(key, nodeCount, not self)).
/// WalkSeq(R, d) == SelectSeq(Order, LAMBDA x : x \in R /\ x # d)
/// \* The index of the first node of `w` outside `excl`, or Len(w) + 1 when `excl` holds every node of `w`.
/// FirstOutside(w, excl) ==
///     LET idx == {i \in 1..Len(w) : w[i] \notin excl}
///     IN IF idx = {} THEN Len(w) + 1 ELSE CHOOSE i \in idx : \A j \in idx : i <= j
/// \* finalPrimaryCandidates: when a named node (one in `excl`) lies within the first rf nodes of the walk, the named prefix
/// \* of the walk plus the first unnamed node; otherwise none.
/// Candidates(R, d, excl, rf) ==
///     LET w == WalkSeq(R, d)
///     IN IF Fix("primary") /\ \E i \in 1..Min(rf, Len(w)) : w[i] \in excl
///        THEN {w[i] : i \in 1..Min(FirstOutside(w, excl), Len(w))}
///        ELSE {}
/// \* DeparturePushRun.drainTargets: every member of the post-departure set, the former replicas too (#4457), plus the candidates
/// \* (both parts of Targets) ...
/// DrainTargets(R, d, excl, rf) ==
///     (IF Fix("former") THEN Walk(R \ excl, rf) ELSE GainingTargets(R, d, excl, rf)) \cup Candidates(R, d, excl, rf)
/// \* ... and its deliverers: the gaining members when there are no candidates, else the candidates outside `excl` (the first
/// \* unnamed node, or none).
/// Deliverers(R, d, excl, rf) ==
///     LET c == Candidates(R, d, excl, rf) IN IF c = {} THEN GainingTargets(R, d, excl, rf) ELSE c \ excl
/// \* The sole rule before #3256, no longer in the code: sole when the current set holds no survivor beyond the excluded
/// \* nodes already pruned (read only by the plan-time report without `exit`: the code before #3576).
/// Sole(R, d, excl, rf) == Cardinality(Walk(R, rf) \ excl) - Cardinality(excl \ R) <= 0
/// \* DeparturePushRun.leavingSet: the drain set d last received, the targets that refused d as draining, and self.
/// Excl(d) == (IF Fix("codrain") THEN known[d] ELSE {}) \cup (IF Fix("lostleaves") THEN lost[d] ELSE {}) \cup {d}
/// \* A node whose push has started has closed its store (#3256): it refuses pages and probes with a "draining" nack.
/// Closed(t) == Fix("close") /\ phase[t] = "pushing"
/// \* A closed node's answer that d takes as a refusal: the page or probe is not acknowledged.
/// Refuses(t) == Closed(t) /\ Fix("nackrefuses")
/// \* A refusal re-plans (holderLost -> reconcile): the last observation does not yet hold a refused target as leaving.
/// Relearn(d) == Fix("lostleaves") /\ lost[d] \ leaving[d] # {}
/// \* The holders d counts in the observation of ring R: DeparturePushRun.safe asks V and the tenure, so a holder outside R
/// \* (it left the view, and a re-entry starts a new tenure with no counted ack) counts no more.
/// Held(d, R) == IF Fix("revoke") THEN acked[d] \cap R ELSE acked[d]
/// \* The holders that make d's key Safe in the observation (R, excl): DeparturePushRun.isSafe, a holder among the deliverers.
/// SafeBy(d, R, excl) == {t \in Held(d, R) : ~Fix("deliverer") \/ t \in Deliverers(R, d, excl, rfAt[d])}
/// \* ... and Safe at a close: such a holder passes a probe sent after its ack (safe(key, target, true), probeTargets,
/// \* uncoveredHolders); a halted node answers nothing, and a closed one refuses the probe.
/// SafeAt(d, R, excl) == \E t \in SafeBy(d, R, excl) : phase[t] # "halted" /\ ~Refuses(t)
/// \* The first part of the last observation (drainTargets' `first`): the gaining members and the candidates. Every other target is
/// \* a former replica, the second part.
/// FirstPart(d) == GainingTargets(view[d], d, leaving[d], rfAt[d]) \cup Candidates(view[d], d, leaving[d], rfAt[d])
/// \* No live page of d to a target of the first part (partLive(GAINING)).
/// FirstPartEnded(d) == \A p \in pages : p.from = d => p.to \notin FirstPart(d)
/// \* DeparturePushRun.claimExit: no live page of the first part, and the key of its inventory Safe in the last observation
/// \* (owed(false), no probe). Only then does the exit re-read the inventory and re-plan (afterReread). A page to a former replica
/// \* does not hold it (#4457); without `probefirst` every page of d does.
/// Claim(d) ==
///     /\ IF Fix("probefirst") THEN FirstPartEnded(d) ELSE \A p \in pages : p.from # d
///     /\ inv[d] => SafeBy(d, view[d], leaving[d]) # {}
/// \* The leaving set an exit observes: re-read by its re-plan (observeView), or the frozen one without `replan`.
/// ExitL(d) == IF Fix("replan") THEN Excl(d) ELSE leaving[d]
/// \* The exit closes (probeTargets, probe, closeIfClean) when the key, re-read from the store, is Safe through a probe in the
/// \* observation its re-plan takes, and the second part has ended (Halt).
/// \* DeparturePushRun.afterReread: the re-read keeps a key of the first inventory that the store still holds. It adds none: a
/// \* key that reached the store after that inventory is not seen (the code relies on the close to admit no such key).
/// Reread(d) == inv[d] /\ store[d]
/// ExitSafe(d) == Reread(d) => SafeAt(d, Ring(d), ExitL(d))
///
/// \* DHTAntiEntropy.acceptDeparturePush: the sender is departing in t's view, or a current replica of the key in t's ring.
/// StillCommanded(d) == Withdraws /\ Fix("pinned") /\ d \notin drainSet /\ phase[d] \notin {"member", "halted"}
/// Accepted(t, d) == ~Fix("accept") \/ Departing(t, d) \/ d \in Cur(t) \/ StillCommanded(d)
/// \* DHTAntiEntropy.replicaHereAroundDeparture: t is a current replica, or within rf of t's ring restricted to the pusher's
/// \* view (the V the page carries) without the pusher, its carried leaving set and every node t knows to be departing.
/// \* A receiver the pusher names keeps itself (DHTAntiEntropy.namedSelf, #3208).
/// NamedSelf(t, d, c) == Fix("namedself") /\ Fix("view") /\ c = t /\ c \in leaving[d]
/// PostView(t, d) ==
///     Walk({c \in Ring(t) : /\ (Fix("view") => c \in view[d] /\ (c \notin leaving[d] \/ NamedSelf(t, d, c)))
///                           /\ c # d
///                           /\ (~Departing(t, c) \/ NamedSelf(t, d, c))},
///          RFOf(Ring(t)))
/// Placed(t, d) == t \in Cur(t) \/ t \in PostView(t, d)
///
/// \* A registered departure page that is not yet acknowledged (an ack removes it, a nack leaves it pending).
/// Page(d, t) == [from |-> d, to |-> t]
/// Pending(d, t) == Page(d, t) \in pages
/// ```
///
/// ```tla DHTDepartureDrain:tail
/// \* -- Environment: drain commands and the leader's drain set (aether-node: DrainAssembly, ClusterSyncCollector) --
/// \* The leader commands d to drain: the ping that carries the command carries the drain set, which d records before its
/// \* drain handler fires (DhtDeparturePush). Without Waves every drainer and every stale entry is in the set from the start.
/// Command(d) ==
///     /\ d \in drainers
///     /\ phase[d] = "member"
///     /\ drainSet' = IF Fix("drainset") THEN drainSet \cup {d} ELSE drainSet
///     /\ known' = [known EXCEPT ![d] = drainSet']
///     /\ phase' = [phase EXCEPT ![d] = "draining"]
///     /\ UNCHANGED <<drainers, held0, stale, pruned, flapped, store, view, leaving, inv, rfAt, pages, claimed, strayNack,
///                deliverers, lost, acked, delivered>>
///
/// \* A later leader ping reaches n with the current drain set.
/// LearnDrain(n) ==
///     /\ phase[n] # "halted"
///     /\ known[n] # drainSet
///     /\ known' = [known EXCEPT ![n] = drainSet]
///     /\ UNCHANGED <<drainers, held0, stale, drainSet, pruned, flapped, store, phase, view, leaving, inv, rfAt, pages, claimed,
///                strayNack, deliverers, lost, acked, delivered>>
///
/// \* The record of d's drain is withdrawn while d goes on draining (its acknowledgement did not reach the leader in time). In the code
/// \* only the leader's membership forgets d: the command stays, and the pings still name d to every other node. Here every node
/// \* forgets d, which is worse, for its plans and its view; what each still does is accept d's push (`pinned`). Nothing was pruned for
/// \* a commanded drain, so no ring changes.
/// Withdraw(d) ==
///     /\ Withdraws
///     /\ d \in drainers \cap drainSet
///     /\ phase[d] \notin {"member", "halted"}
///     /\ drainSet' = drainSet \ {d}
///     /\ UNCHANGED <<drainers, held0, stale, known, pruned, flapped, store, phase, view, leaving, inv, rfAt, pages, claimed,
///                strayNack, deliverers, lost, acked, delivered>>
///
/// Init ==
///     /\ drainers \in {D \in SUBSET Nodes : Cardinality(D) \in 1..MaxDrain /\ D # Nodes}
///     /\ stale \in {S \in SUBSET (Nodes \ drainers) : Cardinality(S) <= MaxStale}
///     /\ drainSet = IF ~Fix("drainset") THEN {} ELSE IF Waves THEN stale ELSE drainers \cup stale
///     /\ known = [n \in Nodes |-> {}]
///     /\ pruned = [n \in Nodes |-> {}]
///     /\ flapped = [n \in Nodes |-> {}]
///     /\ store \in IF WQ > 0 THEN {[n \in Nodes |-> FALSE]} ELSE {f \in [Nodes -> BOOLEAN] : \E n \in Nodes : f[n]}
///     /\ held0 = store
///     /\ phase = [n \in Nodes |-> "member"]
///     /\ view = [n \in Nodes |-> {}]
///     /\ leaving = [n \in Nodes |-> {}]
///     /\ inv = [n \in Nodes |-> FALSE]
///     /\ rfAt = [n \in Nodes |-> 0]
///     /\ pages = {}
///     /\ claimed = [n \in Nodes |-> {}]
///     /\ strayNack = FALSE
///     /\ deliverers = [n \in Nodes |-> {}]
///     /\ lost = [n \in Nodes |-> {}]
///     /\ acked = [n \in Nodes |-> {}]
///     /\ delivered = [n \in Nodes |-> FALSE]
///     /\ write = "none" /\ wTo = {} /\ wNeed = 0 /\ wGot = 0 /\ wLeft = FALSE
///
/// \* Once every drainer has halted no copy can move or vanish (no pages remain, survivors never halt): the run is over. Every
/// \* config stops exploring there (CONSTRAINT Active in `common`); the state itself is still checked.
/// \* Flap = "settle" keeps the run open while a flapped stale entry is still out of a live node's ring, so FlapRestored sees the
/// \* recovery (or its absence) instead of the cut ending the run first. An open put keeps it open too: its last answer may come
/// \* after the last halt.
/// Active == \/ \E d \in drainers : phase[d] # "halted"
///           \/ Flap = "settle" /\ \E o \in Nodes, x \in stale : phase[o] # "halted" /\ x \in pruned[o]
///           \/ write = "open"
///
/// \* The steps of the drain leave the put alone; of the put's steps only WriteApply touches the drain's state (`store`).
/// DrainStep ==
///     \/ \E d \in Nodes : Command(d) \/ Withdraw(d) \/ Close(d) \/ Replan(d) \/ Halt(d)
///     \/ \E n \in Nodes : LearnDrain(n)
///     \/ \E o, x \in Nodes : DepartingEdge(o, x) \/ Recover(o, x) \/ Removed(o, x)
///     \/ \E d, t \in Nodes : Deliver(d, t)
///
/// Next ==
///     \/ DrainStep /\ UNCHANGED wvars
///     \/ \E n \in Nodes : WriteStart(n) \/ WriteApply(n)
///
/// \* A commanded drainer starts, re-plans on each trigger and halts once its push resolves; every live node eventually
/// \* receives the drain set and sees every halted drainer removed; that it sees a drainer leave its ring before the halt is not
/// \* assumed, since a commanded drain prunes no ring (#4457, DHTTopologyListener.onNodeDraining); a page that can be delivered
/// \* eventually is. A stale entry's flap is not fair: it may never happen, but a flap that happened is recovered (the entry
/// \* reaches MEMBER again). Close is not fair: only `closelate` enables it, and that row checks safety only.
/// Fairness ==
///     /\ \A d \in Nodes : /\ WF_vars(Command(d) /\ UNCHANGED wvars)
///                         /\ WF_vars(Replan(d) /\ UNCHANGED wvars)
///                         /\ WF_vars(HaltFair /\ Halt(d) /\ UNCHANGED wvars)
///     /\ \A n \in Nodes : WF_vars(LearnDrain(n) /\ UNCHANGED wvars)
///     /\ \A o, x \in Nodes : WF_vars(Removed(o, x) /\ UNCHANGED wvars) /\ WF_vars(Recover(o, x) /\ UNCHANGED wvars)
///     /\ \A d, t \in Nodes : WF_vars(Deliver(d, t) /\ UNCHANGED wvars)
///
/// Spec == Init /\ [][Next]_vars /\ Fairness
///
/// \* -- Properties --
/// TypeOK ==
///     /\ drainers \subseteq Nodes /\ stale \subseteq Nodes /\ drainSet \subseteq Nodes
///     /\ phase \in [Nodes -> {"member", "draining", "listed", "pushing", "halted"}]
///     /\ store \in [Nodes -> BOOLEAN]
///     /\ lost \in [Nodes -> SUBSET Nodes]
///     /\ \A p \in pages : p.from \in Nodes /\ p.to \in Nodes
///     /\ write \in {"none", "open", "acked", "refused"} /\ wTo \subseteq Nodes /\ wNeed \in 0..RF /\ wGot \in 0..N /\ wLeft \in BOOLEAN
///
/// \* The key had a copy before the drain (Init); some node that has not halted always holds one. A halted node's store is
/// \* gone, so once every drainer has halted the key survives only on a node that stays.
/// NoLastCopyLoss == \E n \in Nodes : phase[n] # "halted" /\ store[n]
///
/// \* #3208, #3209: a drainer reports its key delivered only while a node that never drains holds a copy. The code targets
/// \* drain-set members on purpose (an entry may be stale), so only a deliverer's ack is evidence: a named target may halt
/// \* with the copy. A key not reported delivered raises the at-risk or incomplete event instead. No node that stays ever
/// \* drops a copy in this model, so the copy that made the report true is still there.
/// ReportTruthful == \A d \in drainers : delivered[d] => \E n \in Nodes \ drainers : store[n]
///
/// \* #1818 L1: a receiver that never drains and accepts the sender never refuses the page as a stray, so no page to a node
/// \* that stays is nacked forever (a refusing co-drainer halts and the page is re-planned, see Deliver).
/// ReceiverAgrees == ~strayNack
///
/// \* Reach probe, red on purpose (`closereach`): some page met a closed receiver.
/// NeverRefused == \A d \in Nodes : lost[d] = {}
///
/// \* #4457: a holder d relies on refuses the probe, and no page of the first part is live: the exit attempt that finds it out is
/// \* enabled, whatever the former replicas' pages do. It says enabled, not in time (the model has no clock). NoLastCopyLoss and
/// \* ReportTruthful do not see a probe that waits: the run only halts later. DrainCompletes does not either: there every page is
/// \* delivered in the end, so the wait ends.
/// RefusedHolder(d) ==
///     /\ phase[d] = "pushing" /\ FirstPartEnded(d) /\ ~ExitSafe(d)
///     /\ \E t \in SafeBy(d, view[d], leaving[d]) : Refuses(t)
/// ProbeNotHeld == \A d \in Nodes : RefusedHolder(d) => ENABLED Replan(d)
///
/// \* A drainer that held the key halts with it reported delivered. Only for configs in which every push can succeed: one drainer,
/// \* no stale entry, no `Deadline`. ReportTruthful does not see a report that is needlessly at risk.
/// KeyReported == \A d \in drainers : (phase[d] = "halted" /\ held0[d]) => delivered[d]
///
/// \* #2684 F3: for a key placed exactly on its replica set, an ack by the first node the drain set does not name, which had no
/// \* copy before, makes the key Safe, also when a named node already left the ring. For configs without `Waves`. No report
/// \* invariant sees it: without `Deadline` a run waits for its other pages, with it any run may end at risk.
/// NewCopySafe ==
///     {n \in Nodes : held0[n]} = Walk(Nodes, RF) =>
///         \A d \in drainers : \A t \in Walk(Nodes \ (drainers \cup stale), 1) :
///             (~held0[t] /\ t \in Held(d, view[d])) => t \in SafeBy(d, view[d], leaving[d])
///
/// \* -- The put (#4457): what an acknowledgement is worth while nodes leave --
/// \* An acknowledged put is on as many running nodes as its quorum asked for, at every moment, also when a leaving node's answer was
/// \* counted: that node's push replaces its copy before it halts. Fewer when fewer nodes stay.
/// Enough == Min(wNeed, Cardinality(Nodes \ drainers))
/// AckedKept == write = "acked" => Cardinality({n \in Nodes : phase[n] # "halted" /\ store[n]}) >= Enough
/// \* A put is not refused for want of targets while enough replicas would take it.
/// WriteNotRefused == write # "refused"
/// \* Reach probe, red on purpose (`writereach`): a leaving node's answer was counted, the put was acknowledged, the drains ended.
/// NeverCountedLeaving == ~(write = "acked" /\ wLeft /\ \A d \in drainers : phase[d] = "halted")
///
/// AllHalted == \A d \in drainers : phase[d] = "halted"
///
/// \* #3209: a key whose copies were all on drainers ends on a member of the final replica set (the ring without the drainers;
/// \* stale entries stay members), where reads find it and no stray purge drops it. NoLastCopyLoss counts any copy.
/// ReplicaPlacement ==
///     (AllHalted /\ \A n \in Nodes \ drainers : ~held0[n]) => \E n \in Walk(Nodes \ drainers, RF) : store[n]
///
/// \* ... and once the drains have ended the copies of an acknowledged put are on the final replica set, not on strays.
/// AckedPlaced == (AllHalted /\ write = "acked") => Cardinality({n \in Walk(Nodes \ drainers, RF) : store[n]}) >= Enough
///
/// \* #2684 F3: a key placed exactly on its replica set keeps its degree: once every drainer has halted, as many nodes hold it
/// \* as the ring outside the drain set can carry (a named stale entry receives a copy only as a final-primary candidate,
/// \* so those do not count).
/// ReplicaDegree ==
///     (AllHalted /\ {n \in Nodes : held0[n]} = Walk(Nodes, RF))
///         => Cardinality({n \in Nodes : store[n]}) >= Min(RF, Cardinality(Nodes \ (drainers \cup stale)))
///
/// \* Every drainer's push resolves and it halts.
/// DrainCompletes == <>AllHalted
///
/// \* The ring view only ever restores a node that is still alive: once a halted drainer is out of a live node's ring (the
/// \* DEPARTING edge or NodeRemoved pruned it), nothing puts it back. The code: onNodeRemoved drops the recorded prune, so a later
/// \* onNodeRecovered restores nothing. A node that halts loses its ring view (Halt resets it) and is exempt. No data invariant
/// \* sees this: a re-added dead node only adds ring states already reachable before Removed fires, so it is an action property.
/// HaltedStaysRemoved ==
///     [][\A o, x \in Nodes : (x \in drainers /\ phase[x] = "halted" /\ x \in pruned[o] /\ phase'[o] # "halted") => x \in pruned'[o]]_vars
///
/// \* A stale entry that flapped is restored to every live node's ring: a prune is not permanent (#3415). Without Recover the
/// \* ring of a surviving node keeps the entry out forever and no copy is ever placed on it again; no safety invariant sees it,
/// \* the data is only placed on fewer nodes. A node that halted stops acting and is exempt.
/// FlapRestored ==
///     \A o, x \in Nodes : (x \in stale /\ x \in pruned[o]) ~> (phase[o] = "halted" \/ x \notin pruned[o])
/// ```
///
/// ```tlacfg DHTDepartureDrain:common
/// CONSTANTS N = 5
///           RF = 3
///           MaxDrain = 2
///           MaxStale = 1
/// SPECIFICATION Spec
/// CONSTRAINT Active
/// INVARIANT TypeOK
/// ```
///
/// ```tlacfg DHTDepartureDrain:code
/// CONSTANTS Waves = FALSE
///           Deadline = FALSE
///           HaltFair = TRUE
///           Flap = "peer"
///           Fixed <- AllFixes
/// INVARIANT NoLastCopyLoss
/// INVARIANT ReportTruthful
/// INVARIANT ReceiverAgrees
/// INVARIANT ReplicaDegree
/// INVARIANT ReplicaPlacement
/// ```
///
/// ```tlacfg DHTDepartureDrain:live
/// CONSTANTS Waves = FALSE
///           Deadline = FALSE
///           HaltFair = TRUE
///           Flap = "peer"
///           Fixed <- AllFixes
/// PROPERTY DrainCompletes
/// ```
///
/// ```tlacfg DHTDepartureDrain:livesmall
/// CONSTANTS Waves = FALSE
///           Deadline = FALSE
///           HaltFair = TRUE
///           Flap = "peer"
///           Fixed <- AllFixes
/// PROPERTY DrainCompletes
/// ```
///
/// ```tlacfg DHTDepartureDrain:livecodrain
/// CONSTANTS Waves = FALSE
///           Deadline = FALSE
///           HaltFair = TRUE
///           Flap = "peer"
///           Fixed <- AllFixes
/// PROPERTY DrainCompletes
/// ```
///
/// ```tlacfg DHTDepartureDrain:flaplive
/// CONSTANTS Waves = FALSE
///           Deadline = FALSE
///           HaltFair = TRUE
///           Flap = "settle"
///           Fixed <- AllFixes
/// PROPERTY FlapRestored
/// ```
///
/// ```tlacfg DHTDepartureDrain:removed
/// CONSTANTS Waves = FALSE
///           Deadline = FALSE
///           HaltFair = TRUE
///           Flap = "peer"
///           Fixed <- AllFixes
/// PROPERTY HaltedStaysRemoved
/// ```
///
/// ```tlacfg DHTDepartureDrain:noexhaust
/// CONSTANTS Waves = FALSE
///           Deadline = FALSE
///           HaltFair = TRUE
///           Flap = "self"
///           Fixed = {"drainset", "codrain", "selfcheck", "pruned", "view", "accept", "primary", "deliverer", "namedself"}
/// INVARIANT NoLastCopyLoss
/// ```
///
/// ```tlacfg DHTDepartureDrain:noselfcheck
/// CONSTANTS Waves = FALSE
///           Deadline = FALSE
///           HaltFair = TRUE
///           Flap = "self"
///           Fixed = {"drainset", "codrain", "exhaust", "pruned", "view", "accept", "primary", "deliverer", "namedself"}
/// INVARIANT NoLastCopyLoss
/// ```
///
/// ```tlacfg DHTDepartureDrain:nocodrain
/// CONSTANTS Waves = FALSE
///           Deadline = FALSE
///           HaltFair = TRUE
///           Flap = "self"
///           Fixed = {"drainset", "exhaust", "selfcheck", "pruned", "view", "accept", "primary", "deliverer", "namedself",
///                    "former"}
/// INVARIANT NoLastCopyLoss
/// ```
///
/// ```tlacfg DHTDepartureDrain:nocodrain_n4
/// CONSTANTS Waves = FALSE
///           Deadline = FALSE
///           HaltFair = TRUE
///           Flap = "self"
///           Fixed = {"drainset", "exhaust", "selfcheck", "pruned", "view", "accept", "primary", "deliverer", "namedself",
///                    "former"}
/// INVARIANT NoLastCopyLoss
/// ```
///
/// ```tlacfg DHTDepartureDrain:emptyset
/// CONSTANTS Waves = FALSE
///           Deadline = FALSE
///           HaltFair = TRUE
///           Flap = "self"
///           Fixed = {"codrain", "exhaust", "selfcheck", "pruned", "view", "accept", "primary", "deliverer", "namedself",
///                    "former"}
/// INVARIANT NoLastCopyLoss
/// ```
///
/// ```tlacfg DHTDepartureDrain:noview
/// CONSTANTS Waves = FALSE
///           Deadline = FALSE
///           HaltFair = TRUE
///           Flap = "peer"
///           Fixed = {"drainset", "codrain", "exhaust", "selfcheck", "pruned", "accept", "primary", "deliverer", "namedself",
///                    "former"}
/// INVARIANT ReceiverAgrees
/// ```
///
/// ```tlacfg DHTDepartureDrain:nopruned
/// CONSTANTS Waves = FALSE
///           Deadline = FALSE
///           HaltFair = TRUE
///           Flap = "self"
///           Fixed = {"drainset", "codrain", "exhaust", "selfcheck", "view", "accept", "primary", "deliverer", "namedself"}
/// INVARIANT ReplicaDegree
/// ```
///
/// ```tlacfg DHTDepartureDrain:nofallback
/// CONSTANTS Waves = FALSE
///           Deadline = FALSE
///           HaltFair = TRUE
///           Flap = "self"
///           Fixed = {"drainset", "codrain", "view", "accept", "primary", "deliverer", "namedself"}
/// INVARIANT NoLastCopyLoss
/// ```
///
/// ```tlacfg DHTDepartureDrain:wideaccept
/// CONSTANTS Waves = FALSE
///           Deadline = FALSE
///           HaltFair = TRUE
///           Flap = "peer"
///           Fixed = {"drainset", "codrain", "exhaust", "selfcheck", "pruned", "view", "primary", "deliverer", "namedself",
///                    "replan", "exit", "revoke", "close", "lostleaves", "closefirst", "nackrefuses", "former"}
/// INVARIANT NoLastCopyLoss
/// INVARIANT ReportTruthful
/// INVARIANT ReceiverAgrees
/// ```
///
/// ```tlacfg DHTDepartureDrain:abandon
/// CONSTANTS Waves = FALSE
///           Deadline = TRUE
///           HaltFair = TRUE
///           Flap = "self"
///           Fixed <- AllFixes
/// INVARIANT NoLastCopyLoss
/// ```
///
/// ```tlacfg DHTDepartureDrain:waves
/// CONSTANTS Waves = TRUE
///           Deadline = FALSE
///           HaltFair = TRUE
///           Flap = "self"
///           Fixed = {"drainset", "codrain", "exhaust", "selfcheck", "pruned", "view", "accept", "primary", "deliverer", "namedself",
///                    "former"}
/// INVARIANT NoLastCopyLoss
/// ```
///
/// ```tlacfg DHTDepartureDrain:waves_n4
/// CONSTANTS Waves = TRUE
///           Deadline = FALSE
///           HaltFair = TRUE
///           Flap = "self"
///           Fixed = {"drainset", "codrain", "exhaust", "selfcheck", "pruned", "view", "accept", "primary", "deliverer", "namedself",
///                    "former"}
/// INVARIANT NoLastCopyLoss
/// ```
///
/// ```tlacfg DHTDepartureDrain:wavesset
/// CONSTANTS Waves = TRUE
///           Deadline = FALSE
///           HaltFair = TRUE
///           Flap = "self"
///           Fixed <- AllFixes
/// INVARIANT ReportTruthful
/// ```
///
/// ```tlacfg DHTDepartureDrain:allnamed
/// CONSTANTS Waves = FALSE
///           Deadline = FALSE
///           HaltFair = TRUE
///           Flap = "none"
///           Fixed <- AllFixes
/// INVARIANT NoLastCopyLoss
/// ```
///
/// ```tlacfg DHTDepartureDrain:strand
/// CONSTANTS Waves = FALSE
///           Deadline = FALSE
///           HaltFair = TRUE
///           Flap = "peer"
///           Fixed <- AllFixes
/// INVARIANT ReplicaPlacement
/// ```
///
/// ```tlacfg DHTDepartureDrain:allnamedpre
/// CONSTANTS Waves = FALSE
///           Deadline = FALSE
///           HaltFair = TRUE
///           Flap = "none"
///           Fixed = {"drainset", "codrain", "exhaust", "selfcheck", "pruned", "view", "accept", "deliverer", "namedself",
///                    "former"}
/// INVARIANT NoLastCopyLoss
/// ```
///
/// ```tlacfg DHTDepartureDrain:strandpre
/// CONSTANTS Waves = FALSE
///           Deadline = FALSE
///           HaltFair = TRUE
///           Flap = "peer"
///           Fixed = {"drainset", "codrain", "exhaust", "selfcheck", "pruned", "view", "accept", "deliverer", "namedself",
///                    "former"}
/// INVARIANT ReplicaPlacement
/// ```
///
/// ```tlacfg DHTDepartureDrain:nonamedself
/// CONSTANTS Waves = FALSE
///           Deadline = FALSE
///           HaltFair = TRUE
///           Flap = "none"
///           Fixed = {"drainset", "codrain", "exhaust", "selfcheck", "pruned", "view", "accept", "primary", "deliverer",
///                    "former"}
/// INVARIANT ReceiverAgrees
/// ```
///
/// ```tlacfg DHTDepartureDrain:report
/// CONSTANTS Waves = FALSE
///           Deadline = TRUE
///           HaltFair = TRUE
///           Flap = "peer"
///           Fixed <- AllFixes
/// INVARIANT ReportTruthful
/// ```
///
/// ```tlacfg DHTDepartureDrain:nodeliverer
/// CONSTANTS Waves = FALSE
///           Deadline = TRUE
///           HaltFair = TRUE
///           Flap = "peer"
///           Fixed = {"drainset", "codrain", "exhaust", "selfcheck", "pruned", "view", "accept", "primary", "namedself",
///                    "former"}
/// INVARIANT ReportTruthful
/// ```
///
/// ```tlacfg DHTDepartureDrain:flapcode
/// CONSTANTS Waves = FALSE
///           Deadline = FALSE
///           HaltFair = TRUE
///           Flap = "self"
///           Fixed <- AllFixes
/// INVARIANT NoLastCopyLoss
/// INVARIANT ReportTruthful
/// INVARIANT ReplicaDegree
/// INVARIANT ReplicaPlacement
/// ```
///
/// ```tlacfg DHTDepartureDrain:flap
/// CONSTANTS Waves = FALSE
///           Deadline = FALSE
///           HaltFair = TRUE
///           Flap = "self"
///           Fixed <- AllFixes
/// INVARIANT ReceiverAgrees
/// ```
///
/// ```tlacfg DHTDepartureDrain:allnamedflap
/// CONSTANTS Waves = FALSE
///           Deadline = FALSE
///           HaltFair = TRUE
///           Flap = "peer"
///           Fixed <- AllFixes
/// INVARIANT NoLastCopyLoss
/// ```
///
/// ```tlacfg DHTDepartureDrain:nohaltfair
/// CONSTANTS Waves = FALSE
///           Deadline = FALSE
///           HaltFair = FALSE
///           Flap = "self"
///           Fixed <- AllFixes
/// PROPERTY DrainCompletes
/// ```
///
/// ```tlacfg DHTDepartureDrain:closed
/// CONSTANTS Waves = FALSE
///           Deadline = FALSE
///           HaltFair = TRUE
///           Flap = "peer"
///           Fixed <- AllFixes
/// INVARIANT NoLastCopyLoss
/// INVARIANT ReportTruthful
/// INVARIANT ReceiverAgrees
/// INVARIANT ReplicaDegree
/// INVARIANT ReplicaPlacement
/// INVARIANT NewCopySafe
/// ```
///
/// ```tlacfg DHTDepartureDrain:closereach
/// CONSTANTS Waves = FALSE
///           Deadline = FALSE
///           HaltFair = TRUE
///           Flap = "peer"
///           Fixed <- AllFixes
/// INVARIANT NeverRefused
/// ```
///
/// ```tlacfg DHTDepartureDrain:closewaves
/// CONSTANTS Waves = TRUE
///           Deadline = FALSE
///           HaltFair = TRUE
///           Flap = "peer"
///           Fixed <- AllFixes
/// INVARIANT NoLastCopyLoss
/// INVARIANT ProbeNotHeld
/// PROPERTY DrainCompletes
/// ```
///
/// ```tlacfg DHTDepartureDrain:closenolearn
/// CONSTANTS Waves = TRUE
///           Deadline = FALSE
///           HaltFair = TRUE
///           Flap = "peer"
///           Fixed = {"drainset", "codrain", "exhaust", "selfcheck", "pruned", "view", "accept", "primary", "deliverer", "namedself",
///                    "replan", "exit", "revoke", "close", "closefirst", "nackrefuses", "probefirst", "former"}
/// INVARIANT NoLastCopyLoss
/// ```
///
/// ```tlacfg DHTDepartureDrain:closelate
/// CONSTANTS Waves = TRUE
///           Deadline = FALSE
///           HaltFair = TRUE
///           Flap = "peer"
///           Fixed = {"drainset", "codrain", "exhaust", "selfcheck", "pruned", "view", "accept", "primary", "deliverer", "namedself",
///                    "replan", "exit", "revoke", "close", "lostleaves", "nackrefuses", "probefirst", "former"}
/// INVARIANT NoLastCopyLoss
/// ```
///
/// ```tlacfg DHTDepartureDrain:noclose
/// CONSTANTS Waves = TRUE
///           Deadline = FALSE
///           HaltFair = TRUE
///           Flap = "peer"
///           Fixed = {"drainset", "codrain", "exhaust", "selfcheck", "pruned", "view", "accept", "primary", "deliverer", "namedself",
///                    "replan", "exit", "revoke", "lostleaves", "closefirst", "nackrefuses", "probefirst", "former"}
/// INVARIANT NoLastCopyLoss
/// ```
///
/// ```tlacfg DHTDepartureDrain:nackasack
/// CONSTANTS Waves = TRUE
///           Deadline = FALSE
///           HaltFair = TRUE
///           Flap = "peer"
///           Fixed = {"drainset", "codrain", "exhaust", "selfcheck", "pruned", "view", "accept", "primary", "deliverer", "namedself",
///                    "replan", "exit", "revoke", "close", "lostleaves", "closefirst", "probefirst", "former"}
/// INVARIANT NoLastCopyLoss
/// ```
///
/// ```tlacfg DHTDepartureDrain:probewaits
/// CONSTANTS Waves = TRUE
///           Deadline = FALSE
///           HaltFair = TRUE
///           Flap = "peer"
///           Fixed = {"drainset", "codrain", "exhaust", "selfcheck", "pruned", "view", "accept", "primary", "deliverer", "namedself",
///                    "replan", "exit", "revoke", "close", "lostleaves", "closefirst", "nackrefuses", "former"}
/// INVARIANT ProbeNotHeld
/// ```
///
/// ```tlacfg DHTDepartureDrain:reported
/// CONSTANTS Waves = FALSE
///           Deadline = FALSE
///           HaltFair = TRUE
///           Flap = "none"
///           Fixed <- AllFixes
/// INVARIANT KeyReported
/// ```
///
/// ```tlacfg DHTDepartureDrain:noexhaustreport
/// CONSTANTS Waves = FALSE
///           Deadline = FALSE
///           HaltFair = TRUE
///           Flap = "none"
///           Fixed = {"drainset", "codrain", "selfcheck", "pruned", "view", "accept", "primary", "deliverer", "namedself",
///                    "replan", "exit", "revoke", "close", "lostleaves", "closefirst", "nackrefuses", "probefirst", "former"}
/// INVARIANT KeyReported
/// ```
///
/// ```tlacfg DHTDepartureDrain:strayreported
/// CONSTANTS Waves = FALSE
///           Deadline = FALSE
///           HaltFair = TRUE
///           Flap = "none"
///           Fixed <- AllFixes
/// INVARIANT KeyReported
/// ```
///
/// ```tlacfg DHTDepartureDrain:noselfcheckreport
/// CONSTANTS Waves = FALSE
///           Deadline = FALSE
///           HaltFair = TRUE
///           Flap = "none"
///           Fixed = {"drainset", "codrain", "exhaust", "pruned", "view", "accept", "primary", "deliverer", "namedself",
///                    "replan", "exit", "revoke", "close", "lostleaves", "closefirst", "nackrefuses", "probefirst", "former"}
/// INVARIANT KeyReported
/// ```
///
/// ```tlacfg DHTDepartureDrain:noprunedsafe
/// CONSTANTS Waves = FALSE
///           Deadline = FALSE
///           HaltFair = TRUE
///           Flap = "peer"
///           Fixed = {"drainset", "codrain", "exhaust", "selfcheck", "view", "accept", "primary", "deliverer", "namedself",
///                    "replan", "exit", "revoke", "close", "lostleaves", "closefirst", "nackrefuses", "probefirst", "former"}
/// INVARIANT NewCopySafe
/// ```
///
/// ```tlacfg DHTDepartureDrain:write
/// CONSTANTS Waves = FALSE
///           Deadline = FALSE
///           HaltFair = TRUE
///           Flap = "none"
///           Fixed <- AllFixes
///           WQ <- Two
/// INVARIANT AckedKept
/// INVARIANT AckedPlaced
/// INVARIANT WriteNotRefused
/// INVARIANT ReceiverAgrees
/// INVARIANT ReportTruthful
/// ```
///
/// ```tlacfg DHTDepartureDrain:writereach
/// CONSTANTS Waves = FALSE
///           Deadline = FALSE
///           HaltFair = TRUE
///           Flap = "none"
///           Fixed <- AllFixes
///           WQ <- Two
/// INVARIANT NeverCountedLeaving
/// ```
///
/// ```tlacfg DHTDepartureDrain:writeskips
/// CONSTANTS Waves = FALSE
///           Deadline = FALSE
///           HaltFair = TRUE
///           Flap = "none"
///           Fixed = {"drainset", "codrain", "exhaust", "selfcheck", "pruned", "view", "accept", "primary", "deliverer",
///                    "namedself", "replan", "exit", "revoke", "close", "lostleaves", "closefirst", "nackrefuses", "probefirst", "former"}
///           WQ <- Two
/// INVARIANT WriteNotRefused
/// ```
///
/// ```tlacfg DHTDepartureDrain:writelate
/// CONSTANTS Waves = FALSE
///           Deadline = FALSE
///           HaltFair = TRUE
///           Flap = "none"
///           Fixed = {"drainset", "codrain", "exhaust", "selfcheck", "pruned", "view", "accept", "primary", "deliverer",
///                    "namedself", "replan", "exit", "revoke", "close", "lostleaves", "nackrefuses", "probefirst", "former", "writeleaving"}
///           WQ <- Two
/// INVARIANT AckedKept
/// ```
///
/// ```tlacfg DHTDepartureDrain:writenoclose
/// CONSTANTS Waves = FALSE
///           Deadline = FALSE
///           HaltFair = TRUE
///           Flap = "none"
///           Fixed = {"drainset", "codrain", "exhaust", "selfcheck", "pruned", "view", "accept", "primary", "deliverer",
///                    "namedself", "replan", "exit", "revoke", "lostleaves", "closefirst", "nackrefuses", "probefirst", "former", "writeleaving"}
///           WQ <- Two
/// INVARIANT AckedKept
/// ```
///
/// ```tlacfg DHTDepartureDrain:withdraw
/// CONSTANTS Waves = FALSE
///           Deadline = FALSE
///           HaltFair = TRUE
///           Flap = "none"
///           Fixed <- AllFixes
///           Withdraws <- On
/// INVARIANT NoLastCopyLoss
/// INVARIANT ReportTruthful
/// INVARIANT ReceiverAgrees
/// INVARIANT ReplicaDegree
/// INVARIANT ReplicaPlacement
/// ```
///
/// ```tlacfg DHTDepartureDrain:withdrawwrite
/// CONSTANTS Waves = FALSE
///           Deadline = FALSE
///           HaltFair = TRUE
///           Flap = "none"
///           Fixed <- AllFixes
///           WQ <- Two
///           Withdraws <- On
/// INVARIANT AckedKept
/// INVARIANT AckedPlaced
/// INVARIANT WriteNotRefused
/// INVARIANT ReceiverAgrees
/// ```
///
/// ```tlacfg DHTDepartureDrain:withdrawlive
/// CONSTANTS Waves = FALSE
///           Deadline = FALSE
///           HaltFair = TRUE
///           Flap = "none"
///           Fixed <- AllFixes
///           Withdraws <- On
/// PROPERTY DrainCompletes
/// ```
///
/// ```tlacfg DHTDepartureDrain:withdrawstuck
/// CONSTANTS Waves = FALSE
///           Deadline = FALSE
///           HaltFair = TRUE
///           Flap = "none"
///           Fixed = {"drainset", "codrain", "exhaust", "selfcheck", "pruned", "view", "accept", "primary", "deliverer",
///                    "namedself", "replan", "exit", "revoke", "close", "lostleaves", "closefirst", "nackrefuses", "probefirst", "former", "writeleaving"}
///           Withdraws <- On
/// PROPERTY DrainCompletes
/// ```
package org.pragmatica.dht;
