// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.testkit.failedload;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.pragmatica.aether.resource.NodeShareable;
import org.pragmatica.aether.resource.ResourceFactory;
import org.pragmatica.aether.testkit.trackedresource.TrackedConfig;
import org.pragmatica.aether.testkit.trackedresource.TrackedResource;
import org.pragmatica.lang.Functions.Fn0;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;

import static org.pragmatica.lang.io.TimeSpan.timeSpan;


/// A node factory whose pools are shared by configured name. Counts the real closes of each pool it opened.
record SharedTrackedFactory(List<CountingPool> pools) implements ResourceFactory<TrackedResource, TrackedConfig>,
                                                                 NodeShareable<TrackedResource, TrackedConfig> {
    static SharedTrackedFactory sharedTrackedFactory() {
        return new SharedTrackedFactory(new CopyOnWriteArrayList<>());
    }

    @Override
    public Class<TrackedResource> resourceType() {
        return TrackedResource.class;
    }

    @Override
    public Class<TrackedConfig> configType() {
        return TrackedConfig.class;
    }

    @Override
    public Promise<TrackedResource> provision(TrackedConfig config) {
        var pool = new CountingPool(config.name(), new AtomicInteger());

        pools.add(pool);

        return Promise.success(pool);
    }

    @Override
    public Option<Object> shareKey(TrackedConfig config) {
        return Option.some(config.name());
    }

    @Override
    public TrackedResource view(TrackedResource pool, Fn0<Promise<Unit>> release) {
        return new PoolView(pool, release, new AtomicBoolean());
    }

    @Override
    public PoolDemand demand(TrackedConfig config) {
        return PoolDemand.poolDemand(0, 1, ServerId.serverId("TRACKED", "localhost", 1), timeSpan(1).seconds(), config.name());
    }

    @Override
    public Option<Promise<ServerProbe>> probe(TrackedResource pool) {
        return Option.none();
    }

    record CountingPool(String config, AtomicInteger closes) implements TrackedResource {
        @Override
        public Promise<Unit> close() {
            closes.incrementAndGet();

            return Promise.unitPromise();
        }

        @Override
        public boolean isClosed() {
            return closes.get() > 0;
        }
    }

    private record PoolView(TrackedResource pool, Fn0<Promise<Unit>> release, AtomicBoolean released) implements TrackedResource {
        @Override
        public String config() {
            return pool.config();
        }

        @Override
        public Promise<Unit> close() {
            return released.compareAndSet(false, true)
                   ? release.apply()
                   : Promise.unitPromise();
        }

        @Override
        public boolean isClosed() {
            return released.get() || pool.isClosed();
        }
    }
}
