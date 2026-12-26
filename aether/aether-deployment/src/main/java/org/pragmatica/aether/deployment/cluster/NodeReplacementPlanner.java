// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster;

import org.pragmatica.aether.slice.kvstore.AetherValue.NodeReplacementPhase;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeReplacementValue;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.utils.Causes;


/// #1543 part E — the decision function of the replacement reconciler: what ONE committed record should do next, given
/// what the cluster looks like right now. Pure: no clock, no lock, no I/O, so every phase, every failure row and every
/// "the old node is already dead" case is a table of inputs and outputs.
///
/// The driver ([NodeReplacementReconciler]) executes a [Plan] in a fixed order: the [Effect] first, then the
/// compare-and-set of the record. A plan carries the record to commit on success and the one to commit on failure
/// (either may be `none`: hold and retry on the next tick). Nothing here remembers anything between calls: the record is
/// the whole state, so a new leader resumes from it and re-derives the rest from the observation.
///
/// ## Phases (core)
/// `PROVISIONING` → `JOINING` → `SWAPPING` → `CANARY` → `DRAINING_OLD` → `RETIRING_OLD` → `DONE`, with `ROLLED_BACK` /
/// `FAILED_KEPT_BOTH` as the other terminal outcomes. A dead original skips `DRAINING_OLD`: a corpse is never drained, it is
/// retired. `REVERTING` gives a worker's replacement up after a failed canary; a core revert exists only before the
/// original's removal (C-RV-2), which is the swap's own rollback, so after the removal a failing core replacement is an
/// ordinary dead voter: the voter reconciler heals it, the record surfaces it as kept both, and nothing is swapped back.
///
/// ## The caught-up gate
/// `JOINING → SWAPPING` is committed only on `caughtUp`, and only `SWAPPING` authorizes the voter swap
/// ([NodeReplacementIndex#voterSwaps]). `caughtUp` is the SAME predicate the voter reconciler uses to admit a candidate:
/// the replacement is a core member, ON_DUTY, and passes core admission. The swap is two reconfigurations, one voter each
/// (C-RPLAN-2): the replacement is added, and the original is removed only once the add's epoch is installed and settled,
/// so consensus-state catch-up past the add's slot is enforced by the voter reconciler's serial gate. `SWAPPING` leaves
/// for `CANARY` only when the engine reports the roster after the removal settled. Its deadline bounds only the wait
/// before the add (C-RV-1): once both seats are held only state ends the swap, either the removal applied or a dead
/// replacement healed out of the N+1 roster, after which the swap rolls back. DHT replicas and stream partitions the old
/// node held are NOT waited for before the swap: they move with the drain that follows, and `RETIRING_OLD` is not `DONE`
/// until the hand-off reports settled.
public final class NodeReplacementPlanner {
    private NodeReplacementPlanner() {}

    /// What a plan does to the world before it commits the record.
    public enum Effect {
        NONE,
        PROVISION,
        TERMINATE_REPLACEMENT,
        DRAIN_OLD,
        RETIRE_OLD
    }

    /// Where the old node's operator-style drain stands.
    public enum DrainState {
        NOT_REQUESTED,
        IN_PROGRESS,
        COMPLETE
    }

    /// The observable facts one decision reads. Booleans are named for the answer they give.
    public record Observation(long now,
                              boolean oldAlive,
                              boolean replacementKnown,
                              boolean replacementAlive,
                              boolean replacementCaughtUp,
                              boolean oldIsVoter,
                              boolean replacementIsVoter,
                              boolean rosterSettled,
                              boolean replacementReady,
                              String replacementVersion,
                              DrainState oldDrain,
                              String drainBlockedBy,
                              boolean oldDecommissioned,
                              boolean handoffSettled,
                              String drainRefusal,
                              boolean oldInstanceGone,
                              String reapFailure,
                              String provisionBlocker,
                              boolean oldDrainMayStillRun,
                              boolean replacementWasMember) {}

