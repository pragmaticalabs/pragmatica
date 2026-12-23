// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.cli.cluster;

import java.util.stream.Stream;

import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;


/// C-4420-TARGET — a command that works on a registered cluster (`cluster destroy`, `cluster rotate-key`) never runs
/// while an endpoint names a different way to a cluster. An address names no registry entry, so the command would act
/// on the active context while the operator meant the address.
sealed interface TargetConflict extends Cause {
    record UnnamedTarget(String named, String context) implements TargetConflict {
        static UnnamedTarget unnamedTarget(String named, String context) {
            return new UnnamedTarget(named, context);
        }

        @Override
        public String message() {
            return named
                 + " names a cluster by its address, but this command works on a registered cluster and would use " + context
                 + ". Nothing was changed and nothing was sent. Remove it and pass --cluster <name>.";
        }
    }

    record TwoTargets(String address, String cluster) implements TargetConflict {
        static TwoTargets twoTargets(String address, String cluster) {
            return new TwoTargets(address, cluster);
        }

        @Override
        public String message() {
            return "-c/--connect " + address
                 + " and --cluster " + cluster
                 + " are two targets. Nothing was changed and nothing was sent. Remove -c/--connect to act on cluster '" + cluster
                 + "'.";
        }
    }

    /// With `--cluster` the name wins over `AETHER_ENDPOINT` and `-c`/`--connect` is refused; without it either is.
    /// `--config` is not examined.
    static Result<Unit> requireOneTarget(Option<String> connect, Option<String> variable, Option<String> cluster) {
        return cluster.map(name -> refuseSecondTarget(connect, name))
                      .or(() -> refuseUnnamedTarget(connect, variable));
    }

    private static Result<Unit> refuseSecondTarget(Option<String> connect, String cluster) {
        return connect.map(address -> TwoTargets.twoTargets(address, cluster).<Unit> result())
                      .or(Result::unitResult);
    }

    private static Result<Unit> refuseUnnamedTarget(Option<String> connect, Option<String> variable) {
        var named = Stream.of(connect.map("-c/--connect "::concat),
                              variable.map("AETHER_ENDPOINT="::concat))
                          .flatMap(Option::stream)
                          .toList();

        return named.isEmpty()
               ? Result.unitResult()
               : UnnamedTarget.unnamedTarget(String.join(" and ", named),
                                             activeContext())
                              .result();
    }

    private static String activeContext() {
        return ClusterRegistry.load()
                              .option()
                              .flatMap(ClusterRegistry::current)
                              .map(entry -> "the active context '" + entry.name() + "'")
                              .or("the active context (none is set)");
    }
}
