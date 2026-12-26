// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster.fsm2;

import java.util.Comparator;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.LongSupplier;

import org.pragmatica.aether.deployment.cluster.fsm2.ClusterInput.Activate;
import org.pragmatica.aether.deployment.cluster.fsm2.ClusterInput.CoreAnswered;
import org.pragmatica.aether.deployment.cluster.fsm2.ClusterInput.Deactivate;
import org.pragmatica.aether.deployment.cluster.fsm2.ClusterInput.Rebuild;
import org.pragmatica.aether.deployment.cluster.fsm2.ClusterInput.SuspicionReported;
import org.pragmatica.aether.deployment.cluster.fsm2.ClusterInput.Timer;
import org.pragmatica.aether.deployment.cluster.fsm2.ClusterInput.WriteSettled;
import org.pragmatica.aether.deployment.cluster.fsm2.ClusterState.Active;
import org.pragmatica.aether.deployment.cluster.fsm2.ClusterState.Dormant;
import org.pragmatica.aether.deployment.cluster.fsm2.ClusterState.Held;
import org.pragmatica.aether.deployment.cluster.fsm2.ClusterState.Rebuilding;


/// The cluster (leader-side) deployment state machine as a pure transition function (spec 3.1, 3.2, 3.3):
/// `step(state, input) -> (state', effects)`.
///
/// **Purity.** `step` performs no I/O and holds no mutable state. Its only reads beyond its arguments are the two
/// injected clocks (R-3.1.4: wall `nowMs` for committed timestamps, monotonic `monoNs` for leader-local intervals),
/// read **once** at the start of each step, and the injected `jitter` of [Settings]. The result is the next state and
/// the effects as data (R-3.1.2): the interpreter performs them and feeds the completions back as inputs. The model
/// passed in is never modified (see [ClusterModel]).
///
/// **Execution model** (R-3.1.1): one mailbox, one consumer. The FSM drops stale inputs by incarnation (R-3.1.3),
/// coalesces its own `Reconcile` (R-3.1.5), and treats `Rebuild` as the first item after `Activate` (R-3.1.6): inputs
/// that arrive in between are held and replayed in order.
public final class ClusterFsm {
    /// An input with no revision of the store: a fact of the world (membership, a timer), or a step taken where no revision is known.
    public static final long NO_REVISION = -1L;

    private final Settings settings;
    private final LongSupplier wallMs;
    private final LongSupplier monoNs;

    private ClusterFsm(Settings settings, LongSupplier wallMs, LongSupplier monoNs) {
        this.settings = settings;
        this.wallMs = wallMs;
        this.monoNs = monoNs;
    }

    public static ClusterFsm clusterFsm(Settings settings, LongSupplier wallMs, LongSupplier monoNs) {
        return new ClusterFsm(settings, wallMs, monoNs);
    }

    public Settings settings() {
        return settings;
    }

    /// The result of one step.
    public record Stepped(ClusterState state, List<ClusterEffect> effects) {
        public Stepped {
            effects = List.copyOf(effects);
        }
    }

    public Stepped step(ClusterState state, ClusterInput input) {
        return step(state, input, NO_REVISION);
    }

    /// One step of an input read at `revision` of the store: a KV input at its notification's revision, a `Rebuild` at its snapshot's. The FSM
    /// stays pure; the revision is what lets a replay of held inputs be judged against the snapshot that follows them (invariant S, #3886).
    public Stepped step(ClusterState state, ClusterInput input, long revision) {
        var ctx = new Ctx(settings, wallMs.getAsLong(), monoNs.getAsLong());
        var next = switch (state) {
            case Dormant dormant -> whileDormant(dormant, input, ctx);
            case Rebuilding rebuilding -> whileRebuilding(rebuilding, input, revision, ctx);
            case Active active -> whileActive(active, input, ctx);
        };

        return new Stepped(next, ctx.effects());
    }

