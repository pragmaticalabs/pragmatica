// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.metrics.benchmark;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.utils.Causes;

import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.runner.Runner;
import org.openjdk.jmh.runner.options.OptionsBuilder;
import org.openjdk.jmh.runner.options.TimeValue;


/// Runs [ArrivalCounterBenchmark] in rounds that alternate the call without the counters and with them, so that a drift of
/// the machine falls on both. Each cell is a pair of neighbouring runs, one fork each; the order inside the pair flips every
/// round. A difference counts as a result only if it has the same sign in every round and its median is larger than the
/// spread of the runs without the counters.
public final class ArrivalCounterRounds {
    private ArrivalCounterRounds() {}

    @Contract
    public static void main(String[] args) {
        var rounds = Integer.parseInt(args[0]);
        var summary = new ArrayList<String>();
        var cells = new ArrayList<Cell>();

        for (var artifact : List.of("held", "decoded")) {
            for (var threads : List.of(1, 8)) {
                cells.add(new Cell(artifact, threads, new double[rounds], new double[rounds]));
            }
        }

        for (var round = 0; round < rounds; round++) {
            for (var cell : cells) {
                cell.measure(round);
            }
        }

        cells.forEach(cell -> summary.add(cell.summary()));
        System.out.println("ARRIVALS SUMMARY ns/call, " + rounds
                          + " alternating rounds, " + Runtime.getRuntime().availableProcessors()
                          + " processors");
        summary.forEach(System.out::println);
        System.exit(0);
    }

    private record Cell(String artifact, int threads, double[] uncounted, double[] counted) {
        @Contract
        void measure(int round) {
            if (round % 2 == 0) {
                uncounted[round] = score("uncounted", round);
                counted[round] = score("counted", round);
            } else {
                counted[round] = score("counted", round);
                uncounted[round] = score("uncounted", round);
            }
        }

        private double score(String variant, int round) {
            var options = new OptionsBuilder().include("ArrivalCounterBenchmark\\." + variant + threads + "$")
                                              .param("artifact", artifact)
                                              .mode(Mode.AverageTime)
                                              .forks(1)
                                              .warmupIterations(3)
                                              .warmupTime(TimeValue.seconds(1))
                                              .measurementIterations(5)
                                              .measurementTime(TimeValue.seconds(1))
                                              .timeout(TimeValue.seconds(10))
                                              .shouldFailOnError(true)
                                              .build();
            var score = Result.lift(Causes::fromThrowable,
                                    () -> new Runner(options).runSingle()
                                                             .getPrimaryResult()
                                                             .getScore())
                              .unwrap();

            System.out.println("ARRIVALS round=" + round
                              + " artifact=" + artifact
                              + " threads=" + threads
                              + " " + variant
                              + " ns=" + score);

            return score;
        }

        String summary() {
            var difference = new double[counted.length];

            for (var i = 0; i < difference.length; i++) {
                difference[i] = counted[i] - uncounted[i];
            }

            var sorted = sorted(difference);
            var base = sorted(uncounted);
            var median = (sorted[(sorted.length - 1) / 2] + sorted[sorted.length / 2]) / 2;
            var spread = base[base.length - 1] - base[0];
            var sameSign = sorted[0]> 0 || sorted[sorted.length - 1] < 0;
            var verdict = sameSign && Math.abs(median) > spread
                          ? "result"
                          : "below what this run can show";

            return String.format(Locale.ROOT,
                                 "artifact=%s threads=%d uncounted=%s counted=%s difference median=%.1f min=%.1f max=%.1f"
                                + " uncounted-spread=%.1f: %s",
                                 artifact,
                                 threads,
                                 Arrays.toString(uncounted),
                                 Arrays.toString(counted),
                                 median,
                                 sorted[0],
                                 sorted[sorted.length - 1],
                                 spread,
                                 verdict);
        }

        private static double[] sorted(double[] values) {
            var copy = values.clone();

            Arrays.sort(copy);

            return copy;
        }
    }
}
