// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.benchmark;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.IntStream;

import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.utils.Causes;

import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.results.RunResult;
import org.openjdk.jmh.runner.Runner;
import org.openjdk.jmh.runner.options.ChainedOptionsBuilder;
import org.openjdk.jmh.runner.options.OptionsBuilder;
import org.openjdk.jmh.runner.options.TimeValue;

import static org.pragmatica.aether.stream.benchmark.Require.require;


/// The comparison run: every cell of every section is run `rounds` times, and inside a round the engines of one cell run
/// back to back, in reversed order on every second round, so the legacy and the new numbers of a cell come from the same
/// host, the same run and neighbouring minutes. Arguments, all optional: `rounds=3` (at least 2 in smoke, 3 otherwise),
/// `smoke=false`, `sections=append,read,recovery`.
///
/// Output: `CMP|section|cell|engine|round|metric|value` as each run ends, then `SUM|section|cell|engine|metric|median|
/// min|max|n` over the rounds. Append metrics: `msgs/s`, `MB/s` (logical events, not counting the mirror copy), and the
/// latency of one call `p50us`, `p99us`, `p999us`. Read metrics: `p50ns`, `p99ns`, `p999ns`. Recovery metrics: `ms` (the
/// median shot of the round) and `maxms` (the slowest shot of the round).
///
/// A benchmark that throws stops the run (`shouldFailOnError`): a failed append, sync, read or recovery is never measured
/// as a fast one. Smoke mode takes one short iteration per run and only shows that every cell works; its numbers are not
/// results.
public final class CompareRun {
    private static final List<String> APPEND_ENGINES = List.of("legacy", "ahse", "legacyRing", "memory");

    private static final List<String> READ_SCENARIOS = List.of("legacyRing",
                                                               "memoryTail",
                                                               "memorySealed",
                                                               "legacyLog",
                                                               "ahseTail",
                                                               "ahseMem8",
                                                               "ahseDisk8",
                                                               "ahseMem16",
                                                               "ahseDisk16");

    private static final List<String> RECOVERY_SCENARIOS = List.of("legacy", "ahseLog", "ahseSeal8", "ahseSeal16");

    private final boolean smoke;
    /// Samples of each `section|cell|engine|metric`, one per round, in first-run order.
    private final Map<String, List<Double>> samples = new LinkedHashMap<>();

    private CompareRun(boolean smoke) {
        this.smoke = smoke;
    }

    /// One cell: the benchmark method, its fixed parameters and the parameter that selects the engine.
    private record Cell(String section,
                        String benchmark,
                        String name,
                        Map<String, String> params,
                        String engineParam,
                        List<String> engines) {}

    @Contract
    public static void main(String[] args) {
        var smoke = Boolean.parseBoolean(argument(args, "smoke", "false"));
        var rounds = Integer.parseInt(argument(args,
                                               "rounds",
                                               smoke
                                               ? "2"
                                               : "3"));
        var sections = List.of(argument(args, "sections", "append,read,recovery").split(","));

        require(rounds >= (smoke
                           ? 2
                           : 3),
                "too few rounds: " + rounds);
        var run = new CompareRun(smoke);
        var cells = cells().stream().filter(cell -> sections.contains(cell.section())).toList();

        require(!cells.isEmpty(), "no cell in sections " + sections);
        IntStream.range(0, rounds).forEach(round -> cells.forEach(cell -> run.round(cell, round)));
        run.summarize();
    }

    private static String argument(String[] args, String name, String fallback) {
        return List.of(args)
                   .stream()
                   .filter(arg -> arg.startsWith(name + "="))
                   .map(arg -> arg.substring(name.length() + 1))
                   .findFirst()
                   .orElse(fallback);
    }

    private static List<Cell> cells() {
        var cells = new ArrayList<Cell>();

        for (var partitions : List.of("1", "16")) {
            for (var payload : List.of("256", "4096")) {
                cells.add(appendCell("append", partitions, payload, "1"));
                cells.add(appendCell("append", partitions, payload, "2"));
                cells.add(appendCell("appendBatch", partitions, payload, "1"));
            }
        }

        for (var payload : List.of("256", "4096")) {
            for (var page : List.of("1", "16")) {
                cells.add(new Cell("read",
                                   ReadBenchmark.class.getName() + ".read",
                                   "payload=" + payload + " page=" + page,
                                   Map.of("payloadBytes", payload, "pageRecords", page),
                                   "scenario",
                                   READ_SCENARIOS));
            }
        }

        cells.add(new Cell("recovery",
                           RecoveryBenchmark.class.getName() + ".recover",
                           "logMiB=1024",
                           Map.of("logMiB", "1024"),
                           "scenario",
                           RECOVERY_SCENARIOS));

        return cells;
    }

