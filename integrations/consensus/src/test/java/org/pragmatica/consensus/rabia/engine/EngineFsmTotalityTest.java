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
package org.pragmatica.consensus.rabia.engine;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.pragmatica.consensus.rabia.engine.EngineEvent.*;
import org.pragmatica.consensus.rabia.engine.EngineFsmExpectedRows.Expected;
import org.pragmatica.consensus.rabia.engine.EngineFsmFixtures.Knobs;
import org.pragmatica.consensus.rabia.engine.EngineFsmFixtures.Sample;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.io.TimeSpan;

import org.junit.jupiter.api.Test;

import static org.pragmatica.consensus.rabia.engine.EngineFsmExpectedRows.ENTRIES;
import static org.pragmatica.consensus.rabia.engine.EngineFsmFixtures.*;
import static org.pragmatica.consensus.rabia.engine.EngineFsmFixtures.Sample.sample;
import static org.assertj.core.api.Assertions.assertThat;


/// Totality (R1-04, R4-03): the Java mirror of the spec's table checker, because the public repo cannot read the
/// private spec. For every (state, event) cell of the 5 x 19 table and every concrete valuation of the guard
/// predicates the cell's row family reads, exactly one row matches: no gap, no overlap.
///
/// Rows covered: all 83 spec rows, T-01 .. T-39b (listed in [#SPEC_ROWS]); the table's row count equals the spec's 83.
/// Valuations: every cell is enumerated under voters {absent, with self, without self} x quorumActive x inFlight, times
/// the event samples below, which realise each predicate the event's rows read (orderings of qseq, slot, epoch and
/// phase against the view; roster, history and core membership; digest match and the 100-slot conflict window; the
/// eligibility window edges; the far-ahead and decision-gap edges; the precomputed sync-coordinator values). Every
/// numeric guard term is sampled at bound - 1, bound and bound + 1.
///
/// The partition check proves the guards cover each cell exactly once, not that they agree with the spec: a boundary
/// shifted by one keeps the partition. [EngineFsmExpectedRows] is the spec-side oracle: every entry is a point of this
/// domain, and [EngineFsm#step] at that point fires the entry's row into the entry's next state.
class EngineFsmTotalityTest {
    static final List<String> SPEC_ROWS = List.of("T-01",
                                                  "T-02",
                                                  "T-02b",
                                                  "T-03",
                                                  "T-04a",
                                                  "T-04b",
                                                  "T-04c",
                                                  "T-04d",
                                                  "T-04e",
                                                  "T-04f",
                                                  "T-05",
                                                  "T-06",
                                                  "T-07a",
                                                  "T-07b",
                                                  "T-07c",
                                                  "T-08a",
                                                  "T-08b",
                                                  "T-09a",
                                                  "T-09b",
                                                  "T-09c",
                                                  "T-10",
                                                  "T-11",
                                                  "T-12a",
                                                  "T-12b",
                                                  "T-13a",
                                                  "T-13b",
                                                  "T-13c",
                                                  "T-13d",
                                                  "T-13e",
                                                  "T-13f",
                                                  "T-13i",
                                                  "T-13j",
                                                  "T-13k",
                                                  "T-13l",
                                                  "T-14",
                                                  "T-15",
                                                  "T-16a",
                                                  "T-16b",
                                                  "T-16c",
                                                  "T-16d",
                                                  "T-16e",
                                                  "T-16f",
                                                  "T-17",
                                                  "T-19",
                                                  "T-20a",
                                                  "T-20b",
                                                  "T-21a",
                                                  "T-21b",
                                                  "T-21c",
                                                  "T-21d",
                                                  "T-21e",
                                                  "T-21f",
                                                  "T-22",
                                                  "T-23a",
                                                  "T-23b",
                                                  "T-24a",
                                                  "T-24b",
                                                  "T-25a",
                                                  "T-25b",
                                                  "T-26a",
                                                  "T-26b",
                                                  "T-27a",
                                                  "T-27b",
                                                  "T-27c",
                                                  "T-28a",
                                                  "T-28b",
                                                  "T-28c",
                                                  "T-29a",
                                                  "T-29d",
                                                  "T-29b",
                                                  "T-29c",
                                                  "T-31",
                                                  "T-32",
                                                  "T-33",
                                                  "T-34",
                                                  "T-34b",
                                                  "T-35a",
                                                  "T-35b",
                                                  "T-35c",
                                                  "T-35d",
                                                  "T-38",
                                                  "T-39a",
                                                  "T-39b");

    static final int CELLS = 95;
    static final int VALUATIONS = 19560;
    static final int EXPECTED_ENTRIES = 197;

