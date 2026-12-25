// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.metrics.invocation;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.ReentrantLock;

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.slice.MethodName;
import org.pragmatica.aether.worker.metrics.ArrivalCounts;
import org.pragmatica.aether.worker.metrics.PerMethodMetrics;
import org.pragmatica.aether.worker.metrics.PerSliceMetrics;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;

import static org.pragmatica.lang.Option.option;
import static org.pragmatica.lang.Result.unitResult;


public final class InvocationMetricsCollector {
    public static final int MAX_SLOW_INVOCATIONS_PER_METHOD = 10;

    private final ThresholdStrategy thresholdStrategy;

    private final Map<Artifact, Map<MethodName, MethodMetricsWithSlowCalls>> metricsMap = new ConcurrentHashMap<>();

    /// #1573: cumulative per-(artifact, method) execution outcomes, counted at the slice bridge for every
    /// execution on this node (local and remote callers alike). Shipped on the cluster-sync pong so the
    /// leader's all-instances-failed detector can take per-window deltas. Never reset: a restart starts a
    /// new producer incarnation, which the detector treats as a fresh baseline.
    private final Map<Artifact, Map<String, ExecutionCounters>> executions = new ConcurrentHashMap<>();
    /// Rc6 f3a: cumulative offered-load counts per (artifact, method), counted at the two ingresses BEFORE any
    /// admission or throttle check: the HTTP route entry (EXTERNAL) and the slice invocation entry (INTERNAL).
    /// Never reset; the capacity writer takes per-minute deltas.
    private final Map<Artifact, Map<String, ArrivalTally>> arrivals = new ConcurrentHashMap<>();
    private final AtomicLong totalSerializationNs = new AtomicLong();
    private final AtomicLong serializationCount = new AtomicLong();

    private InvocationMetricsCollector(ThresholdStrategy thresholdStrategy) {
        this.thresholdStrategy = thresholdStrategy;
    }

    public static InvocationMetricsCollector invocationMetricsCollector(ThresholdStrategy thresholdStrategy) {
        return new InvocationMetricsCollector(thresholdStrategy);
    }

    public static InvocationMetricsCollector invocationMetricsCollector() {
        return new InvocationMetricsCollector(ThresholdStrategy.adaptive(10, 1000));
    }

    public Result<Unit> record(Artifact artifact,
                               MethodName method,
                               long durationNs,
                               boolean success,
                               int requestBytes,
                               int responseBytes,
                               Option<String> errorType) {
        var methodMetrics = getOrCreateMetrics(artifact, method);

        methodMetrics.metrics.record(durationNs, success);
        thresholdStrategy.observe(method, durationNs);
        captureIfSlow(methodMetrics, method, durationNs, success, requestBytes, responseBytes, errorType);

        return unitResult();
    }

    public Result<Unit> recordSuccess(Artifact artifact,
                                      MethodName method,
                                      long durationNs,
                                      int requestBytes,
                                      int responseBytes) {
        return record(artifact, method, durationNs, true, requestBytes, responseBytes, Option.empty());
    }

    /// #1573: one slice execution on this node finished with `outcome`. Failures the slice method
    /// returned itself and execution timeouts are not recorded at all — neither counts either way.
    public Result<Unit> recordExecution(Artifact artifact, String method, ExecutionOutcome outcome) {
        executions.computeIfAbsent(artifact,
                                   _ -> new ConcurrentHashMap<>())
                  .computeIfAbsent(method,
                                   _ -> new ExecutionCounters())
                  .record(outcome);

        return unitResult();
    }

    /// #1573: cumulative execution outcomes per (artifact, method) since this collector was created.
    public List<ExecutionCounts> executionCounts() {
        return executions.entrySet()
                         .stream()
                         .flatMap(artifactEntry -> artifactEntry.getValue()
                                                                .entrySet()
                                                                .stream()
                                                                .map(methodEntry -> methodEntry.getValue()
                                                                                               .counts(artifactEntry.getKey(),
                                                                                                       methodEntry.getKey())))
                         .toList();
    }