    /// Phase budgets. Every phase is bounded, so every replacement ends in a terminal phase.
    public record Timings(long provisioningMs,
                          long joiningMs,
                          long swappingMs,
                          long canaryMs,
                          long canaryWaitMs,
                          long drainingMs,
                          long retiringMs) {
        /// The system property that overrides the budgets (provisioning, joining, swapping, canary, canaryWait, draining,
        /// retiring, in milliseconds, comma-separated). Meant for the integration harness, where a "never joins" case must
        /// not wait ten minutes; an unparsable or short value is ignored and the defaults apply.
        public static final String OVERRIDE_PROPERTY = "aether.replacement.timings.ms";
        /// How long the replacement must stay healthy before the original is drained. A node that dies right after the swap is
        /// not declared dead by SWIM until its suspicion window has run out, so a canary that passes on its first look
        /// certifies a corpse; this is longer than the default suspect timeout, so a silent death is seen before the original
        /// is destroyed. [unverified: the suspect window itself, which is configurable; a cluster that raises it must raise this.]
        public static final long DEFAULT_CANARY_WAIT_MS = 30_000L;

        public static Timings defaults() {
            return parse(System.getProperty(OVERRIDE_PROPERTY, ""));
        }

        public static Timings parse(String commaSeparated) {
            var fallback = new Timings(120_000L,
                                       600_000L,
                                       180_000L,
                                       120_000L,
                                       DEFAULT_CANARY_WAIT_MS,
                                       600_000L,
                                       300_000L);
            var parts = commaSeparated.isBlank()
                        ? new String[0]
                        : commaSeparated.split(",");

            if (parts.length != 7) {
                return fallback;
            }

            return Result.lift(Causes::fromThrowable,
                               () -> java.util.Arrays.stream(parts)
                                                     .mapToLong(part -> Long.parseLong(part.trim()))
                                                     .toArray())
                         .map(v -> new Timings(v[0], v[1], v[2], v[3], v[4], v[5], v[6]))
                         .or(fallback);
        }
    }

    /// What to do, and what the record becomes on success (`next`) or on failure of the effect (`onFailure`).
    public record Plan(Effect effect, Option<NodeReplacementValue> next, Option<NodeReplacementValue> onFailure) {
        static Plan hold() {
            return new Plan(Effect.NONE, Option.none(), Option.none());
        }

        static Plan commit(NodeReplacementValue next) {
            return new Plan(Effect.NONE, Option.some(next), Option.none());
        }

        static Plan act(Effect effect, NodeReplacementValue next, NodeReplacementValue onFailure) {
            return new Plan(effect, Option.some(next), Option.some(onFailure));
        }

        static Plan act(Effect effect) {
            return new Plan(effect, Option.none(), Option.none());
        }
    }

    /// Reason markers committed into `reason` so an operator-visible transition happens once per commit.
    public static final String JOIN_OVERDUE = "join-overdue";
    public static final String DRAIN_BLOCKED = "drain-blocked: ";
    public static final String CANARY_OK_SINCE = "canary-ok-since:";
    /// The old node left the ready set while its drain was not over (#4715): a new leader must not take it for a crashed one.
    public static final String DRAIN_UNFINISHED = "drain-unfinished";
    /// While the drain gate holds the old node, its retiring deadline moves on at most once per this step. [taste, marked: chosen, not measured]
    static final long DRAIN_HOLD_STEP_MS = 30_000L;

    public static Plan plan(NodeReplacementValue record, Observation o, Timings t) {
        return switch (record.phase()) {
            case PROVISIONING -> provisioning(record, o, t);
            case JOINING -> joining(record, o, t);
            case SWAPPING -> swapping(record, o, t);
            case CANARY -> canary(record, o, t);
            case DRAINING_OLD -> drainingOld(record, o, t);
            case RETIRING_OLD -> retiringOld(record, o, t);
            case REVERTING -> reverting(record, o, t);
            case DONE, ROLLED_BACK, FAILED_KEPT_BOTH, UNKNOWN -> Plan.hold();
        };
    }