    /// One point of the domain: the view knobs (after the sample's tweak) and the event.
    record Point(Knobs knobs, EngineEvent event) {
        static Point point(Knobs knobs, EngineEvent event) {
            return new Point(knobs, event);
        }
    }

    @Test
    void theAlphabetIsTheNineteenPermittedEvents() {
        var permitted = Arrays.stream(EngineEvent.class.getPermittedSubclasses())
                              .map(Class::getName)
                              .toList();

        assertThat(EngineEvent.ALPHABET.stream()
                                       .map(Class::getName)
                                       .toList()).hasSize(19)
                                                 .containsExactlyInAnyOrderElementsOf(permitted);
        assertThat(EngineState.values()).hasSize(5);
    }

    @Test
    void theTableHoldsExactlyTheSpecRowsInSpecOrder() {
        assertThat(SPEC_ROWS).hasSize(83);
        assertThat(EngineFsm.rows().stream().map(EngineFsm.Row::id).toList()).containsExactlyElementsOf(SPEC_ROWS);
    }

    @Test
    void everyCellOfTheTableMatchesExactlyOneRow() {
        var violations = new ArrayList<String>();
        var cells = new TreeSet<String>();
        var reached = new TreeSet<String>();
        var valuations = 0;

        for (var state : EngineState.values()) {
            for (var eventType : EngineEvent.ALPHABET) {
                cells.add(state + "/" + eventType.getSimpleName());
            }
        }

        for (var point : domain()) {
            valuations++;
            var ids = EngineFsm.matchingRows(point.knobs().view(), point.event())
                               .stream()
                               .map(EngineFsm.Row::id)
                               .toList();

            reached.addAll(ids);
            if (ids.size() != 1) {
                violations.add(point.knobs().state()
                              + "/" + point.event()
                              + " " + point.knobs().voters()
                              + " quorumActive=" + point.knobs().quorumActive()
                              + " inFlight=" + point.knobs().inFlight()
                              + " -> " + ids);
            }
        }

        assertThat(cells).hasSize(CELLS);
        assertThat(valuations).isEqualTo(VALUATIONS);
        assertThat(violations).as("cells with zero or several matching rows (first 5 of %d): %s",
                                  violations.size(),
                                  violations.stream().limit(5).toList())
                  .isEmpty();
        assertThat(reached).as("every spec row is reachable").containsExactlyInAnyOrderElementsOf(SPEC_ROWS);
    }

    @Test
    void everyExpectedRowEntryIsADomainPointWhereStepFiresItsSpecRow() {
        var domain = domain().stream().collect(Collectors.toSet());
        var outside = ENTRIES.stream()
                             .filter(entry -> !domain.contains(pointOf(entry)))
                             .map(EngineFsmTotalityTest::describe)
                             .toList();
        var mismatches = ENTRIES.stream()
                                .filter(entry -> !fired(entry).equals(entry.row() + " -> " + entry.next()))
                                .map(entry -> describe(entry) + " but fired " + fired(entry))
                                .toList();

        assertThat(ENTRIES).hasSize(EXPECTED_ENTRIES);
        assertThat(ENTRIES.stream().map(EngineFsmTotalityTest::pointOf).distinct()).as("one entry per point")
                                                                                .hasSize(EXPECTED_ENTRIES);
        assertThat(outside).as("entries that are not points of the totality domain").isEmpty();
        assertThat(mismatches).as("entries where step fires another row or next state (%d)", mismatches.size())
                              .isEmpty();
        assertThat(ENTRIES.stream().map(Expected::row).collect(Collectors.toSet())).as("every spec row has an entry")
                                                                                .containsExactlyInAnyOrderElementsOf(SPEC_ROWS);
    }

    /// Every (state, event) cell under every global valuation and every sample of the cell's event: the totality domain.
    static List<Point> domain() {
        var result = new ArrayList<Point>();

        for (var state : EngineState.values()) {
            for (var eventType : EngineEvent.ALPHABET) {
                for (var knobs : globalValuations(state)) {
                    for (var sample : samples(eventType)) {
                        result.add(Point.point(sample.tweak().apply(knobs), sample.event()));
                    }
                }
            }
        }

        return result;
    }

    private static Point pointOf(Expected entry) {
        return Point.point(entry.knobs(), entry.event());
    }

    private static String fired(Expected entry) {
        return EngineFsm.step(entry.knobs().view(), entry.event())
                        .fold(Cause::message, transition -> transition.row() + " -> " + transition.next());
    }

    private static String describe(Expected entry) {
        return entry.knobs() + " / " + entry.event() + " expected " + entry.row() + " -> " + entry.next();
    }