    /// One call OFFERED to `method`, counted before any admission or throttle check.
    public Result<Unit> recordArrival(Artifact artifact, String method, Origin origin) {
        tally(artifact, method).arrival(origin);

        return unitResult();
    }

    /// How an arrival ended: refused, or admitted and then finished. Exactly one per arrival.
    public Result<Unit> recordSettled(Artifact artifact, String method, Origin origin, Settlement settlement) {
        tally(artifact, method).settle(origin, settlement);

        return unitResult();
    }

    /// Cumulative arrival counts of one (artifact, method) for one origin since this collector was created.
    public ArrivalCounts arrivalCounts(Artifact artifact, String method, Origin origin) {
        return Option.option(arrivals.get(artifact))
                     .flatMap(methods -> Option.option(methods.get(method)))
                     .map(tally -> tally.counts(origin))
                     .or(ArrivalCounts.ZERO);
    }

    private ArrivalTally tally(Artifact artifact, String method) {
        return arrivals.computeIfAbsent(artifact,
                                        _ -> new ConcurrentHashMap<>())
                       .computeIfAbsent(method,
                                        _ -> new ArrivalTally());
    }

    public Result<Unit> recordStart(Artifact artifact, MethodName method) {
        getOrCreateMetrics(artifact, method).metrics.recordStart();

        return unitResult();
    }

    public Result<Unit> recordComplete(Artifact artifact, MethodName method) {
        getOrCreateMetrics(artifact, method).metrics.recordComplete();

        return unitResult();
    }

    public Result<Unit> recordSerialization(long durationNs) {
        totalSerializationNs.addAndGet(durationNs);
        serializationCount.incrementAndGet();

        return unitResult();
    }

    public long averageSerializationNs() {
        long count = serializationCount.get();

        return count > 0
               ? totalSerializationNs.get() / count
               : 0;
    }

    public long totalActiveInvocations() {
        return metricsMap.values()
                         .stream()
                         .flatMap(methods -> methods.values()
                                                    .stream())
                         .mapToLong(m -> m.metrics.activeInvocations())
                         .sum();
    }

    /// Per-slice scaling feed (#423). Groups the live per-(artifact, method) gauges into one
    /// [PerSliceMetrics] per artifact carrying the artifact-level aggregate (summed calls and
    /// active invocations, worst-method p95 and error rate) plus the per-method breakdown the
    /// decision path uses to let the worst-sustained method drive the artifact.
    public List<PerSliceMetrics> collectPerSliceMetrics() {
        var artifacts = new java.util.LinkedHashSet<Artifact>(metricsMap.keySet());

        artifacts.addAll(arrivals.keySet());

        return artifacts.stream()
                        .map(this::buildPerSliceMetrics)
                        .toList();
    }

    private PerSliceMetrics buildPerSliceMetrics(Artifact artifact) {
        var gauges = Option.option(metricsMap.get(artifact))
                           .map(Map::values)
                           .or(List.<MethodMetricsWithSlowCalls> of());
        var tallies = Option.option(arrivals.get(artifact)).or(Map.<String, ArrivalTally> of());
        var gaugeMethods = gauges.stream()
                                 .map(collector -> buildPerMethodMetrics(collector,
                                                                         Option.option(tallies.get(collector.metrics.methodName()
                                                                                                                    .name()))))
                                 .toList();
        var tallyOnly = tallies.entrySet()
                               .stream()
                               .filter(entry -> gauges.stream()
                                                      .noneMatch(g -> g.metrics.methodName()
                                                                               .name()
                                                                               .equals(entry.getKey())))
                               .map(entry -> arrivalOnlyMethod(entry.getKey(),
                                                               entry.getValue()))
                               .toList();
        var methods = java.util.stream.Stream.concat(gaugeMethods.stream(), tallyOnly.stream()).toList();

        return summarize(artifact, methods);
    }