    private static Plan provisioning(NodeReplacementValue r, Observation o, Timings t) {
        if (o.now() > r.phaseDeadlineMs()) {
            return rollBack(r, o, t, provisioningDeadline(o));
        }

        if (isExternal(r) || o.replacementKnown()) {
            return Plan.commit(r.advanced(NodeReplacementPhase.JOINING,
                                          o.now() + t.joiningMs(),
                                          ""));
        }

        return Plan.act(Effect.PROVISION,
                        r.advanced(NodeReplacementPhase.JOINING,
                                   o.now() + t.joiningMs(),
                                   ""),
                        r.advanced(NodeReplacementPhase.ROLLED_BACK, o.now(), "provisioning refused"));
    }

    /// The deadline's cause names what kept provisioning from starting when the observation knows it (#2098: the committed
    /// source configuration the fleet inventory is built from never appeared), so the operator is not left with a bare deadline.
    private static String provisioningDeadline(Observation o) {
        return o.provisionBlocker()
                .isEmpty()
               ? "provisioning deadline"
               : "provisioning deadline: " + o.provisionBlocker();
    }

    private static Plan joining(NodeReplacementValue r, Observation o, Timings t) {
        if (o.replacementKnown() && !o.replacementAlive() && !isExternal(r)) {
            return rollBack(r, o, t, "replacement died while joining");
        }

        if (o.now() > r.phaseDeadlineMs()) {
            return rollBack(r, o, t, "join deadline");
        }

        if (o.replacementCaughtUp()) {
            // A worker holds no consensus seat, so there is no swap to authorize: it goes straight to the canary.
            return isCore(r)
                   ? Plan.commit(r.advanced(NodeReplacementPhase.SWAPPING,
                                            o.now() + t.swappingMs(),
                                            ""))
                   : Plan.commit(r.advanced(NodeReplacementPhase.CANARY,
                                            o.now() + t.canaryMs(),
                                            ""));
        }

        var overdueAt = r.phaseDeadlineMs() - t.joiningMs() / 2;

        if (o.now() > overdueAt && !JOIN_OVERDUE.equals(r.reason())) {
            return Plan.commit(r.advanced(NodeReplacementPhase.JOINING, r.phaseDeadlineMs(), JOIN_OVERDUE));
        }

        return Plan.hold();
    }

    private static Plan swapping(NodeReplacementValue r, Observation o, Timings t) {
        if (o.replacementIsVoter() && !o.oldIsVoter() && o.rosterSettled()) {
            return Plan.commit(r.advanced(NodeReplacementPhase.CANARY,
                                          o.now() + t.canaryMs(),
                                          ""));
        }

        if (o.replacementKnown() && !o.replacementAlive()) {
            return replacementDiedWhileSwapping(r, o, t);
        }

        if (o.now() > r.phaseDeadlineMs()) {
            return swapDeadline(r, o, t);
        }

        return Plan.hold();
    }

    /// Before the add the dead replacement is rolled back. With both seats held (C-RV-1, rulings :401) the voter reconciler
    /// heals the N+1 roster by removing the dead replacement, and the row before the add then rolls back: no verdict in
    /// between. After the removal it is an ordinary dead voter (C-RV-2): surfaced, never reverted.
    private static Plan replacementDiedWhileSwapping(NodeReplacementValue r, Observation o, Timings t) {
        if (o.oldIsVoter()) {
            return o.replacementIsVoter()
                   ? Plan.hold()
                   : rollBackWhenSettled(r, o, t, "replacement died before the swap");
        }

        return Plan.commit(r.advanced(NodeReplacementPhase.FAILED_KEPT_BOTH, o.now(), "replacement died after the swap"));
    }

    /// C-RV-1: the deadline bounds only the wait before the add. Once the replacement holds a seat only state ends the swap.
    private static Plan swapDeadline(NodeReplacementValue r, Observation o, Timings t) {
        if (o.replacementIsVoter()) {
            return Plan.hold();
        }

        return o.oldIsVoter()
               ? rollBackWhenSettled(r, o, t, "swap deadline")
               : Plan.commit(r.advanced(NodeReplacementPhase.FAILED_KEPT_BOTH,
                                        o.now(),
                                        "swap deadline: neither node holds a seat"));
    }

