// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.wiring;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.function.ToLongFunction;

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.deployment.node.fsm.ActivationWriteFault;
import org.pragmatica.aether.deployment.node.machine.NodeFsm;
import org.pragmatica.aether.deployment.node.machine.NodeFsmEffect;
import org.pragmatica.aether.deployment.node.machine.NodeFsmInput;
import org.pragmatica.aether.deployment.node.machine.NodeFsmModel;
import org.pragmatica.aether.deployment.node.machine.RebuildSnapshot;
import org.pragmatica.aether.deployment.node.machine.TimerId;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.utility.warning.OperatorWarningCode;
import org.pragmatica.utility.warning.OperatorWarnings;


/// The interpreter of the node FSM (phase-3 design 2, 3, 4): it steps inputs from one mailbox on one consumer thread and dispatches the
/// effects in the order the FSM emitted them. It contains no spec rule; every decision is `NodeFsm.step`'s.
///
/// | Effect | Executor | Fed back |
/// |---|---|---|
/// | `SelfReady` | the `selfReady` callback | none |
/// | `Submit` | `Submitter`, one `apply` per Submit, under its submission id (#4333) | `WriteSettled(incarnation, artifact, correlation, outcome)` |
/// | `LocalOp` | `LocalOps` | `LocalOpSettled` |
/// | `Schedule` / `Cancel` | `FsmTimers` | `TimerFired` |
/// | `Route` / `Warn` / `WarnResolved` / `Log` / `Metric` | the observability sink (the `EffectTranslator`) | none |
///
/// **Entry (NI-1, NI-6).** [#requestEntry] enqueues a marker; when the consumer reaches it and the model is still Dormant it reads the
/// snapshot at a revision (`KvSnapshotter`) and steps `QuorumEstablished` (or `ReconcileActivation` for the level-heal driver). The
/// revision becomes the watermark below which KV-sourced inputs are dropped (the snapshot holds them). A replay-flagged input is dropped on a
/// core and stepped as a fact on a worker ([ReplayRule]).
///
/// **Stop (design 7).** [#drain] resolves once the consumer has handled everything queued before it, the `SUSPEND`s of a quorum loss among
/// it, and the local-op executor has run them; `close()` then cancels the timers and stops the consumer.
public final class NodeFsmInterpreter extends FsmRuntime<NodeFsmInput, TimerId, Unit> {
    private static final String FSM = "node";

    /// What the interpreter is built from.
    public record Parts(NodeFsm fsm,
                        Submitter submitter,
                        KvSnapshotter snapshotter,
                        Supplier<Set<Artifact>> loaded,
                        ToLongFunction<NodeId> tokenOf,
                        LocalOps localOps,
                        FsmTimers.TimerService clock,
                        Consumer<NodeFsmEffect> sink,
                        Runnable selfReady,
                        StepObserver observer) {}

    private final Parts parts;
    private volatile NodeFsmModel model = NodeFsmModel.nodeFsmModel();

    private NodeFsmInterpreter(Parts parts, long stopWaitMs, ReplayRule replayRule) {
        super("deploy-fsm-node", parts.clock(), stopWaitMs, replayRule);
        this.parts = parts;
    }

    public static NodeFsmInterpreter nodeFsmInterpreter(Parts parts) {
        return new NodeFsmInterpreter(parts, STOP_WAIT_MS, ReplayRule.CORE);
    }

    /// As above, with the wait a `close()` gives the consumer (design 7, 2b) set explicitly.
    public static NodeFsmInterpreter nodeFsmInterpreter(Parts parts, long stopWaitMs) {
        return new NodeFsmInterpreter(parts, stopWaitMs, ReplayRule.CORE);
    }

    /// As above, with the replay rule of the node's role (design D8): [ReplayRule#CORE] on a core, [ReplayRule#WORKER] on a worker.
    public static NodeFsmInterpreter nodeFsmInterpreter(Parts parts, long stopWaitMs, ReplayRule replayRule) {
        return new NodeFsmInterpreter(parts, stopWaitMs, replayRule);
    }

    /// The model after the last step: read-only, for observers (the tracer's sampler reads an instance's record from it).
    public NodeFsmModel model() {
        return model;
    }

    /// The incarnation of the model after the last step; a local op of another incarnation is stale.
    public long incarnation() {
        return model.incarnation();
    }

    // -- the consumer ------------------------------------------------------------------------------------------------
    @Override
    Unit step(NodeFsmInput input) {
        var started = System.nanoTime();
        var transition = parts.fsm().step(model, input);

        model = transition.model();
        dispatch(transition.effects());
        parts.observer().stepped(FSM, inputName(input), System.nanoTime() - started);

        return stepCommitted(model.active());
    }

    @Override
    Unit entry(boolean reconcile) {
        return model.active()
               ? count("EnterRequested", "skipped_active")
               : enter(reconcile);
    }

    private KvSnapshotter.Cut<RebuildSnapshot> snapshotCut() {
        return parts.snapshotter()
                    .nodeSnapshot(parts.fsm().config().self(),
                                  parts.tokenOf()::applyAsLong,
                                  parts.loaded().get());
    }

    private Unit enter(boolean reconcile) {
        var cut = snapshotCut();

        snapshotTakenAt(cut.revision());

        return step(reconcile
                    ? new NodeFsmInput.ReconcileActivation(cut.snapshot())
                    : new NodeFsmInput.QuorumEstablished(cut.snapshot()));
    }

    @Override
    Unit fired(TimerId id, Unit attachment) {
        return step(new NodeFsmInput.TimerFired(id));
    }

    @Override
    Unit count(String input, String result) {
        parts.sink()
             .accept(new NodeFsmEffect.Metric("aether_deployment_fsm_inputs_total",
                                              Map.of("fsm", FSM, "input", input, "result", result),
                                              1L));

        return Unit.unit();
    }