    private static PerMethodMetrics arrivalOnlyMethod(String method, ArrivalTally tally) {
        return PerMethodMetrics.perMethodMetrics(method,
                                                 0,
                                                 0.0,
                                                 0.0,
                                                 0,
                                                 tally.counts(Origin.EXTERNAL),
                                                 tally.counts(Origin.INTERNAL));
    }

    private static PerSliceMetrics summarize(Artifact artifact, List<PerMethodMetrics> methods) {
        var activeInvocations = methods.stream().mapToLong(PerMethodMetrics::activeInvocations).sum();
        var totalCalls = methods.stream().mapToLong(PerMethodMetrics::totalCalls).sum();
        var worstP95 = methods.stream().mapToDouble(PerMethodMetrics::p95LatencyMs).max().orElse(0.0);
        var worstErrorRate = methods.stream().mapToDouble(PerMethodMetrics::errorRate).max().orElse(0.0);
        var external = methods.stream().map(PerMethodMetrics::external).reduce(ArrivalCounts.ZERO, ArrivalCounts::plus);
        var internal = methods.stream().map(PerMethodMetrics::internal).reduce(ArrivalCounts.ZERO, ArrivalCounts::plus);

        return PerSliceMetrics.perSliceMetrics(artifact,
                                               activeInvocations,
                                               worstP95,
                                               worstErrorRate,
                                               totalCalls,
                                               methods,
                                               external,
                                               internal);
    }

    private static PerMethodMetrics buildPerMethodMetrics(MethodMetricsWithSlowCalls collector,
                                                          Option<ArrivalTally> tally) {
        var snapshot = collector.metrics.snapshot();
        var p95Ms = snapshot.estimatePercentileNs(95) / 1_000_000.0;
        var errorRate = 1.0 - snapshot.successRate();

        return PerMethodMetrics.perMethodMetrics(collector.metrics.methodName().name(),
                                                 collector.metrics.activeInvocations(),
                                                 p95Ms,
                                                 errorRate,
                                                 snapshot.count(),
                                                 tally.map(t -> t.counts(Origin.EXTERNAL)).or(ArrivalCounts.ZERO),
                                                 tally.map(t -> t.counts(Origin.INTERNAL)).or(ArrivalCounts.ZERO));
    }

    public Result<Unit> recordFailure(Artifact artifact,
                                      MethodName method,
                                      long durationNs,
                                      int requestBytes,
                                      String errorType) {
        return record(artifact, method, durationNs, false, requestBytes, 0, option(errorType));
    }

    public List<MethodSnapshot> snapshotAndReset() {
        var result = new ArrayList<MethodSnapshot>();

        metricsMap.forEach((artifact, methods) -> methods.forEach((method, collector) -> result.add(buildSnapshot(artifact,
                                                                                                                  collector,
                                                                                                                  true))));

        return result;
    }

    public List<MethodSnapshot> snapshot() {
        var result = new ArrayList<MethodSnapshot>();

        metricsMap.forEach((artifact, methods) -> methods.forEach((method, collector) -> result.add(buildSnapshot(artifact,
                                                                                                                  collector,
                                                                                                                  false))));

        return result;
    }

    public long thresholdNsFor(MethodName method) {
        return thresholdStrategy.thresholdNs(method);
    }

    public ThresholdStrategy thresholdStrategy() {
        return thresholdStrategy;
    }

    public Result<Unit> setThresholdStrategy(ThresholdStrategy strategy) {
        return MetricsError.StrategyChangeNotSupported.INSTANCE.result();
    }

    private void captureIfSlow(MethodMetricsWithSlowCalls methodMetrics,
                               MethodName method,
                               long durationNs,
                               boolean success,
                               int requestBytes,
                               int responseBytes,
                               Option<String> errorType) {
        if (!thresholdStrategy.isSlow(method, durationNs)) {
            return;
        }

        var slow = success
                   ? SlowInvocation.slowInvocation(method, System.nanoTime(), durationNs, requestBytes, responseBytes)
                   : SlowInvocation.slowInvocation(method,
                                                   System.nanoTime(),
                                                   durationNs,
                                                   requestBytes,
                                                   errorType.or("Unknown"));

        methodMetrics.addSlowInvocation(slow);
    }

