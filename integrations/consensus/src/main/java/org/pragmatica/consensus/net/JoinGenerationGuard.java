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
package org.pragmatica.consensus.net;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;

import org.pragmatica.consensus.ConsensusError;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Functions.Fn0;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.parse.Number;
import org.pragmatica.lang.utils.SharedScheduler;


/// Wire-generation join guard (#2981 step 6): a node refuses to start when a core member that has already
/// completed its handshake advertises a LOWER wire generation, because an older node cannot decode the records
/// this node writes. The decision reads Hello labels only.
///
/// - Handshaken, no [NodeInfo#LABEL_WIRE_GENERATION] label: generation 1 (pre-guard), refused.
/// - Not yet handshaken: unknown, never "older" — the guard waits for it up to the wait bound, then proceeds,
///   deciding only over the members that did handshake. A cold stop-the-world start is therefore never refused.
/// - A label that is not a decimal integer counts as generation 1 (refuse: the safe failure direction) [guess].
///
/// Protects only the NEW node; an old binary rejoining an upgraded cluster is stopped only by the operator
/// procedure (`aether/upgrade.sh`).
public interface JoinGenerationGuard {
    /// This binary's wire generation. PINNED until GA (owner ruling O-1216-WIRE): no backward compatibility is owed before GA, so wire
    /// changes land WITHOUT a bump and `scripts/wire-generation-check.sh` refuses any PR that changes this value or the `GENERATION` line
    /// of `wire-assignment-baseline.txt` (which records it). After GA, bump on every wire/codec change an older node cannot decode.
    /// History of the bumps made before the pin:
    /// 3: #3303 RA-3b (`BackupRestoreValue` changed shape).
    /// 4: #420 flag day (`ArtifactContentValue` re-tagged, artifact-content binding added).
    /// 5: #3303 RA-2 (`TransactionResult` gained its refusal).
    /// 6: #3481 M1b (`ReadRefusal.Kind` enum changed).
    /// 7: #3334 S1a-1a flag day (`ConsumerAssignmentValue`, `AssignmentToken` and `StreamCursorCheckpointValue` re-tagged, `member` added).
    /// 8: #3530 (four dead key types and their values left the wire baseline: their TAG and SHAPE lines are gone).
    /// 9: #3458 M-1b (`ReadRefusal` gained its removal cause).
    /// 10: #3458 M-1c (`ReadRefusal` gained its removal-cause set, `causes`).
    /// 11: #3458 W-4 (`ReadRefusal.Kind` gained `BELOW_COPY_TAIL`; `UNKNOWN`'s ordinal moved from 16 to 17).
    /// 12: #3345 (`DHTMessage.MigrationDataAck` gained `bootToken`, `storeGeneration` and `draining`).
    /// 13: #3458 M-1 (`StreamDeclaration` gained `storage`; `StreamConfigValue` moved from tag 2920 to 3014).
    /// 14: #3359 (`IncarnationTag` gained `lineageId`).
    /// 15: #3041 (`ConsumerGroupValue` and `ConsumerGroupTombstone` gained `streamIncarnation`).
    /// 16: #3389 (`AppBlueprintValue` gained `declaredRoutes`).
    /// 17: #3828 (semantic: `TerminationRetirement` judges `NodeDepartureValue` and `ActivationDirectiveValue` by one epoch comparison; four `SEMANTIC` baseline lines).
    /// 18: #3885 M1 (`KVCommand.RefusalKind` gained `GUARD`, `EPOCH`, `SCOPE` and `SPECIAL` before `UNKNOWN`; `UNKNOWN`'s ordinal moved from 6 to 10).
    /// 19: #3413, ONE bump for the integration branch (G42, one wire bump per release-branch PR): P6 (the hold wire left: `ClusterSyncPong` lost its `heldReport` component, `HeldReport` and `HeldEnd` left the wire baseline, tags 2960 and 2961 retired); P10b (`ClusterSyncPing` gained the `drainView` component); G40 (`DrainLedger` gained the `endedAttempts` component and the `EndedAttempt` type). An older node decodes the new ping and ledger one component short.
    /// 20: #3413 P7a (`ClusterSyncPong` gained its trailing `reported` component, `Option<ReportedInstance>`; the old-shape constructor defaults it to none).
    /// 21: #3980 D1 round 3 (`ClusterSyncPing.drainNodes` retyped from `Set<NodeId>` to `Map<NodeId, Long>`: each commanded node carries the boot token of the process the command is bound to).
    /// 22: #3980 D2 (`EndCause` gained `COMPLETED_WITH_DATA_AT_RISK` before `UNKNOWN`, whose ordinal moved from 5 to 6).
    int WIRE_GENERATION = 22;
    /// Bound on waiting for core members to handshake [guess: taste; a constant, not configuration].
    TimeSpan JOIN_GENERATION_WAIT = TimeSpan.timeSpan(10).seconds();
    /// Handshake poll cadence while waiting.
    TimeSpan POLL_INTERVAL = TimeSpan.timeSpan(50).millis();