    private static Plan canary(NodeReplacementValue r, Observation o, Timings t) {
        var versionOk = r.targetVersion().isEmpty() || r.targetVersion().equals(o.replacementVersion());
        var healthy = o.replacementAlive() && o.replacementReady() && versionOk;

        if (healthy && canaryHeldLongEnough(r, o, t)) {
            return Plan.commit(r.advanced(NodeReplacementPhase.DRAINING_OLD,
                                          o.now() + t.drainingMs(),
                                          ""));
        }

        if (healthy && t.canaryWaitMs() > 0 && !r.reason().startsWith(CANARY_OK_SINCE)) {
            return Plan.commit(r.advanced(NodeReplacementPhase.CANARY, r.phaseDeadlineMs(), CANARY_OK_SINCE + o.now()));
        }

        if (!o.replacementAlive() || o.now() > r.phaseDeadlineMs()) {
            return revertOrKeep(r,
                                o,
                                t,
                                o.replacementAlive()
                                ? "canary deadline"
                                : "replacement died in canary");
        }

        return Plan.hold();
    }

    private static boolean canaryHeldLongEnough(NodeReplacementValue r, Observation o, Timings t) {
        if (t.canaryWaitMs() <= 0) {
            return true;
        }

        return r.reason()
                .startsWith(CANARY_OK_SINCE) && o.now() - since(r.reason()) >= t.canaryWaitMs();
    }

    private static long since(String reason) {
        return Long.parseLong(reason.substring(CANARY_OK_SINCE.length()));
    }

    /// A failed worker canary gives the replacement up while the original still serves. A core canary runs after the
    /// original's removal, and a removed VoterId never returns (C-RV-2, rabia.md:434): the failure is surfaced and both nodes
    /// are kept, nothing is swapped back, and a dead replacement is healed by the voter reconciler like any dead voter.
    private static Plan revertOrKeep(NodeReplacementValue r, Observation o, Timings t, String why) {
        if (!isCore(r)) {
            // Nothing was swapped, so there is no seat to give back: give the replacement up while the original still serves.
            return o.oldAlive()
                   ? rollBack(r, o, t, why)
                   : Plan.commit(r.advanced(NodeReplacementPhase.FAILED_KEPT_BOTH,
                                            o.now(),
                                            why + "; the original is gone"));
        }

        return Plan.commit(r.advanced(NodeReplacementPhase.FAILED_KEPT_BOTH,
                                      o.now(),
                                      o.oldAlive()
                                      ? why + "; the original's seat is removed and never returns"
                                      : why + "; the original is gone"));
    }

    private static Plan reverting(NodeReplacementValue r, Observation o, Timings t) {
        // A worker holds no seat, so a settled "roll back" of a kept-both worker pair has nothing to swap back: it only gives the
        // replacement up, and only while the original is there to carry on: with the original gone the replacement is the last
        // node of the pair and is kept.
        if (!isCore(r) && !o.oldAlive()) {
            return Plan.commit(r.advanced(NodeReplacementPhase.FAILED_KEPT_BOTH,
                                          o.now(),
                                          "the original is gone; the replacement is kept"));
        }

        if (revertible(r, o)) {
            return terminateReplacement(r, o, r.reason());
        }
        // C-RV-2: a core revert exists only before the original's removal. Once it holds no seat there is nothing to swap
        // back (a removed VoterId never returns), so the request is refused at once and the pair is kept, not reverted.
        if (!o.oldIsVoter()) {
            return Plan.commit(r.advanced(NodeReplacementPhase.FAILED_KEPT_BOTH,
                                          o.now(),
                                          "revert refused: the original's seat is removed and never returns"));
        }
        // The deadline bounds the wait for the replacement's seat to go. Without a seat only an unsettled roster is in the way: that holds, as before the
        // swap, however long the replacement's drain took.
        if (o.replacementIsVoter() && o.now() > r.phaseDeadlineMs()) {
            return Plan.commit(r.advanced(NodeReplacementPhase.FAILED_KEPT_BOTH, o.now(), "swap back did not settle"));
        }

        return Plan.hold();
    }