    private MethodSnapshot buildSnapshot(Artifact artifact, MethodMetricsWithSlowCalls collector, boolean reset) {
        var metricsSnapshot = reset
                              ? collector.metrics.snapshotAndReset()
                              : collector.metrics.snapshot();
        var slowCalls = reset
                        ? collector.drainSlowInvocations()
                        : collector.copySlowInvocations();
        var threshold = thresholdStrategy.thresholdNs(collector.metrics.methodName());

        return new MethodSnapshot(artifact, metricsSnapshot, slowCalls, threshold);
    }

    private MethodMetricsWithSlowCalls getOrCreateMetrics(Artifact artifact, MethodName method) {
        return metricsMap.computeIfAbsent(artifact,
                                          _ -> new ConcurrentHashMap<>())
                         .computeIfAbsent(method, MethodMetricsWithSlowCalls::new);
    }

    private static final class MethodMetricsWithSlowCalls {
        final MethodMetrics metrics;
        final SlowInvocation[] slowBuffer = new SlowInvocation[MAX_SLOW_INVOCATIONS_PER_METHOD];
        final ReentrantLock lock = new ReentrantLock();
        int writeIndex = 0;
        int count = 0;

        MethodMetricsWithSlowCalls(MethodName methodName) {
            this.metrics = new MethodMetrics(methodName);
        }

        @Contract
        void addSlowInvocation(SlowInvocation slow) {
            lock.lock();
            try {
                slowBuffer[writeIndex % MAX_SLOW_INVOCATIONS_PER_METHOD] = slow;
                writeIndex++;
                if (count < MAX_SLOW_INVOCATIONS_PER_METHOD) {
                    count++;
                }
            } finally {
                lock.unlock();
            }
        }

        List<SlowInvocation> drainSlowInvocations() {
            lock.lock();
            try {
                var result = copySlowInvocationsUnlocked();

                writeIndex = 0;
                count = 0;
                for (int i = 0; i < MAX_SLOW_INVOCATIONS_PER_METHOD; i++) {
                    slowBuffer[i] = null;
                }

                return result;
            } finally {
                lock.unlock();
            }
        }

        List<SlowInvocation> copySlowInvocations() {
            lock.lock();
            try {
                return copySlowInvocationsUnlocked();
            } finally {
                lock.unlock();
            }
        }

        private List<SlowInvocation> copySlowInvocationsUnlocked() {
            var result = new ArrayList<SlowInvocation>(count);
            var currentCount = Math.min(count, MAX_SLOW_INVOCATIONS_PER_METHOD);
            var startIdx = writeIndex >= MAX_SLOW_INVOCATIONS_PER_METHOD
                           ? writeIndex % MAX_SLOW_INVOCATIONS_PER_METHOD
                           : 0;

            for (int i = 0; i < currentCount; i++) {
                var idx = (startIdx + i) % MAX_SLOW_INVOCATIONS_PER_METHOD;
                var slow = slowBuffer[idx];

                if (slow != null) {
                    result.add(slow);
                }
            }

            return result;
        }
    }

    public record MethodSnapshot(Artifact artifact,
                                 MethodMetrics.Snapshot metrics,
                                 List<SlowInvocation> slowInvocations,
                                 long currentThresholdNs) {
        public MethodName methodName() {
            return metrics.methodName();
        }

        public double currentThresholdMs() {
            return currentThresholdNs / 1_000_000.0;
        }
    }