    /// The labels this node's Hello carries: `labels` with [#WIRE_GENERATION] stamped, so no assembly can omit it.
    /// A label the assembly set itself wins (the Ember seam that boots an older generation); production sets none.
    static Map<String, String> advertised(Map<String, String> labels) {
        return labels.containsKey(NodeInfo.LABEL_WIRE_GENERATION)
               ? Map.copyOf(labels)
               : stamped(labels);
    }

    /// The generation this node runs: the one its Hello advertises (see [#advertised]).
    static int ownGeneration(Map<String, String> selfLabels) {
        return generationOf(advertised(selfLabels));
    }

    private static Map<String, String> stamped(Map<String, String> labels) {
        var stamped = new HashMap<>(labels);

        stamped.put(NodeInfo.LABEL_WIRE_GENERATION, Integer.toString(WIRE_GENERATION));

        return Map.copyOf(stamped);
    }

    /// The wire generation a handshaken peer advertises: its label, or 1 when absent or unreadable.
    static int generationOf(Map<String, String> labels) {
        return Option.option(labels.get(NodeInfo.LABEL_WIRE_GENERATION))
                     .flatMap(JoinGenerationGuard::parseGeneration)
                     .or(1);
    }

    private static Option<Integer> parseGeneration(String raw) {
        return Number.parseInt(raw).option();
    }

    /// Waits until every member in `members` has handshaken or `wait` elapses, whichever is first, failing at
    /// once with [ConsensusError.WireGenerationRefused] as soon as any handshaken member is LOWER than `own`.
    ///
    /// Without label agreement the wait is bounded by `wait` alone, so it needs no end signal of its own.
    ///
    /// @param members  the decision set (core voters other than this node)
    /// @param labelsOf Hello labels per member, empty until that member has handshaken
    static Promise<Unit> admit(Set<NodeId> members,
                               Fn1<Option<Map<String, String>>, NodeId> labelsOf,
                               TimeSpan wait,
                               int own) {
        return admit(members, labelsOf, wait, own, LabelAgreement.none(), () -> false);
    }

    /// [#admit(Set, Fn1, TimeSpan, int)] that also requires label agreement (#3525): it fails at once with
    /// [ConsensusError.LabelAgreementRefused] as soon as any handshaken member differs from this node in an agreeing
    /// label, and it succeeds only when the generation wait has settled AND `agreement` has seen its quorum. The quorum has no
    /// deadline: past `wait` with the quorum incomplete the guard keeps polling, and tells `agreement` once which members are missing.
    ///
    /// The wait lives no longer than the consumer it serves (#3525): `ended` is read at the top of every poll, before it decides,
    /// notices or reschedules; once it reads true the wait cancels its promise, schedules no further poll and tells `agreement` nothing.
    ///
    /// @param ended true once the consumer of this wait (the engine) has stopped; a required argument, because the quorum wait has no
    ///              deadline of its own
    static Promise<Unit> admit(Set<NodeId> members,
                               Fn1<Option<Map<String, String>>, NodeId> labelsOf,
                               TimeSpan wait,
                               int own,
                               LabelAgreement agreement,
                               Fn0<Boolean> ended) {
        return poll(members,
                    labelsOf,
                    System.nanoTime() + wait.nanos(),
                    own,
                    agreement.episode(),
                    ended,
                    Promise.promise());
    }

