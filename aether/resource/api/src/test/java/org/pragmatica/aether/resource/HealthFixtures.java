// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.resource;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import org.pragmatica.aether.slice.ProvisioningContext;
import org.pragmatica.config.ConfigurationProvider;
import org.pragmatica.lang.Functions.Fn0;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.Causes;

import static org.pragmatica.lang.io.TimeSpan.timeSpan;


/// Resource types with a health answer the test chooses, provisioned from a slice composite like in production.
final class HealthFixtures {
    static final TimeSpan TIMEOUT = timeSpan(5).seconds();

    private HealthFixtures() {}

    /// Public, because the config binder calls its constructor from another package.
    public record StoreConfig(String endpoint) {}

    record Store(StoreConfig config, AtomicInteger closes) {}

    static class StoreFactory implements ResourceFactory<Store, StoreConfig> {
        final List<Store> opened = new CopyOnWriteArrayList<>();
        final AtomicInteger checks = new AtomicInteger();
        volatile Fn0<Promise<ResourceHealth>> answer = HealthFixtures::healthy;
        volatile Fn1<Promise<Store>, Store> opening = Promise::success;
        volatile Runnable onClose = () -> {};

        @Override
        public Class<Store> resourceType() {
            return Store.class;
        }

        @Override
        public Class<StoreConfig> configType() {
            return StoreConfig.class;
        }

        @Override
        public Promise<Store> provision(StoreConfig config) {
            var store = new Store(config, new AtomicInteger());

            opened.add(store);

            return opening.apply(store);
        }

        @Override
        public Promise<Unit> close(Store resource) {
            resource.closes().incrementAndGet();
            onClose.run();

            return Promise.unitPromise();
        }

        @Override
        public Promise<ResourceHealth> health(Store resource) {
            checks.incrementAndGet();

            return answer.apply();
        }
    }

    /// Shared by every slice whose section has the same endpoint.
    static final class SharedStoreFactory extends StoreFactory implements NodeShareable<Store, StoreConfig> {
        /// What closes each view handed out, in the order of the acquires.
        final List<Fn0<Promise<Unit>>> viewReleases = new CopyOnWriteArrayList<>();

        @Override
        public Option<Object> shareKey(StoreConfig config) {
            return Option.some(config.endpoint());
        }

        @Override
        public Store view(Store pool, Fn0<Promise<Unit>> release) {
            viewReleases.add(release);

            return new Store(pool.config(), pool.closes());
        }

        @Override
        public PoolDemand demand(StoreConfig config) {
            return PoolDemand.poolDemand(1, 1, ServerId.serverId("STORE", "localhost", 1), TIMEOUT, config.endpoint());
        }

        @Override
        public Option<Promise<ServerProbe>> probe(Store pool) {
            return Option.none();
        }
    }

    static Promise<ResourceHealth> healthy() {
        return Promise.success(ResourceHealth.Healthy.healthy());
    }

    static Promise<ResourceHealth> dead(String reason) {
        return Promise.success(ResourceHealth.Unhealthy.unhealthy(Causes.cause(reason)));
    }

    static Promise<ResourceHealth> notChecked() {
        return Promise.success(ResourceHealth.NotChecked.notChecked());
    }

    static SpiResourceProvider providerOf(ResourceFactory<?, ?>... factories) {
        return SpiResourceProvider.spiResourceProvider(List.of(factories),
                                                       (section, _) -> Causes.cause("no composite for " + section).result());
    }

    static Promise<Store> provideLater(SpiResourceProvider provider,
                                       String slice,
                                       String section,
                                       Map<String, String> keys) {
        var composite = ConfigurationProvider.builder().withDefaults(keys).build();
        var context = ProvisioningContext.provisioningContext()
                                         .withExtension(String.class, slice)
                                         .withExtension(ConfigurationProvider.class, composite);

        return provider.provide(Store.class, section, context);
    }

    static Promise<Store> provideLater(SpiResourceProvider provider, String slice, String section, String health) {
        return provideLater(provider, slice, section, Map.of(section + ".endpoint", "one", section + ".health", health));
    }

    static Result<Store> provide(SpiResourceProvider provider, String slice, String section, Map<String, String> keys) {
        return provideLater(provider, slice, section, keys).await(TIMEOUT);
    }

    static Result<Store> provide(SpiResourceProvider provider, String slice, String section) {
        return provide(provider, slice, section, Map.of(section + ".endpoint", "one"));
    }

    static Result<Store> provide(SpiResourceProvider provider, String slice, String section, String health) {
        return provide(provider, slice, section, Map.of(section + ".endpoint", "one", section + ".health", health));
    }
}
