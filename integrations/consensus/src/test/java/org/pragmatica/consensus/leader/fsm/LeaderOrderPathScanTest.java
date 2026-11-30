/*
 *  Copyright (c) 2020-2025 Sergiy Yevtushenko.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 */
package org.pragmatica.consensus.leader.fsm;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.TreeMap;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// #3846 scans S3 and S4 (memo r3 §2.4; S1 is [LeaderSinkScanTest], S2 is the statemachine's FsmOrderPathScanTest).
/// Each scan asserts an EXACT committed set over the real sources and has positive controls: a fixture source with one
/// planted hit, scanned through the same entry point, must be reported. A scan without its control is not evidence.
///
/// - S3 lifetime effects: `end()`, `schedule(..)` and `scheduleAtFixedRate(..)` in leader main whose receiver is not
///   `SharedScheduler`. Head set: empty.
/// - S4a: no hook body (`onEntry`, `onEntered`, `onExit`, `onCasLost`) reaches a BARE dispatch: `dispatchSelf`,
///   `dispatchConfined`, or `dispatch` on anything but the episode handle (`fsm.dispatch(e)`). Head set: empty (computed
///   by lane A: the memo's [unverified] is now a measured empty set). L2 (#3846 A9): a hook's follow-up is its handle's
///   `dispatch`, bound to the entry's origin, so the handle's own `dispatch` is not a bare one; the `schedule` and
///   `onResult` lambdas are cuts, like `serialized`, because their event runs later as a task of its own.
/// - S4b: the handle-`dispatch` sites reachable from hook bodies (the hook follow-ups, `Fsm.followUp` before L2). Head
///   set: FIVE, not the memo's three (r3846p F1): the memo missed the `episode::dispatch` member references in
///   `AwaitingKvSync.onEntered` and `followUpKvLeader`.
class LeaderOrderPathScanTest {
    private static final Path LEADER_MAIN = Path.of("src/main/java/org/pragmatica/consensus/leader");
    private static final Path STATE = LEADER_MAIN.resolve("fsm/LeaderElectionState.java");

    private static final Map<String, Integer> HOOK_HANDLE_DISPATCHES = Map.of("LeaderElectionState.AwaitingKvSync.onEntered > dispatch", 1,
                                                                       "LeaderElectionState.Led.leftTheViewOnLocalEntry > dispatch", 1,
                                                                       "LeaderElectionState.QuorumWaiting.advanceOrPoll > dispatch", 1,
                                                                       "LeaderElectionState.QuorumWaiting.onEntered > dispatch", 1,
                                                                       "LeaderElectionState.followUpKvLeader > dispatch", 1);

    private static final String FIXTURE = """
        class S {
            void onEntry() { helper(); }
            void helper() { dispatchSelf(e); }
            void onEntered() { serialized(() -> dispatchSelf(e)); }
            void onExit() { episode.dispatch(e); }
            void onCasLost() { opt.onPresent(episode::dispatch); }
        }
        """;

    @Test
    void lifetimeEffects_noEndOrUnsharedScheduleInLeaderMain_isTheOneEndedLifetime() throws IOException {
        // the one `end()` is the class-load ENDED lifetime a missing identity is bound to (A8): ended once, never re-ended
        assertThat(SourceScans.lifetimeEffects(SourceScans.readDir(LEADER_MAIN)))
            .containsOnlyKeys("LeaderElectionContext.java:LeaderElectionContext.endedLifetime > end(lifetime)");
    }

    @Test
    void control_aHandleScheduleIsNotReported_butAScheduleOnAnyOtherReceiverIs() {
        var fixture = Map.of("Fix.java",
                             "class C { void f(Timer t) { episode.schedule(e, d); episode.scheduleAtFixedRate(e, d); nodeLifetime.schedule(e, d); t.schedule(a, 1); } }");

        assertThat(SourceScans.lifetimeEffects(fixture)).containsOnlyKeys("Fix.java:C.f > schedule(t)");
    }