    private static Cell appendCell(String method, String partitions, String payload, String copies) {
        return new Cell("append",
                        AppendBenchmark.class.getName() + "." + method,
                        method + " partitions=" + partitions + " payload=" + payload + " cf=" + copies,
                        Map.of("partitions", partitions, "payloadBytes", payload, "copies", copies),
                        "engine",
                        APPEND_ENGINES);
    }

    private void round(Cell cell, int round) {
        var order = round % 2 == 0
                    ? cell.engines()
                    : cell.engines().reversed();

        order.forEach(engine -> measure(cell, engine).forEach(result -> record(cell, engine, round, result)));
    }

    private Collection<RunResult> measure(Cell cell, String engine) {
        var options = new OptionsBuilder().include(Pattern.quote(cell.benchmark()) + "$")
                                          .param(cell.engineParam(),
                                                 engine)
                                          .forks(1)
                                          .shouldFailOnError(true);

        cell.params().forEach(options::param);
        shorten(cell, options);

        return Result.lift(Causes::fromThrowable,
                           () -> new Runner(options.build()).run())
                     .unwrap();
    }

    private void shorten(Cell cell, ChainedOptionsBuilder options) {
        if (cell.section().equals("recovery")) {
            options.warmupIterations(smoke
                                     ? 0
                                     : 1).measurementIterations(smoke
                                                                ? 1
                                                                : 3);
        } else if (smoke) {
            options.warmupIterations(0).measurementIterations(1).measurementTime(TimeValue.seconds(1));
        }
    }

    private void record(Cell cell, String engine, int round, RunResult result) {
        metrics(cell, result).forEach((metric, value) -> add(cell, engine, round, metric, value));
    }

    private static Map<String, Double> metrics(Cell cell, RunResult result) {
        var metrics = new LinkedHashMap<String, Double>();
        var primary = result.getPrimaryResult();
        var statistics = primary.getStatistics();

        if (result.getParams().getMode() == Mode.Throughput) {
            var batch = result.getParams().getBenchmark().endsWith("appendBatch")
                        ? AppendBenchmark.BATCH
                        : 1;
            var messages = primary.getScore() * 1e6 * batch;

            metrics.put("msgs/s", messages);
            metrics.put("MB/s",
                        messages * Integer.parseInt(cell.params().get("payloadBytes")) / 1e6);
        } else if (cell.section().equals("recovery")) {
            metrics.put("ms", statistics.getPercentile(50.0));
            metrics.put("maxms", statistics.getMax());
        } else {
            var unit = cell.section().equals("read")
                       ? "ns"
                       : "us";

            metrics.put("p50" + unit, statistics.getPercentile(50.0));
            metrics.put("p99" + unit, statistics.getPercentile(99.0));
            metrics.put("p999" + unit, statistics.getPercentile(99.9));
        }

        return metrics;
    }

    private void add(Cell cell, String engine, int round, String metric, double value) {
        var key = cell.section() + "|" + cell.name() + "|" + engine;

        samples.computeIfAbsent(key + "|" + metric, _ -> new ArrayList<>()).add(value);
        print(String.format(Locale.ROOT, "CMP|%s|%d|%s|%.3f", key, round, metric, value));
    }

    private void summarize() {
        samples.forEach((key, values) -> summary(key,
                                                 values.stream().sorted(Comparator.naturalOrder()).toList()));
    }

    private static void summary(String key, List<Double> sorted) {
        var size = sorted.size();
        var median = (sorted.get((size - 1) / 2) + sorted.get(size / 2)) / 2;

        print(String.format(Locale.ROOT,
                            "SUM|%s|%.3f|%.3f|%.3f|%d",
                            key,
                            median,
                            sorted.getFirst(),
                            sorted.getLast(),
                            size));
    }

    @Contract
    private static void print(String line) {
        System.out.println(line);
    }
}