    private static Promise<Unit> poll(Set<NodeId> members,
                                      Fn1<Option<Map<String, String>>, NodeId> labelsOf,
                                      long deadlineNanos,
                                      int own,
                                      LabelAgreement agreement,
                                      Fn0<Boolean> ended,
                                      Promise<Unit> promise) {
        return ended.apply()
               ? promise.cancel()
               : decide(members, labelsOf, deadlineNanos, own, agreement, ended, promise);
    }

    private static Promise<Unit> decide(Set<NodeId> members,
                                        Fn1<Option<Map<String, String>>, NodeId> labelsOf,
                                        long deadlineNanos,
                                        int own,
                                        LabelAgreement agreement,
                                        Fn0<Boolean> ended,
                                        Promise<Unit> promise) {
        return firstLower(members, labelsOf, own).orElse(() -> agreement.firstMismatch(members, labelsOf))
                         .fold(() -> settleOrWait(members, labelsOf, deadlineNanos, own, agreement, ended, promise),
                               promise::fail);
    }

    private static Promise<Unit> settleOrWait(Set<NodeId> members,
                                              Fn1<Option<Map<String, String>>, NodeId> labelsOf,
                                              long deadlineNanos,
                                              int own,
                                              LabelAgreement agreement,
                                              Fn0<Boolean> ended,
                                              Promise<Unit> promise) {
        var pastDeadline = System.nanoTime() - deadlineNanos >= 0;
        var allHandshaken = members.stream().allMatch(member -> labelsOf.apply(member)
                                                                        .isPresent());
        var quorumSeen = agreement.reached(members, labelsOf);

        return (allHandshaken || pastDeadline) && quorumSeen
               ? settle(agreement, promise)
               : reschedule(members, labelsOf, deadlineNanos, own, agreement, ended, promise, pastDeadline);
    }

    private static Promise<Unit> settle(LabelAgreement agreement, Promise<Unit> promise) {
        var _ = agreement.noticeComplete();

        return promise.succeed(Unit.unit());
    }

    private static Promise<Unit> reschedule(Set<NodeId> members,
                                            Fn1<Option<Map<String, String>>, NodeId> labelsOf,
                                            long deadlineNanos,
                                            int own,
                                            LabelAgreement agreement,
                                            Fn0<Boolean> ended,
                                            Promise<Unit> promise,
                                            boolean pastDeadline) {
        var _ = pastDeadline
                ? agreement.noticeIncomplete(members, labelsOf)
                : Unit.unit();
        var _ = SharedScheduler.schedule(() -> poll(members, labelsOf, deadlineNanos, own, agreement, ended, promise),
                                         POLL_INTERVAL);

        return promise;
    }

    private static Option<ConsensusError> firstLower(Set<NodeId> members,
                                                     Fn1<Option<Map<String, String>>, NodeId> labelsOf,
                                                     int own) {
        return Option.from(members.stream()
                                  .sorted()
                                  .flatMap(member -> refusalFor(member,
                                                                labelsOf.apply(member),
                                                                own).stream())
                                  .findFirst());
    }

    private static Option<ConsensusError> refusalFor(NodeId member, Option<Map<String, String>> labels, int own) {
        return labels.map(JoinGenerationGuard::generationOf)
                     .filter(generation -> generation < own)
                     .map(generation -> (ConsensusError) new ConsensusError.WireGenerationRefused(member,
                                                                                                  generation,
                                                                                                  own));
    }
}