    // -- Dormant (3.2) ---------------------------------------------------------------------------------------------
    private ClusterState whileDormant(Dormant dormant, ClusterInput input, Ctx ctx) {
        if (input instanceof Activate) {
            var incarnation = dormant.lastIncarnation() + 1;

            counted(ctx, input, "applied");
            ctx.emit(new ClusterEffect.RequestRebuild(incarnation));

            return new Rebuilding(incarnation, List.of());
        }

        counted(ctx, input, "dropped_dormant");

        return dormant;
    }

    // -- Rebuilding: Rebuild is the first mailbox item (R-3.1.6, NT-01) ----------------------------------------------
    private ClusterState whileRebuilding(Rebuilding rebuilding, ClusterInput input, long revision, Ctx ctx) {
        return switch (input) {
            case Rebuild rebuild -> rebuilt(rebuilding, rebuild, revision, ctx);
            case Deactivate _ -> {
                counted(ctx, input, "applied");
                yield new Dormant(rebuilding.incarnation());
            }
            case Activate _ -> {
                counted(ctx, input, "ignored");
                yield rebuilding;
            }
            // A suspicion report is not held: replayed after `Rebuild` it would count from the replay, not from its arrival. The next
            // interval brings a fresh one.
            case Timer _, WriteSettled _, SuspicionReported _, CoreAnswered _ -> {
                counted(ctx, input, "dropped_stale");
                yield rebuilding;
            }
            default -> {
                counted(ctx, input, "held");
                yield hold(rebuilding, input, revision);
            }
        };
    }

    private static Rebuilding hold(Rebuilding rebuilding, ClusterInput input, long revision) {
        var held = new ArrayList<>(rebuilding.held());

        held.add(new Held(input, revision));

        return new Rebuilding(rebuilding.incarnation(), held);
    }

    /// C1: build the indexes from the snapshot, apply the removals C17r synthesises from the DEAD set, then replay what arrived
    /// while rebuilding, in order, and only what is newer than the snapshot read at `revision`: a held input the snapshot already contains is not
    /// applied over it (R5, invariant S, #3886: after a recovery the model is the snapshot plus the inputs newer than THAT snapshot). The
    /// activated leader then sends the DrainCommands the committed records project (lane L6b, C-L6B-1: a predecessor may have committed
    /// them and crashed before it sent).
    private ClusterState rebuilt(Rebuilding rebuilding, Rebuild rebuild, long revision, Ctx ctx) {
        counted(ctx, rebuild, "applied");
        var model = withDeadRemoved(freshlyBuilt(Lifecycle.rebuild(ctx, rebuilding.incarnation(), rebuild.snapshot()),
                                                 ctx),
                                    rebuild,
                                    ctx);

        for (var held : rebuilding.held()) {
            model = replayed(model, held, revision, ctx);
        }

        return new Active(DrainCommands.send(model, ctx));
    }

    private ClusterModel replayed(ClusterModel model, Held held, long snapshotRevision, Ctx ctx) {
        if (held.newerThan(snapshotRevision)) {
            return apply(model, held.input(), ctx);
        }

        counted(ctx, held.input(), "dropped_in_snapshot");

        return model;
    }

    // -- Active ----------------------------------------------------------------------------------------------------
    private ClusterState whileActive(Active active, ClusterInput input, Ctx ctx) {
        var model = active.model();

        return switch (input) {
            case Deactivate _ -> {
                counted(ctx, input, "applied");
                yield deactivated(model, ctx);
            }
            case Activate _ -> {
                counted(ctx, input, "ignored");
                yield active;
            }
            case Timer timer when timer.incarnation() != model.incarnation() -> {
                counted(ctx, input, "dropped_stale");
                yield active;
            }
            case WriteSettled settled when settled.incarnation() != model.incarnation() -> {
                counted(ctx, input, "dropped_stale");
                yield active;
            }
            case CoreAnswered answered when answered.incarnation() != model.incarnation() -> {
                counted(ctx, input, "dropped_stale");
                yield active;
            }
            case Rebuild rebuild -> {
                counted(ctx, input, "applied");
                yield new Active(rebuiltAgain(model, rebuild, ctx));
            }
            default -> {
                counted(ctx, input, "applied");
                yield new Active(apply(model, input, ctx));
            }
        };
    }