    @Test
    void control_aPlantedScheduleOnAForeignTimerAndAPlantedEnd_areReportedButSharedSchedulerIsNot() {
        var fixture = Map.of("Fix.java", """
            class C {
                void f(Timer t) { t.schedule(a, 1); SharedScheduler.schedule(b, 2); x.end(); t.scheduleAtFixedRate(a, 1, 1); }
            }
            """);

        assertThat(SourceScans.lifetimeEffects(fixture)).containsOnlyKeys("Fix.java:C.f > schedule(t)",
                                                                           "Fix.java:C.f > end(x)",
                                                                           "Fix.java:C.f > scheduleAtFixedRate(t)");
    }

    @Test
    void hookDispatchers_noHookBodyReachesADispatch_isEmpty() throws IOException {
        assertThat(SourceScans.hookDispatchers(Files.readString(STATE))).isEmpty();
    }

    @Test
    void hookHandleDispatches_theSitesReachableFromHookBodies_equalTheCommittedFive() throws IOException {
        assertThat(SourceScans.hookHandleDispatches(Files.readString(STATE))).containsExactlyInAnyOrderEntriesOf(HOOK_HANDLE_DISPATCHES);
    }

    @Test
    void control_aHookCallingAHelperThatDispatches_isReported() {
        assertThat(SourceScans.hookDispatchers(FIXTURE)).contains("S.onEntry");
    }

    @Test
    void control_aHookWhoseSerializedLambdaDispatches_isNotReported() {
        assertThat(SourceScans.hookDispatchers(FIXTURE)).doesNotContain("S.onEntered");
    }

    @Test
    void control_aHookWhoseScheduleOrOnResultLambdaDispatches_isNotReported() {
        var cut = "class S { void onEntered() { episode.onResult(p, r -> dispatchSelf(e)); } void onExit() { episode.schedule(dispatchSelf(e), d); } }";
        var uncut = "class S { void onEntered() { episode.map(r -> dispatchSelf(e)); } }";

        assertThat(SourceScans.hookDispatchers(cut)).doesNotContain("S.onEntered", "S.onExit");
        assertThat(SourceScans.hookDispatchers(uncut)).contains("S.onEntered");
    }

    @Test
    void control_aHandleDispatchInAnOnExitAndInAnOnCasLostMemberReference_areReportedAsFollowUps_notAsBareDispatches() {
        assertThat(new TreeMap<>(SourceScans.hookHandleDispatches(FIXTURE))).containsOnlyKeys("S.onExit > dispatch", "S.onCasLost > dispatch");
        assertThat(SourceScans.hookDispatchers(FIXTURE)).doesNotContain("S.onExit", "S.onCasLost");
    }

    @Test
    void control_aBareFsmDispatchInAHook_isReported() {
        var fixture = "class S { void onExit() { fsm.dispatch(e); } void onCasLost() { helper(); } void helper() { fsm.dispatch(e); } }";

        assertThat(SourceScans.hookDispatchers(fixture)).contains("S.onExit", "S.onCasLost");
    }

    @Test
    void control_aPlantedHelperDispatchingFromAHookInTheRealStateSource_turnsS4aRed() throws IOException {
        var source = Files.readString(STATE);
        var planted = source.substring(0, source.lastIndexOf('}'))
                      + "\n    void onExit(Object e) { dispatchSelf(e); }\n}\n";

        assertThat(SourceScans.hookDispatchers(planted)).contains("LeaderElectionState.onExit");
    }

    @Test
    void control_aPlantedBareFsmDispatchFromAHookInTheRealStateSource_turnsS4aRed() throws IOException {
        var source = Files.readString(STATE);
        var planted = source.substring(0, source.lastIndexOf('}'))
                      + "\n    void onExit(Object e) { fsm.dispatch(e); }\n}\n";

        assertThat(SourceScans.hookDispatchers(planted)).contains("LeaderElectionState.onExit");
    }
}
