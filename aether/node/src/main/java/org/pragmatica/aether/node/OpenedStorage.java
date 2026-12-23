// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;
import java.util.stream.Stream;

import org.pragmatica.aether.node.NodeStopSequence.Threw;
import org.pragmatica.aether.node.storage.StorageIdentityLock;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.pragmatica.lang.Unit.unit;


/// #3923: what a node under construction has opened over its storage, so a construction that ends without a node closes it and gives the
/// stream volume up. A built node owns all of it, and its stop closes it ([NodeStopSequence]).
/// Used by the one thread that builds the node.
public final class OpenedStorage {
    private static final Logger log = LoggerFactory.getLogger(OpenedStorage.class);

    private final Option<StorageIdentityLock> claim;
    private final List<Runnable> streamWriters = new ArrayList<>();
    private final List<Runnable> storages = new ArrayList<>();
    private boolean built = false;

    private OpenedStorage(Option<StorageIdentityLock> claim) {
        this.claim = claim;
    }

    /// Nothing opened yet, over the volume `claim` holds; empty for a node that runs without a storage id.
    public static OpenedStorage openedStorage(Option<StorageIdentityLock> claim) {
        return new OpenedStorage(claim);
    }

    /// Runs `construction` once `gate` has passed; it registers what it opens as it opens it. A throw of either is its failure, logged with its stack trace.
    /// BER: every way out without a built value closes what was registered and then releases `claim`. It is a `finally`, because
    /// `Result.lift` rethrows a `VirtualMachineError`.
    static <T> Result<T> releasedUnlessBuilt(Option<StorageIdentityLock> claim,
                                             Supplier<Result<Unit>> gate,
                                             Fn1<Result<T>, OpenedStorage> construction) {
        var opened = openedStorage(claim);

        try {
            return opened.construct(gate, construction)
                         .onSuccess(_ -> opened.handOver());
        } finally {
            opened.releaseUnlessBuilt();
        }
    }

    /// Registers the close of something that writes stream data. Closed in the order of registration.
    public Unit streamWriter(Runnable close) {
        streamWriters.add(close);

        return unit();
    }

    /// Registers the shutdown of a storage instance. Shut down after every stream writer, which may still flush into it.
    Unit storage(Runnable shutdown) {
        storages.add(shutdown);

        return unit();
    }

    private <T> Result<T> construct(Supplier<Result<Unit>> gate, Fn1<Result<T>, OpenedStorage> construction) {
        return Result.lift(OpenedStorage::thrown, gate::get)
                     .flatMap(result -> result)
                     .flatMap(_ -> Result.lift(OpenedStorage::thrown,
                                               () -> construction.apply(this)))
                     .flatMap(result -> result);
    }

    private static Threw thrown(Throwable throwable) {
        log.error("The construction of the node threw; what it opened is closed: {}", throwable.toString(), throwable);

        return Threw.threw(throwable);
    }

    private Unit handOver() {
        built = true;

        return unit();
    }

    private Result<Unit> releaseUnlessBuilt() {
        return built
               ? Result.unitResult()
               : closeAndRelease();
    }

    private Result<Unit> closeAndRelease() {
        return NodeStopSequence.closeThenRelease("Failed node construction",
                                                 Stream.concat(streamWriters.stream(),
                                                               storages.stream()).toList(),
                                                 () -> claim.onPresent(StorageIdentityLock::release))
                               .onFailure(cause -> log.error("A failed node construction could not close all it opened: {}",
                                                             cause.message()));
    }
}
