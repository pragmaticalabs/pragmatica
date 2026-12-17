/*
 *  Copyright (c) 2020-2025 Sergiy Yevtushenko.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 */
package org.pragmatica.consensus.leader.fsm;

import java.io.IOException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.TreeMap;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// #3846 scan S1, restated over the SINK (ruling R1): the one way to move the leader order that no compiler rule
/// guards, `dispatch` (`Fsm.dispatch`, and `EpisodeHandle.dispatch`, which reaches the FSM only through `dispatchConfined`),
/// found by NAME in every call and every member reference of leader main (`episode::dispatch` included, whatever the
/// receiver, so an alias is a hit too), keyed by the ENCLOSING METHOD, never by a line.
///
/// `SerialExecutor.execute` is not scanned (C-TRBb-1, T-RBb1-01 (c)): the executor is a private field of the context,
/// so a new `serial.execute` outside `LeaderElectionContext` does not compile. What the compiler does not see is a new
/// caller of the context's own methods (`executeInOrder`, `stopInOrder`, `submitInOrder`); nothing counts those.
///
/// `Fsm.followUp` and `EpisodeHandle.followUp` are deleted (#3846 L2): a hook's follow-up is `EpisodeHandle.dispatch`,
/// which queues as the running step's follow-up on the drainer and throws off it.
///
/// The scan over-reports on purpose (fails closed): a new method that reaches the sink is a new key, and a new key needs a
/// row of the memo's paths table before this set changes. The sink has its own control, planted through the same entry
/// point; the planted `rawDispatch` is the failure input of R1.
///
/// The calls out of the drainer into code this scan cannot read (the router, the react executor, and through them the
/// listeners) claim no property and are no longer listed (C-TRBb-1). The observer (`Fsm` line `observer.onTransition`)
/// is outside leader main: S2's scope; production's is `FsmObserver.noop()`.
class LeaderSinkScanTest {
    private static final Path LEADER_MAIN = Path.of("src/main/java/org/pragmatica/consensus/leader");
    private static final String CTX = "fsm/LeaderElectionContext.java";
    private static final String CTX_KEY = "LeaderElectionContext.java:LeaderElectionContext.";
    private static final String STATE_KEY = "LeaderElectionState.java:LeaderElectionState.";

    /// Head set at #3846 L2, less the four `serial.execute` rows (C-TRBb-1: the compiler enforces them). `dispatch`:
    /// `dispatchConfined` (the one `Fsm.dispatch`), `EpisodeHandle.enqueue` and the node lifetime's
    /// `dispatchTransportView` (both `EpisodeHandle.dispatch` shape), and the `LeaderElectionState` / `LeaderPreVote` rows,
    /// all `EpisodeHandle.dispatch`: the five hook sites that were `followUp` before L2 (`AwaitingKvSync.onEntered`,
    /// `Led.leftTheViewOnLocalEntry`, `QuorumWaiting.advanceOrPoll` and `.onEntered`, `followUpKvLeader`) and the
    /// electing and polling pulls. The grace, election-tick, staircase and proposal-result rows of the pre-L2 set are gone:
    /// their timers and results enter through `EpisodeHandle.schedule`/`onResult`, whose only sink is `enqueue`.
    private static final Map<String, Integer> SINK_SET = Map.ofEntries(Map.entry(CTX_KEY + "EpisodeHandle.enqueue > dispatch", 1),
                                                                       Map.entry(CTX_KEY + "dispatchConfined > dispatch", 1),
                                                                       Map.entry(CTX_KEY + "dispatchTransportView > dispatch", 1),
                                                                       Map.entry("LeaderPreVote.java:LeaderPreVote.verdict > dispatch", 1),
                                                                       Map.entry(STATE_KEY + "AwaitingKvSync.onEntered > dispatch", 1),
                                                                       Map.entry(STATE_KEY + "Led.leftTheViewOnLocalEntry > dispatch", 1),
                                                                       Map.entry(STATE_KEY + "QuorumWaiting.advanceOrPoll > dispatch", 1),
                                                                       Map.entry(STATE_KEY + "QuorumWaiting.onEntered > dispatch", 1),
                                                                       Map.entry(STATE_KEY + "adoptElectionCommitFromKv > dispatch", 1),
                                                                       Map.entry(STATE_KEY + "adoptLeaderFromKvIfPresent > dispatch", 1),
                                                                       Map.entry(STATE_KEY + "adoptOrPropose > dispatch", 1),
                                                                       Map.entry(STATE_KEY + "checkLeaderLease > dispatch", 1),
                                                                       Map.entry(STATE_KEY + "electLocallyOnTick > dispatch", 1),
                                                                       Map.entry(STATE_KEY + "followUpKvLeader > dispatch", 1),
                                                                       Map.entry(STATE_KEY + "holdLeaderToView > dispatch", 1),
                                                                       Map.entry(STATE_KEY + "pollConsensusAndKv > dispatch", 1));