    /// #1573: how one slice execution ended, as far as the all-instances-failed detector is concerned.
    /// One classification for every ingress; the bridge (`AdmittedSliceBridge`: inter-slice, topic,
    /// scheduled) and the HTTP route recorder (`HttpRoutePublisher.RouteOutcomeRecorder`) both apply it.
    ///
    /// | Execution ends with | Counted as |
    /// |---|---|
    /// | a value (HTTP: any value but a returned `Result.Failure`) | [#SUCCESS] |
    /// | the method threw — user code breaking the JBCT contract (`SliceDefect.MethodThrew`) | [#DEFECT] |
    /// | bridge only: request decode / response encode failed (`SliceDefect.CodecFailed`) | [#DEFECT] |
    /// | bridge only: the method does not exist in this build (`SliceDefect.MethodNotFound`) | [#DEFECT] |
    /// | a Cause the method RETURNED — a business outcome — whatever status it maps to (4xx or 5xx) | not counted (neutral) |
    /// | HTTP: a request the router rejects before the slice (bad path/query/body → 4xx, no route → 404) | not counted |
    /// | DRAINING refusal, reply timeout, execution timeout | not counted |
    ///
    /// The classification is bridge defects (typed `SliceDefect`) versus returned Causes. A returned Cause is
    /// not a defect because a downstream outage surfaces exactly that way, and counting it would roll a
    /// healthy version back during someone else's incident; it is not a success either, or it could veto a
    /// rollback. The consequence is a stated limit: a version that fails only through returned Causes is
    /// never auto-rolled back.
    /// An HTTP request body that fails to decode is the client's input, unlike a bridge request, which
    /// another build produced.
    public enum ExecutionOutcome {
        SUCCESS,
        DEFECT
    }

    /// Where an offered call came from: an HTTP ingress request, or a slice-to-slice invocation.
    public enum Origin {
        EXTERNAL,
        INTERNAL
    }

    /// How an arrival ended. REJECTED: refused before execution (draining, rate limit, slice absent).
    /// COMPLETED and FAILED: admitted, then finished with a value or with any failure.
    public enum Settlement {
        COMPLETED,
        FAILED,
        REJECTED
    }

    private static final class ArrivalTally {
        private final OriginTally external = new OriginTally();
        private final OriginTally internal = new OriginTally();

        @Contract
        void arrival(Origin origin) {
            of(origin).arrivals.increment();
        }

        @Contract
        void settle(Origin origin, Settlement settlement) {
            of(origin).settle(settlement);
        }

        ArrivalCounts counts(Origin origin) {
            return of(origin).counts();
        }

        private OriginTally of(Origin origin) {
            return origin == Origin.EXTERNAL
                   ? external
                   : internal;
        }
    }

    /// `LongAdder`, not `AtomicLong`: every call of one method writes the same counters from many threads (#2730).
    private static final class OriginTally {
        final LongAdder arrivals = new LongAdder();
        final LongAdder rejected = new LongAdder();
        final LongAdder completed = new LongAdder();
        final LongAdder failed = new LongAdder();

        @Contract
        void settle(Settlement settlement) {
            switch (settlement) {
                case COMPLETED -> completed.increment();
                case FAILED -> failed.increment();
                case REJECTED -> rejected.increment();
            }
        }

        ArrivalCounts counts() {
            // Settlements are read BEFORE arrivals: an arrival is always counted before it settles, so a concurrent
            // read can never show more settled than offered. `sum()` keeps that: a settlement it includes happened after
            // its arrival was recorded, so the later sum of arrivals includes the arrival.
            var done = completed.sum();
            var broken = failed.sum();
            var refused = rejected.sum();

            return ArrivalCounts.arrivalCounts(arrivals.sum(), done + broken, refused, done, broken);
        }
    }

    /// #1573: cumulative execution outcomes for one (artifact, method) on this node.
    public record ExecutionCounts(Artifact artifact, String method, long successes, long defects) {}

    private static final class ExecutionCounters {
        private final AtomicLong successes = new AtomicLong();
        private final AtomicLong defects = new AtomicLong();

        @Contract
        void record(ExecutionOutcome outcome) {
            switch (outcome) {
                case SUCCESS -> successes.incrementAndGet();
                case DEFECT -> defects.incrementAndGet();
            }
        }

        ExecutionCounts counts(Artifact artifact, String method) {
            return new ExecutionCounts(artifact, method, successes.get(), defects.get());
        }
    }
}
