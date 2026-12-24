// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.metrics.benchmark;

import java.util.concurrent.TimeUnit;

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.metrics.invocation.InvocationMetricsCollector;
import org.pragmatica.aether.metrics.invocation.InvocationMetricsCollector.Origin;
import org.pragmatica.aether.metrics.invocation.InvocationMetricsCollector.Settlement;
import org.pragmatica.lang.Contract;

import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Threads;
import org.openjdk.jmh.annotations.Warmup;
import org.openjdk.jmh.infra.Blackhole;


/// #2730: what the offered-load counters add to one slice call: `recordArrival` at the entry and `recordSettled` at the end.
///
/// - One operation is one call: both records together. The cost is `counted` minus `uncounted` at the same `artifact` and
///   thread count; `uncounted` obtains the artifact and consumes the same arguments, without the counters.
/// - `artifact`: `held` looks the counters up with the instance they were created with (a local call, an HTTP route);
///   `decoded` builds an equal artifact for every call, as a request that arrives from another node does, so the lookup
///   hashes and compares its strings.
/// - Every thread calls the same method of the same slice: the worst case for contention on one counter.
/// - The call itself does nothing, so at 8 threads the counters are hit far more often than any real slice could.
/// - The average is in nanoseconds per call; the sampled distribution (p99) includes the cost of reading the clock.
@BenchmarkMode({Mode.AverageTime, Mode.SampleTime})
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 5, time = 2)
@Fork(3)
@State(Scope.Benchmark)
public class ArrivalCounterBenchmark {
    private static final String COORDINATES = "org.example:order-service:1.0.0";
    private static final String METHOD = "placeOrder";

    @Param({"held", "decoded"})
    public String artifact;

    private final Artifact held = parsed();
    private final InvocationMetricsCollector collector = InvocationMetricsCollector.invocationMetricsCollector();

    @Benchmark
    @Threads(1)
    @Contract
    public void uncounted1(Blackhole blackhole) {
        uncounted(blackhole);
    }

    @Benchmark
    @Threads(8)
    @Contract
    public void uncounted8(Blackhole blackhole) {
        uncounted(blackhole);
    }

    @Benchmark
    @Threads(1)
    @Contract
    public void counted1(Blackhole blackhole) {
        counted(blackhole);
    }

    @Benchmark
    @Threads(8)
    @Contract
    public void counted8(Blackhole blackhole) {
        counted(blackhole);
    }

    @Contract
    private void uncounted(Blackhole blackhole) {
        blackhole.consume(target());
        blackhole.consume(METHOD);
    }

    @Contract
    private void counted(Blackhole blackhole) {
        var target = target();

        blackhole.consume(collector.recordArrival(target, METHOD, Origin.INTERNAL));
        blackhole.consume(collector.recordSettled(target, METHOD, Origin.INTERNAL, Settlement.COMPLETED));
    }

    private Artifact target() {
        return "held".equals(artifact)
               ? held
               : parsed();
    }

    private static Artifact parsed() {
        return Artifact.artifact(COORDINATES).unwrap();
    }
}