    private static Plan drainingOld(NodeReplacementValue r, Observation o, Timings t) {
        if (!o.oldAlive()) {
            return Plan.commit(r.advanced(NodeReplacementPhase.RETIRING_OLD,
                                          o.now() + t.retiringMs(),
                                          o.oldDrainMayStillRun()
                                          ? DRAIN_UNFINISHED
                                          : ""));
        }

        if (o.oldDrain() == DrainState.COMPLETE) {
            return Plan.commit(r.advanced(NodeReplacementPhase.RETIRING_OLD,
                                          o.now() + t.retiringMs(),
                                          ""));
        }

        if (replacementLost(o)) {
            return o.oldDrain() == DrainState.NOT_REQUESTED
                   ? revertOrKeep(r, o, t, "replacement died before the old node was drained")
                   : Plan.commit(r.advanced(NodeReplacementPhase.FAILED_KEPT_BOTH,
                                            o.now(),
                                            "replacement died while the old node drains"));
        }

        if (o.now() > r.phaseDeadlineMs()) {
            return Plan.commit(r.advanced(NodeReplacementPhase.FAILED_KEPT_BOTH, o.now(), blocked(r, o)));
        }

        return drainStep(r, o);
    }

    private static Plan drainStep(NodeReplacementValue r, Observation o) {
        var blocked = !o.drainBlockedBy().isEmpty();
        var markedBlocked = r.reason().startsWith(DRAIN_BLOCKED);

        if (blocked && !markedBlocked) {
            return Plan.commit(r.advanced(NodeReplacementPhase.DRAINING_OLD,
                                          r.phaseDeadlineMs(),
                                          DRAIN_BLOCKED + o.drainBlockedBy()));
        }

        if (!blocked && markedBlocked) {
            return Plan.commit(r.advanced(NodeReplacementPhase.DRAINING_OLD, r.phaseDeadlineMs(), ""));
        }

        return Plan.act(Effect.DRAIN_OLD);
    }

    private static String blocked(NodeReplacementValue r, Observation o) {
        return o.drainBlockedBy()
                .isEmpty()
               ? "drain did not complete (leader's view: oldAlive=" + o.oldAlive()
                + ", drain=" + o.oldDrain()
                + ", replacementKnown=" + o.replacementKnown()
                + ", replacementAlive=" + o.replacementAlive() + refusal(o)
                + ")"
               : DRAIN_BLOCKED + o.drainBlockedBy();
    }

    /// Why the drain admission last said no, when it said no for a reason other than the slice floor (which has its own marker).
    private static String refusal(Observation o) {
        return o.drainRefusal()
                .isEmpty()
               ? ""
               : ", drain refused: " + o.drainRefusal();
    }

    private static Plan retiringOld(NodeReplacementValue r, Observation o, Timings t) {
        if (o.oldDecommissioned() && o.handoffSettled() && o.oldInstanceGone()) {
            return Plan.commit(r.advanced(NodeReplacementPhase.DONE, o.now(), ""));
        }

        if (replacementLost(o)) {
            // The original is still up and the replacement is gone: do not finish destroying the one node that is left of the
            // pair. Both are kept for the operator (settle) or for auto-heal to repair.
            return Plan.commit(r.advanced(NodeReplacementPhase.FAILED_KEPT_BOTH,
                                          o.now(),
                                          "replacement died before the old node retired"));
        }

        if (o.oldDrainMayStillRun() && r.phaseDeadlineMs() < o.now() + t.retiringMs()) {
            // am8: time held by the drain gate is not retiring time. The new deadline is in the record, so it holds for the next leader too; the
            // step spares a commit per tick. The reason stays: it tells that leader that the drain was unfinished.
            return Plan.commit(r.advanced(NodeReplacementPhase.RETIRING_OLD,
                                          o.now() + t.retiringMs() + DRAIN_HOLD_STEP_MS,
                                          r.reason()));
        }

        if (o.now() > r.phaseDeadlineMs()) {
            // The cluster may already be correct, but a replacement is not DONE while the old instance may still be running at the
            // provider (and billing): without a confirmed termination the operator is told, never a silent DONE.
            return o.oldInstanceGone()
                   ? Plan.commit(r.advanced(NodeReplacementPhase.DONE,
                                            o.now(),
                                            "retirement overdue: the cluster is already correct"))
                   : Plan.commit(r.advanced(NodeReplacementPhase.FAILED_KEPT_BOTH,
                                            o.now(),
                                            "old node retired but its instance is not confirmed terminated at the provider (" + unconfirmed(o)
                                           + "); terminate it, then settle keep-new"));
        }

        return Plan.act(Effect.RETIRE_OLD);
    }