    @Override
    Unit closing() {
        parts.localOps().close();

        return Unit.unit();
    }

    /// Design 7 (2a): the marker was consumed, so the `SUSPEND`s of the quorum loss ahead of it have been queued; they must also have run.
    @Override
    Promise<Unit> drained() {
        return parts.localOps()
                    .idle();
    }

    /// #3886: the operator event of a failed item (a catalogued warning through the same sink as the FSM's own `Warn`s).
    @Override
    Unit stepFailed(String input, Cause cause) {
        parts.sink()
             .accept(new NodeFsmEffect.Warn(OperatorWarningCode.DEPLOYMENT_FSM_STEP_FAILED.code(),
                                            FSM,
                                            "the " + input
                                           + " input failed and was lost, the model is re-derived from the committed store: " + OperatorWarnings.recordedText(cause)));

        return Unit.unit();
    }

    /// #3886: the node FSM's re-derivation is a transition of its own, `Rederive`: a fresh snapshot of the committed store replaces the Active model
    /// in place (a new incarnation, chains and writes dropped, every own pair reconciled) with no quorum event, so no serving slice is suspended or
    /// unpublished and no quorum metric is counted (R1, invariant N). Dormant holds nothing latched, and its entry is the level-heal driver's: it
    /// re-derives nothing. Reports nothing either way (R4): the episode closes on a later successful step.
    @Override
    Unit rederive() {
        return model.active()
               ? rederivedSilently()
               : Unit.unit();
    }

    private Unit rederivedSilently() {
        var cut = snapshotCut();

        snapshotTakenAt(cut.revision());

        return step(new NodeFsmInput.Rederive(cut.snapshot()));
    }

    /// R4 (#3886): the episode closed, a step succeeded after the model was re-derived.
    @Override
    Unit episodeClosed() {
        parts.sink()
             .accept(new NodeFsmEffect.WarnResolved(OperatorWarningCode.DEPLOYMENT_FSM_STEP_RECOVERED.code(),
                                                    FSM,
                                                    "the model was re-derived from the committed store and a later step succeeded"));

        return Unit.unit();
    }

    // -- effects -----------------------------------------------------------------------------------------------------
    private void dispatch(List<NodeFsmEffect> effects) {
        var submits = new ArrayList<NodeFsmEffect.Submit>();

        effects.forEach(effect -> dispatch(effect, submits));
        submit(submits);
    }

    private void dispatch(NodeFsmEffect effect, List<NodeFsmEffect.Submit> submits) {
        switch (effect) {
            case NodeFsmEffect.SelfReady _ -> parts.selfReady().run();
            case NodeFsmEffect.Submit submit -> submits.add(submit);
            case NodeFsmEffect.LocalOp op -> parts.localOps().run(op, this::incarnation, this::deliver);
            case NodeFsmEffect.Schedule schedule -> timers().schedule(schedule.timer(), Unit.unit(), schedule.delayMs());
            case NodeFsmEffect.Cancel cancel -> timers().cancel(cancel.timer());
            case NodeFsmEffect.Route _, NodeFsmEffect.Warn _, NodeFsmEffect.WarnResolved _, NodeFsmEffect.Log _, NodeFsmEffect.Metric _ -> parts.sink().accept(effect);
        }
    }

    /// One `apply` per Submit, in the order the FSM emitted them, each under its own submission id (#4333): a retry repeats one Submit alone, and
    /// it is the same submission only if the first attempt left alone too. A Submit always carries its observed Put (R-3.4.9 (4)); an empty step never reaches the engine.
    /// Nothing leaves once a close was requested: an input queued ahead of the `Close` marker is still stepped, and its writes are dropped.
    private void submit(List<NodeFsmEffect.Submit> submits) {
        if (closeRequested()) {
            return;
        }

        submits.stream().filter(this::reachesConsensus).forEach(this::submitOne);
    }

    private void submitOne(NodeFsmEffect.Submit submit) {
        countSubmitted(submit);
        parts.submitter()
             .submitBatch(submit.submissionId(),
                          submit.commands())
             .onSuccess(outcome -> settle(submit, outcome));
    }

    /// A round is counted when it leaves for the engine, not when it settles: a clean deploy's row echo clears the write before its settlement is
    /// stepped, so the settlement-side `accepted` arm never sees most rounds (E-01, v-2204 F1). `kind` separates a probe resubmission from the attempt.
    private void countSubmitted(NodeFsmEffect.Submit submit) {
        parts.sink()
             .accept(new NodeFsmEffect.Metric("aether_deployment_fsm_submissions_total",
                                              Map.of("fsm",
                                                     "node",
                                                     "kind",
                                                     submit.probe() > 0
                                                     ? "observed_probe"
                                                     : "observed",
                                                     "outcome",
                                                     "submitted"),
                                              1L));
    }

    /// The tracer's fault (T, phase-3 design 13.1) is consulted at the one point where a Submit becomes an `apply`: inert unless a test arms it,
    /// and then it leaves the first ACTIVE submission of the target unanswered (never settled), as a lost write looks from the node.
    private boolean reachesConsensus(NodeFsmEffect.Submit submit) {
        return ! ActivationWriteFault.leavesUnansweredFsm2(parts.fsm().config().self(),
                                                           submit.artifact(),
                                                           submit.attempt(),
                                                           submit.probe(),
                                                           submit.commands());
    }

    private void settle(NodeFsmEffect.Submit submit, NodeFsmInput.WriteOutcome outcome) {
        deliver(new NodeFsmInput.WriteSettled(submit.incarnation(), submit.artifact(), submit.correlation(), outcome));
    }
}