    /// The in-leader wrappers that reach `Fsm.dispatch` (memo S1(b)); lanes C, St and F delete them one by one (A14 replaced `dispatchIfLive` by the handle's own call of `dispatchConfined`).
    private static final Map<String, Integer> WRAPPER_SET = Map.ofEntries(Map.entry(CTX_KEY + "shutdownInOrder > dispatchConfined", 1),
                                                                          Map.entry(CTX_KEY + "EpisodeHandle.dispatch > dispatchConfined", 1),
                                                                          Map.entry(CTX_KEY + "submitInOrder > dispatchConfined", 2));

    @Test
    void sinks_everyDispatchInLeaderMain_equalsTheCommittedSet() throws IOException {
        assertThat(sinks(SourceScans.readDir(LEADER_MAIN))).containsExactlyInAnyOrderEntriesOf(SINK_SET);
    }

    @Test
    void wrappers_everyCallerOfDispatchConfinedAndDispatchSelf_equalsTheCommittedSet() throws IOException {
        assertThat(wrappers(SourceScans.readDir(LEADER_MAIN))).containsExactlyInAnyOrderEntriesOf(WRAPPER_SET);
    }

    @Test
    void control_aPlantedDispatchOnTheFsm_isReported() throws IOException {
        var planted = planted("void rawDispatch(ClusterFsmEvent e) { fsm.dispatch(e); }");

        assertThat(sinks(planted)).containsEntry(CTX_KEY + "rawDispatch > dispatch", 1)
                                  .hasSize(SINK_SET.size() + 1);
    }

    @Test
    void control_aPlantedBareDispatchOnAHandle_isReported() throws IOException {
        var planted = planted("void bareDispatch(EpisodeHandle h, ClusterFsmEvent e) { h.dispatch(e); }");

        assertThat(sinks(planted)).containsEntry(CTX_KEY + "bareDispatch > dispatch", 1)
                                  .hasSize(SINK_SET.size() + 1);
    }

    @Test
    void control_aPlantedBareDispatchMemberReference_isReported() throws IOException {
        var planted = planted("void viaRef(java.util.Optional<ClusterFsmEvent> o, EpisodeHandle h) { o.ifPresent(h::dispatch); }");

        assertThat(sinks(planted)).containsEntry(CTX_KEY + "viaRef > dispatch", 1);
    }

    private static Map<String, Integer> sinks(Map<String, String> sources) {
        return only(SourceScans.sinkHits(sources), "dispatch");
    }

    private static Map<String, Integer> wrappers(Map<String, String> sources) {
        return only(SourceScans.sinkHits(sources), "dispatchConfined", "dispatchSelf");
    }

    private static Map<String, Integer> only(Map<String, Integer> hits, String... names) {
        var kept = new TreeMap<String, Integer>();

        hits.forEach((key, count) -> {
            for (var name : names) {
                if (key.endsWith(" > " + name)) {
                    kept.put(key, count);
                }
            }
        });
        return kept;
    }

    /// Leader main with one method added to the context class, in memory: the same entry point as the real run.
    private static Map<String, String> planted(String method) throws IOException {
        var sources = new HashMap<>(SourceScans.readDir(LEADER_MAIN));
        var ctx = sources.get(CTX);

        sources.put(CTX, ctx.substring(0, ctx.lastIndexOf('}')) + "\n    " + method + "\n}\n");
        return sources;
    }
}