    private static String unconfirmed(Observation o) {
        return o.reapFailure()
                .isEmpty()
               ? "no termination attempt completed"
               : o.reapFailure();
    }

    /// A swap that was already requested can still install, so the replacement is terminated only once the engine reports the
    /// roster settled and the original still holds its seat; until then the answer is not known and the record holds.
    /// The replacement was seen and is gone while the original is still alive: the original is the only node of the pair left.
    private static boolean replacementLost(Observation o) {
        return o.oldAlive()
               && o.replacementKnown()
               && !o.replacementAlive();
    }

    private static Plan rollBackWhenSettled(NodeReplacementValue r, Observation o, Timings t, String why) {
        return o.rosterSettled()
               ? rollBack(r, o, t, why)
               : Plan.hold();
    }

    /// am9: the termination of a replacement that was a member may wait for its drain, and the replacement may be up again meanwhile. So the decision is
    /// committed first: REVERTING leads only to ROLLED_BACK or FAILED_KEPT_BOTH, and authorizes no swap. One that was never a member has no drain.
    private static Plan rollBack(NodeReplacementValue r, Observation o, Timings t, String why) {
        return o.replacementKnown() && revertible(r, o) || heldByAnUnsettledRoster(r, o)
               ? Plan.commit(r.advanced(NodeReplacementPhase.REVERTING,
                                        o.now() + t.swappingMs(),
                                        why))
               : terminateReplacement(r, o, why);
    }

    /// The same decision before the roster has settled: REVERTING then holds until it has. Only for a replacement this leader saw as a member: any other has
    /// no drain and is deleted at once, settled roster or not (am7 (3)).
    private static boolean heldByAnUnsettledRoster(NodeReplacementValue r, Observation o) {
        return isCore(r)
               && o.replacementWasMember()
               && o.oldIsVoter()
               && !o.replacementIsVoter()
               && !o.rosterSettled();
    }

    /// Whether giving the replacement up leaves the original to carry on: a worker's is up; a core's holds its seat, the replacement none, and no swap is
    /// under way.
    private static boolean revertible(NodeReplacementValue r, Observation o) {
        return isCore(r)
               ? o.oldIsVoter()
                 && !o.replacementIsVoter()
                 && o.rosterSettled()
               : o.oldAlive();
    }

    private static Plan terminateReplacement(NodeReplacementValue r, Observation o, String why) {
        return Plan.act(Effect.TERMINATE_REPLACEMENT,
                        r.advanced(NodeReplacementPhase.ROLLED_BACK, o.now(), why),
                        replacementNotTerminated(r, o));
    }

    /// A rollback is ROLLED_BACK only once the replacement's instance is confirmed gone; when the termination keeps failing
    /// the pair is kept for the operator, with the last cause, instead of reporting a rollback that left a node running.
    private static NodeReplacementValue replacementNotTerminated(NodeReplacementValue r, Observation o) {
        return r.advanced(NodeReplacementPhase.FAILED_KEPT_BOTH,
                          o.now(),
                          "replacement could not be rolled back: its instance is not confirmed terminated at the provider (" + unconfirmed(o)
                         + "); terminate it, then settle roll-back");
    }

    private static boolean isCore(NodeReplacementValue r) {
        return "core".equalsIgnoreCase(r.role());
    }

    private static boolean isExternal(NodeReplacementValue r) {
        return NodeReplacementValue.MODE_EXTERNAL.equals(r.mode());
    }
}