    static List<Sample> samples(Class<? extends EngineEvent> type) {
        return switch (type.getSimpleName()) {
            case "GenesisConfigCommitted" -> genesisSamples();
            case "FormedPeerDiscovered" -> List.of(sample("FormedPeerDiscovered",
                                                          FormedPeerDiscovered.formedPeerDiscovered(FOREIGN_INC,
                                                                                                    cfg(FOREIGN_INC,
                                                                                                        EPOCH,
                                                                                                        WITH_SELF))));
            case "SyncMetaReq" -> epochs().stream().map(epoch -> sample("SyncMetaReq(epoch=" + epoch + ")",
                                                                        SyncMetaReq.syncMetaReq(PEER, SYNC_ROUND, epoch))).toList();
            case "SyncMetaResp" -> syncMetaRespSamples();
            case "SnapshotInstallComplete" -> snapshotSamples();
            case "ReconfigurationRequest" -> reconfigSamples();
            case "SyncRetryTimeout" -> List.of(sample("SyncRetryTimeout", SyncRetryTimeout.syncRetryTimeout()));
            case "SubmitBatch" -> List.of(sample("SubmitBatch", SubmitBatch.submitBatch()));
            case "NewBatch" -> List.of(sample("NewBatch", NewBatch.newBatch()));
            case "BallotOrPropose" -> ballotSamples();
            case "SlotResendTick" -> Stream.of(true, false).map(data -> sample("SlotResendTick(data=" + data + ")",
                                                                               knobs -> knobs.hasStallRebroadcastData(data),
                                                                               SlotResendTick.slotResendTick())).toList();
            case "RoundRequest" -> roundRequestSamples();
            case "Decision" -> decisionSamples();
            case "ApplySuccess" -> applySuccessSamples();
            case "ApplyThrowable" -> List.of(sample("ApplyThrowable", APPLY_THROWABLE));
            case "FarFutureOrGapTimeout" -> farFutureSamples();
            case "ClusterQuorumLost" -> Stream.of(QSEQ - 1, QSEQ, QSEQ + 1).map(qseq -> sample("ClusterQuorumLost(" + qseq
                                                                                              + ")",
                                                                                               ClusterQuorumLost.clusterQuorumLost(qseq))).toList();
            case "ClusterQuorumActive" -> quorumActiveSamples();
            case "StopRequested" -> List.of(sample("StopRequested", StopRequested.stopRequested()));
            default -> throw new IllegalStateException("No samples for " + type);
        };
    }

    static List<Sample> genesisSamples() {
        var result = new ArrayList<Sample>();

        for (var epoch : List.of(0L, 1L, EPOCH)) {
            for (var roster : List.of(WITH_SELF, WITHOUT_SELF)) {
                for (var inc : List.of(LOCAL_INC, FOREIGN_INC)) {
                    result.add(sample("GenesisConfigCommitted(epoch=" + epoch + ", " + roster + ", " + inc + ")",
                                      GenesisConfigCommitted.genesisConfigCommitted(cfg(inc, epoch, roster))));
                }
            }
        }

        return result;
    }

    static List<Sample> syncMetaRespSamples() {
        var result = new ArrayList<Sample>();

        for (var round : List.of(SYNC_ROUND - 1, SYNC_ROUND, SYNC_ROUND + 1)) {
            for (var sender : List.of(PEER, STRANGER)) {
                for (var epoch : epochs()) {
                    for (var confirmed : List.of(true, false)) {
                        for (var donor : List.of(PHASE - 1, PHASE, PHASE + 1)) {
                            result.add(sample("SyncMetaResp(round=" + round
                                             + ", " + sender
                                             + ", epoch=" + epoch
                                             + ", confirmed=" + confirmed
                                             + ", maxDonorPhase=" + donor
                                             + ")",
                                              knobs -> knobs.confirmedQuorum(confirmed)
                                                            .maxDonorPhase(donor),
                                              SyncMetaResp.syncMetaResp(sender,
                                                                        round,
                                                                        cfg(LOCAL_INC, epoch, WITH_SELF),
                                                                        donor)));
                        }
                    }
                }
            }
        }

        return result;
    }

    static List<Sample> snapshotSamples() {
        var result = new ArrayList<Sample>();

        for (var slot : List.of(PHASE - 1, PHASE, PHASE + 1)) {
            for (var inc : List.of(LOCAL_INC, FOREIGN_INC)) {
                for (var roster : List.of(WITH_SELF, WITHOUT_SELF)) {
                    result.add(sample("SnapshotInstallComplete(slot=" + slot + ", " + inc + ", " + roster + ")",
                                      SnapshotInstallComplete.snapshotInstallComplete(slot, cfg(inc, EPOCH, roster))));
                }
            }
        }

        return result;
    }

