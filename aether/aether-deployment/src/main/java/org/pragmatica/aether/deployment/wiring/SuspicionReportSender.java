// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.wiring;

import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import org.pragmatica.aether.deployment.cluster.fsm2.Timing;
import org.pragmatica.aether.deployment.membership.committed.SuspicionReportMessage;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Unit;
import org.pragmatica.swim.QuorumReport;

import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;
import static org.pragmatica.lang.Unit.unit;


/// The voter half of the failure departures: every `Timing.suspicionReport` ms it hands a [SuspicionReportMessage] with the whole
/// set of cores this node holds failed to `transport`, which must also deliver it on this node: the leader evaluates its tally on
/// its own report. An empty set is sent too: it withdraws the one before it.
///
/// **Who is named.** A core that is dead here and not connected, and only while this node is *qualified*: its quorum-loss detector
/// was armed and reported [QuorumReport#HELD] at every sample for the last `Timing.suspicionHold` ms. There is one sample per
/// report, and no two of them are more than [Timing#suspicionExpiry] apart. An unqualified node names nobody.
/// - A verdict reached while this node was itself cut off is stale until its peers had time to refute it, so any other sample
///   restarts the hold, and so does the start of the process.
/// - A paused process samples nothing, so two held samples do not show that the quorum was held between them. A gap longer than
///   [Timing#suspicionExpiry], after which the leader has dropped this node's last report anyway, restarts the hold at the sample that
///   ends it. A shorter gap, such as one missed tick, does not.
/// - A detector that never armed answers `HELD` even below the threshold, so being armed is asked for separately.
/// - `OBSERVER` does not qualify: it is answered before the threshold is looked at, so it hides a lost quorum.
///
/// **`seq` across restarts.** The leader drops a report whose `seq` is not above the one it holds, also from an earlier process under
/// the same [NodeId]. `seq` therefore starts at the wall clock (ms) read when the sender is built and grows by one per report. An
/// interval lasts many milliseconds, so the clock runs ahead of `seq` and the next process starts above every `seq` of this one.
/// This rests on the wall clock: `[guess]` it is not set back, between two starts, by about as long as the earlier process ran. If it
/// is, the leader ignores this node's reports until its tenure ends or `seq` passes the held one; an ignored report departs nobody.
///
/// A lost send is absorbed forward (FER): the next interval sends the whole set again.
///
/// [#start()] arms the first report one interval out, and [#stop()] ends the cadence. A body that is already running when stop is
/// called sends at most once more and does not re-arm.
public final class SuspicionReportSender {
    private static final long NANOS_PER_MS = 1_000_000L;

    private final NodeId self;
    private final Facts facts;
    private final Consumer<SuspicionReportMessage> transport;
    private final FsmTimers.TimerService clock;
    private final long interval;
    private final long holdNs;
    private final long maxGapNs;
    private final AtomicLong seq;
    /// The current unbroken run of qualifying samples.
    private final AtomicReference<Option<HeldRun>> heldRun = new AtomicReference<>(none());
    private final AtomicBoolean stopped = new AtomicBoolean();
    private final AtomicReference<Option<Runnable>> armed = new AtomicReference<>(none());

    /// What the sender reads about its own node, each asked anew at every report: whether the quorum-loss detector ever armed, its
    /// current report, the cores that are dead here, the connected peers, and the monotonic clock (ns).
    public record Facts(BooleanSupplier detectorArmed,
                        Supplier<QuorumReport> quorumReport,
                        Supplier<Set<NodeId>> deadCores,
                        Supplier<Set<NodeId>> connectedPeers,
                        LongSupplier monoNs) {
        public static Facts facts(BooleanSupplier detectorArmed,
                                  Supplier<QuorumReport> quorumReport,
                                  Supplier<Set<NodeId>> deadCores,
                                  Supplier<Set<NodeId>> connectedPeers,
                                  LongSupplier monoNs) {
            return new Facts(detectorArmed, quorumReport, deadCores, connectedPeers, monoNs);
        }

        private boolean holdsQuorum() {
            return detectorArmed.getAsBoolean() && quorumReport.get() == QuorumReport.HELD;
        }

        /// The dead set is read first, so a core that reconnects in between is left out.
        private Set<NodeId> unreachable() {
            var dead = deadCores.get();
            var connected = connectedPeers.get();

            return dead.stream()
                       .filter(node -> !connected.contains(node))
                       .collect(Collectors.toUnmodifiableSet());
        }
    }

    /// The monotonic times (ns) of the first and the last sample of an unbroken run of qualifying ones.
    private record HeldRun(long firstNs, long lastNs) {
        private static HeldRun heldRun(long firstNs, long lastNs) {
            return new HeldRun(firstNs, lastNs);
        }

        private long spanNs() {
            return lastNs - firstNs;
        }
    }

    private SuspicionReportSender(NodeId self,
                                  Facts facts,
                                  Consumer<SuspicionReportMessage> transport,
                                  FsmTimers.TimerService clock,
                                  Timing timing,
                                  LongSupplier wallClockMs) {
        this.self = self;
        this.facts = facts;
        this.transport = transport;
        this.clock = clock;
        this.interval = timing.suspicionReport();
        this.holdNs = timing.suspicionHold() * NANOS_PER_MS;
        this.maxGapNs = timing.suspicionExpiry() * NANOS_PER_MS;
        this.seq = new AtomicLong(wallClockMs.getAsLong());
    }

    /// `wallClockMs` is read once, here, for the first `seq`.
    public static SuspicionReportSender suspicionReportSender(NodeId self,
                                                              Facts facts,
                                                              Consumer<SuspicionReportMessage> transport,
                                                              FsmTimers.TimerService clock,
                                                              Timing timing,
                                                              LongSupplier wallClockMs) {
        return new SuspicionReportSender(self, facts, transport, clock, timing, wallClockMs);
    }

    /// Starts the cadence: the first report is one interval out.
    @Contract
    public void start() {
        rearm();
    }

    /// Ends the cadence. Idempotent.
    @Contract
    public void stop() {
        stopped.set(true);
        armed.get().onPresent(Runnable::run);
    }

    /// Takes one sample and sends one report.
    private Unit sendReport() {
        transport.accept(SuspicionReportMessage.suspicionReportMessage(self, seq.incrementAndGet(), suspected()));

        return unit();
    }

    private Set<NodeId> suspected() {
        return isQualified(facts.monoNs().getAsLong())
               ? facts.unreachable()
               : Set.of();
    }

    private boolean isQualified(long nowNs) {
        var run = facts.holdsQuorum()
                  ? some(runWithSampleAt(nowNs))
                  : Option.<HeldRun> none();

        heldRun.set(run);

        return run.filter(held -> held.spanNs() >= holdNs)
                  .isPresent();
    }

    /// The current run continued by a qualifying sample at `nowNs`, or a new run when there is none or the gap broke it.
    private HeldRun runWithSampleAt(long nowNs) {
        var firstNs = heldRun.get().filter(held -> nowNs - held.lastNs() <= maxGapNs).map(HeldRun::firstNs).or(nowNs);

        return HeldRun.heldRun(firstNs, nowNs);
    }

    @Contract
    private void tick() {
        if (!stopped.get()) {
            sendReport();
            rearm();
        }
    }

    @Contract
    private void rearm() {
        if (!stopped.get()) {
            armed.set(some(clock.schedule(this::tick, interval)));
        }
    }
}