    /// `Deactivate`: cancel the incarnation's timers and discard the model (3.2, NT-02).
    ///
    /// ```tla Fsm2Leader:Deactivate
    /// \* CI-1 Deactivate after consensus elected another node: ClusterFsm.java:198.
    /// Deactivate(n) ==
    ///   /\ fsm[n] = "Active" /\ elected # n
    ///   /\ Discard(n)
    ///   /\ UNCHANGED <<notes, ovars, trans, ncommit, kvW, term, kvLeader, elected, lkPend, kv, kvDesired, target, observed, cond, shown, inc, view, net,
    ///                  settles, condBudget, faultBudget>>
    /// ```
    private static ClusterState deactivated(ClusterModel model, Ctx ctx) {
        cancelTimers(model, ctx);

        return new Dormant(model.incarnation());
    }

    /// A `Rebuild` while Active starts a fresh incarnation: the old model's timers are cancelled and a tick that already fired is
    /// dropped by the incarnation check, so one tick chain runs. The correlation sequence and the generation counter continue
    /// (R-1.6.1: monotone), so a generation allocated but not yet committed is never issued again. The C17r removals follow, as
    /// after any `Rebuild`, and then the DrainCommands the committed records project (lane L6b).
    private ClusterModel rebuiltAgain(ClusterModel model, Rebuild rebuild, Ctx ctx) {
        cancelTimers(model, ctx);
        var fresh = freshlyBuilt(Lifecycle.rebuild(ctx, model.incarnation() + 1, rebuild.snapshot()),
                                 ctx);

        fresh.txSeq = model.txSeq;
        fresh.genCounter = Math.max(fresh.genCounter, model.genCounter);

        return DrainCommands.send(withDeadRemoved(fresh, rebuild, ctx), ctx);
    }

    /// C17r (#2937): the removal inputs synthesised from the snapshot's DEAD set, each applied as an ordinary input.
    private ClusterModel withDeadRemoved(ClusterModel model, Rebuild rebuild, Ctx ctx) {
        var next = model;

        for (var removal : Lifecycle.removalsAtRebuild(model, rebuild.snapshot())) {
            next = apply(next, removal, ctx);
        }

        return next;
    }

    private static ClusterModel cancelTimers(ClusterModel model, Ctx ctx) {
        model.timers.toList()
                    .stream()
                    .sorted(Comparator.comparing(TimerId::subject).thenComparing(timer -> timer.kind()
                                                                                               .name()))
                    .forEach(timer -> ctx.emit(new ClusterEffect.Cancel(timer)));

        return model;
    }

    /// One input against a copy of the model, then the end-of-step bookkeeping: a flush is queued if the handlers left
    /// intents (R-5.7.4). A dirty open set with nothing to write is clean again (#3274, `Warnings.clean`).
    private ClusterModel apply(ClusterModel model, ClusterInput input, Ctx ctx) {
        var next = Outbox.requestFlush(Warnings.clean(Handlers.handle(model.copy(), ctx, input),
                                                      ctx),
                                       ctx);

        return reportScans(next, ctx, next.scans.count());
    }

    /// The map iterations a step took leave the FSM as data (NT-78: an ordinary input reports none).
    private static ClusterModel freshlyBuilt(ClusterModel model, Ctx ctx) {
        return reportScans(model, ctx, model.scans.count());
    }

    private static ClusterModel reportScans(ClusterModel model, Ctx ctx, long scans) {
        if (scans > 0) {
            ctx.metric("aether_deployment_fsm_scans_total", scans, Map.of("fsm", "cluster"));
        }

        return model;
    }

    private static Ctx counted(Ctx ctx, ClusterInput input, String result) {
        ctx.metric("aether_deployment_fsm_inputs_total",
                   Map.of("fsm",
                          "cluster",
                          "input",
                          input.getClass().getSimpleName(),
                          "result",
                          result));

        return ctx;
    }
}
