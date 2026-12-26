// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.cli.cluster;

import java.util.Locale;
import java.util.stream.Stream;

import org.pragmatica.aether.cli.DeferredHttpOperations;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.Verify;

import static org.pragmatica.lang.Option.option;


/// C-4420-TARGET — two given targets never run with one of them silently losing: `-c`/`--connect` beside `--cluster` is
/// refused by every command that takes a cluster name, and `cluster destroy` and `cluster rotate-key`, which work on a
/// registered cluster, also refuse an address given instead of a name, a `--config` file included. An address names no
/// registry entry, so they would act on the active context while the operator meant the address. Beside `--cluster`
/// those two also refuse a `--config` whose address is not the one registered for that name.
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

    record TwoTargets(String option, String address, String cluster) implements TargetConflict {
        static TwoTargets twoTargets(String option, String address, String cluster) {
            return new TwoTargets(option, DeferredHttpOperations.shown(address), cluster);
        }

        @Override
        public String message() {
            return option
                 + " " + address
                 + " and --cluster " + cluster
                 + " are two targets. Nothing was changed and nothing was sent. Remove " + option
                 + " to act on cluster '" + cluster
                 + "'.";
        }
    }

    /// With `--cluster` the name wins over `AETHER_ENDPOINT` and `-c`/`--connect` is refused; without it either is.
    static Result<Unit> requireOneTarget(Option<String> connect, Option<String> variable, Option<String> cluster) {
        return cluster.map(name -> refuseSecondTarget(connect, name))
                      .or(() -> refuseUnnamedTarget(connect, variable));
    }

    static Result<Unit> refuseSecondTarget(Option<String> connect, String cluster) {
        return connect.map(address -> TwoTargets.twoTargets("-c/--connect", address, cluster).<Unit> result())
                      .or(Result::unitResult);
    }

    /// A `--config` file yields only an address. Alone it is refused, like `-c`; beside `--cluster` it must be the
    /// address the registry holds for that name.
    static Result<Unit> requireConfigAgrees(Option<String> config, Option<String> cluster) {
        return config.map(address -> cluster.map(name -> refuseOtherCluster(address, name))
                                            .or(() -> refuseUnnamedConfig(address)))
                     .or(Result::unitResult);
    }

    private static Result<Unit> refuseUnnamedConfig(String address) {
        return UnnamedTarget.unnamedTarget("--config (" + DeferredHttpOperations.shown(address) + ")",
                                           activeContext())
                            .result();
    }

    /// A name the registry does not hold, or holds without an endpoint, has no registered address, so no file agrees with
    /// it. `destroy` needs this: it goes on without a registry entry.
    private static Result<Unit> refuseOtherCluster(String address, String cluster) {
        return registeredEndpoint(cluster).filter(endpoint -> comparable(endpoint).equals(comparable(address)))
                                 .map(_ -> Result.unitResult())
                                 .or(() -> TwoTargets.twoTargets("--config", address, cluster).result());
    }

    private static Option<String> registeredEndpoint(String cluster) {
        return ClusterRegistry.load()
                              .option()
                              .flatMap(registry -> endpointIn(registry, cluster));
    }

    private static Option<String> endpointIn(ClusterRegistry registry, String cluster) {
        return Option.from(registry.entries().stream().filter(entry -> entry.name()
                                                                            .equals(cluster)).findFirst())
                     .flatMap(entry -> option(entry.endpoint()))
                     .filter(Verify.Is::present);
    }

    /// Host and port as written, so that `http://127.0.0.1:8080/` and the `localhost:8080` a config yields are one.
    private static String comparable(String address) {
        return address.toLowerCase(Locale.ROOT)
                      .replaceFirst("^https?://",
                                    "")
                      .replaceFirst("/+$", "")
                      .replaceFirst("^127\\.0\\.0\\.1(?=:)",
                                    "localhost");
    }

    private static Result<Unit> refuseUnnamedTarget(Option<String> connect, Option<String> variable) {
        var named = Stream.of(connect.map(DeferredHttpOperations::shown).map("-c/--connect "::concat),
                              variable.map(DeferredHttpOperations::shown).map("AETHER_ENDPOINT="::concat))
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
