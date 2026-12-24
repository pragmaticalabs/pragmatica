// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.dependency;

import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.slice.Slice;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Causes;

import static org.pragmatica.lang.Option.option;


@SuppressWarnings({"JBCT-SEQ-01", "JBCT-LAM-01", "JBCT-ZONE-03"})
public interface SliceRegistry {
    static SliceRegistry sliceRegistry() {
        return new SliceRegistryImpl(new ConcurrentHashMap<>());
    }

    Result<Unit> register(Artifact artifact, Slice slice);
    Result<Unit> unregister(Artifact artifact);
    Option<Slice> lookup(Artifact artifact);
    List<Artifact> allArtifacts();

    record SliceRegistryImpl(ConcurrentMap<Artifact, Slice> registry) implements SliceRegistry {
        @Override
        public Result<Unit> register(Artifact artifact, Slice slice) {
            return option(registry.putIfAbsent(artifact, slice)).fold(Result::unitResult,
                                                                      _ -> ALREADY_REGISTERED.apply(artifact.asString()).result());
        }

        @Override
        public Result<Unit> unregister(Artifact artifact) {
            return option(registry.remove(artifact)).toResult(NOT_FOUND.apply(artifact.asString()))
                         .mapToUnit();
        }

        @Override
        public Option<Slice> lookup(Artifact artifact) {
            return option(registry.get(artifact));
        }

        @Override
        public List<Artifact> allArtifacts() {
            return List.copyOf(registry.keySet());
        }

        private static final Fn1<Cause, String> ALREADY_REGISTERED = Causes.forOneValue("Artifact already registered: %s");

        private static final Fn1<Cause, String> NOT_FOUND = Causes.forOneValue("Artifact not found in registry: %s");
    }
}