    static List<Sample> reconfigSamples() {
        return epochs().stream()
                     .flatMap(base -> reconfigTargets().map(targets -> sample("ReconfigurationRequest(base=" + base
                                                                             + ", " + targets
                                                                             + ")",
                                                                              ReconfigurationRequest.reconfigurationRequest(base,
                                                                                                                            targets))))
                     .toList();
    }

    static List<Sample> ballotSamples() {
        var result = new ArrayList<Sample>();

        for (var epoch : epochs()) {
            for (var sender : senders()) {
                for (var slot : List.of(PHASE - 101, PHASE - 1, PHASE, PHASE + 1, PHASE + W - 1, PHASE + W, PHASE + W + 1)) {
                    result.add(sample("BallotOrPropose(" + sender + ", epoch=" + epoch + ", slot=" + slot + ")",
                                      BallotOrPropose.ballotOrPropose(sender, epoch, slot)));
                }
            }
        }

        return result;
    }

    static List<Sample> roundRequestSamples() {
        var result = new ArrayList<Sample>();

        for (var epoch : epochs()) {
            for (var sender : senders()) {
                for (var slot : List.of(PHASE - 1, PHASE, PHASE + 1)) {
                    result.add(sample("RoundRequest(" + sender + ", epoch=" + epoch + ", slot=" + slot + ")",
                                      RoundRequest.roundRequest(sender, epoch, slot, 0)));
                }
            }
        }

        return result;
    }

    static List<Sample> decisionSamples() {
        return Stream.of(Decision.decision(PHASE - 101, DIVERGENT),
                         Decision.decision(PHASE - 100, DIVERGENT),
                         Decision.decision(PHASE - 100,
                                           decided(PHASE - 100)),
                         Decision.decision(PHASE - 99, DIVERGENT),
                         Decision.decision(PHASE - 50, DIVERGENT),
                         Decision.decision(PHASE - 2, DIVERGENT),
                         Decision.decision(PHASE - 1, DIVERGENT),
                         Decision.decision(PHASE - 1,
                                           decided(PHASE - 1)),
                         Decision.decision(PHASE, DIVERGENT),
                         Decision.decision(PHASE + 1, DIVERGENT),
                         Decision.decision(PHASE + W + 5, DIVERGENT))
                     .map(decision -> sample(decision.toString(),
                                             decision))
                     .toList();
    }

    static List<Sample> applySuccessSamples() {
        return Stream.of(Option.<Roster> none(),
                         Option.some(WITH_SELF),
                         Option.some(WITHOUT_SELF))
                     .map(reconfig -> sample("ApplySuccess(reconfig=" + reconfig + ")",
                                             ApplySuccess.applySuccess(PHASE,
                                                                       decided(PHASE),
                                                                       reconfig)))
                     .toList();
    }

    /// Each quorum-active sequence under the farAhead boundary: just inside, at and just beyond MAX_PHASE_AHEAD (T-33 vs
    /// T-34 in PAUSED).
    static List<Sample> quorumActiveSamples() {
        var result = new ArrayList<Sample>();

        for (var qseq : List.of(QSEQ - 1, QSEQ, QSEQ + 1)) {
            for (var observed : List.of(PHASE,
                                    PHASE + EngineFsm.MAX_PHASE_AHEAD - 1,
                                    PHASE + EngineFsm.MAX_PHASE_AHEAD,
                                    PHASE + EngineFsm.MAX_PHASE_AHEAD + 1)) {
                result.add(sample("ClusterQuorumActive(" + qseq + ", observed=" + observed + ")",
                                  knobs -> knobs.observedClusterPhase(observed),
                                  ClusterQuorumActive.clusterQuorumActive(qseq)));
            }
        }

        return result;
    }

    static List<Sample> farFutureSamples() {
        var result = new ArrayList<Sample>();
        var stalls = Arrays.asList(Option.<TimeSpan> none(),
                                   Option.some(GAP.plus(-1)),
                                   Option.some(GAP),
                                   Option.some(GAP.plus(1)));

        for (var observed : List.of(PHASE,
                                    PHASE + EngineFsm.MAX_PHASE_AHEAD - 1,
                                    PHASE + EngineFsm.MAX_PHASE_AHEAD,
                                    PHASE + EngineFsm.MAX_PHASE_AHEAD + 1)) {
            for (var stall : stalls) {
                result.add(sample("FarFutureOrGapTimeout(observed=" + observed + ", stall=" + stall + ")",
                                  knobs -> knobs.observedClusterPhase(observed)
                                                .slotStallTimer(stall),
                                  FarFutureOrGapTimeout.farFutureOrGapTimeout()));
            }
        }

        return result;
    }
}
