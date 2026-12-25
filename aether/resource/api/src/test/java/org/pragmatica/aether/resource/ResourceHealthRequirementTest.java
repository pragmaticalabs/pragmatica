// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.resource;

import java.util.List;
import java.util.Map;

import org.pragmatica.aether.resource.HealthFixtures.SharedStoreFactory;
import org.pragmatica.aether.resource.HealthFixtures.StoreFactory;
import org.pragmatica.aether.slice.ProvisioningContext;
import org.pragmatica.config.ConfigurationProvider;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.utils.Causes;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import static org.pragmatica.aether.resource.HealthFixtures.TIMEOUT;
import static org.pragmatica.aether.resource.HealthFixtures.provide;
import static org.pragmatica.aether.resource.HealthFixtures.provideLater;
import static org.pragmatica.aether.resource.HealthFixtures.providerOf;
import static org.pragmatica.aether.resource.HealthRequirement.REQUIRED;
import static org.pragmatica.aether.resource.HealthRequirement.WARN;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.assertj.core.api.Assertions.assertThat;


/// #3943: the key `health` in the resource's own section, and the list of open resources it ends up in.
class ResourceHealthRequirementTest {
    private static List<ResourceHolder> onlyHolders(SpiResourceProvider provider) {
        assertThat(provider.provisionedResources()).hasSize(1);

        return provider.provisionedResources()
                       .getFirst()
                       .holders();
    }

    @Test
    void provide_isWarn_whenKeyAbsent() {
        var provider = providerOf(new StoreFactory());

        assertThat(provide(provider, "a", "store").isSuccess()).isTrue();
        assertThat(onlyHolders(provider)).containsExactly(ResourceHolder.resourceHolder("a", "store", WARN));
    }

    @Test
    void provide_keepsRequirement_perSliceResource() {
        var provider = providerOf(new StoreFactory());

        assertThat(provide(provider, "a", "store", "required").isSuccess()).isTrue();
        assertThat(provide(provider, "b", "store", "warn").isSuccess()).isTrue();
        assertThat(provider.provisionedResources()).hasSize(2);
        assertThat(provider.provisionedResources().stream().flatMap(resource -> resource.holders()
                                                                                        .stream())).containsExactlyInAnyOrder(ResourceHolder.resourceHolder("a",
                                                                                                                                                            "store",
                                                                                                                                                            REQUIRED),
                                                                                                                              ResourceHolder.resourceHolder("b",
                                                                                                                                                            "store",
                                                                                                                                                            WARN));
    }

    @Test
    void provide_failsNamingKeyAndValue_whenValueUnknown() {
        List.of("true", "Required", "", "off").forEach(ResourceHealthRequirementTest::assertRefused);
    }

    private static void assertRefused(String value) {
        for (var factory : List.of(new StoreFactory(), new SharedStoreFactory())) {
            var provider = providerOf(factory);

            provide(provider, "a", "store", value).onSuccess(_ -> Assertions.fail("accepted"))
                   .onFailure(cause -> assertThat(cause.message()).contains("store.health")
                                                 .contains("'" + value + "'"));
            assertThat(factory.opened).isEmpty();
            assertThat(provider.provisionedResources()).isEmpty();
        }
    }

    @Test
    void provide_failsAndCloses_whenRequiredTypeHasNoCheck() {
        var factory = new StoreFactory();
        var provider = providerOf(factory);

        factory.answer = HealthFixtures::notChecked;
        provide(provider, "a", "store", "required").onSuccess(_ -> Assertions.fail("accepted"))
               .onFailure(cause -> assertThat(cause.message()).contains("store.health")
                                             .contains("required")
                                             .contains("Store"));
        assertThat(factory.opened).hasSize(1);
        assertThat(factory.opened.getFirst().closes()).hasValue(1);
        assertThat(provider.provisionedResources()).isEmpty();
    }

    @Test
    void provide_failsAndLeavesOtherHolderAlone_whenRequiredSharedTypeHasNoCheck() {
        var factory = new SharedStoreFactory();
        var provider = providerOf(factory);

        factory.answer = HealthFixtures::notChecked;
        assertThat(provide(provider, "a", "store").isSuccess()).isTrue();
        assertThat(provide(provider, "b", "store", "required").isFailure()).isTrue();
        assertThat(factory.opened.getFirst().closes()).hasValue(0);
        assertThat(onlyHolders(provider)).containsExactly(ResourceHolder.resourceHolder("a", "store", WARN));
        // The refused slice has left the pool already, so its release changes nothing; the other slice's is the last one.
        provider.releaseAll("b").await(TIMEOUT);
        assertThat(factory.opened.getFirst().closes()).hasValue(0);
        provider.releaseAll("a").await(TIMEOUT);
        assertThat(factory.opened.getFirst().closes()).hasValue(1);
    }

    @Test
    void provide_succeeds_whenRequiredResourceIsDeadAtLoad() {
        var factory = new StoreFactory();
        var provider = providerOf(factory);

        factory.answer = () -> HealthFixtures.dead("down");
        assertThat(provide(provider, "a", "store", "required").isSuccess()).isTrue();
        assertThat(provider.provisionedResources().getFirst().required()).isTrue();
    }

    /// The check at load and the monitor's check are the same check when they meet.
    @Test
    void provide_joinsRunningCheck_ofSharedPool() {
        var factory = new SharedStoreFactory();
        var provider = providerOf(factory);
        var running = Promise.<ResourceHealth> promise();

        assertThat(provide(provider, "a", "store").isSuccess()).isTrue();
        factory.answer = () -> running;
        var second = provideLater(provider, "b", "store", "required");
        var third = provideLater(provider, "c", "store", "required");
        var asked = provider.provisionedResources()
                            .getFirst()
                            .check()
                            .apply();

        assertThat(factory.checks).hasValue(1);
        running.succeed(ResourceHealth.Healthy.healthy());
        assertThat(second.await(TIMEOUT).isSuccess()).isTrue();
        assertThat(third.await(TIMEOUT).isSuccess()).isTrue();
        assertThat(asked.await(TIMEOUT).isSuccess()).isTrue();
        factory.answer = HealthFixtures::healthy;
        assertThat(provide(provider, "d", "store", "required").isSuccess()).isTrue();
        assertThat(factory.checks).hasValue(2);
    }

    /// A check that never ends is an answer after the time limit: the resource has a check and is dead right now.
    @Test
    void provide_ends_whenCheckNeverDoes() {
        var factory = new StoreFactory();
        var provider = providerOf(factory);

        factory.answer = Promise::promise;
        assertThat(provideLater(provider, "a", "store", "required").await(timeSpan(12).seconds())
                                                                   .isSuccess()).isTrue();
    }

    /// Nobody else releases it: the unwind of a failed load does not reach the provider of the slice's own class loader.
    @Test
    void provide_closesPool_whenItsOnlyHolderIsRefused() {
        var factory = new SharedStoreFactory();
        var provider = providerOf(factory);

        factory.answer = HealthFixtures::notChecked;
        assertThat(provide(provider, "a", "store", "required").isFailure()).isTrue();
        assertThat(factory.opened.getFirst().closes()).hasValue(1);
        provider.releaseAll("a").await(TIMEOUT);
        assertThat(factory.opened.getFirst().closes()).hasValue(1);
    }

    @Test
    void provide_keepsPoolOpen_whenRefusedSliceHoldsItThroughAnotherSection() {
        var factory = new SharedStoreFactory();
        var provider = providerOf(factory);

        factory.answer = HealthFixtures::notChecked;
        assertThat(provide(provider, "a", "store").isSuccess()).isTrue();
        assertThat(provide(provider, "a", "other", "required").isFailure()).isTrue();
        assertThat(factory.opened.getFirst().closes()).hasValue(0);
        assertThat(onlyHolders(provider)).containsExactly(ResourceHolder.resourceHolder("a", "store", WARN));
    }

    @Test
    void provide_keepsPoolOpen_whenSameSectionIsRefusedAfterItsRequirementChanged() {
        var factory = new SharedStoreFactory();
        var provider = providerOf(factory);

        factory.answer = HealthFixtures::notChecked;
        assertThat(provide(provider, "a", "store").isSuccess()).isTrue();
        assertThat(provide(provider, "a", "store", "required").isFailure()).isTrue();
        assertThat(factory.opened.getFirst().closes()).hasValue(0);
        assertThat(onlyHolders(provider)).containsExactly(ResourceHolder.resourceHolder("a", "store", WARN));
    }

    @Test
    void provisionedResources_forgetsSection_whenSliceClosedItsViewAndTookPoolAgain() {
        var factory = new SharedStoreFactory();
        var provider = providerOf(factory);

        assertThat(provide(provider, "a", "store", "required").isSuccess()).isTrue();
        assertThat(provide(provider, "b", "store").isSuccess()).isTrue();
        factory.viewReleases.getFirst().apply().await(TIMEOUT);
        assertThat(provide(provider, "a", "other").isSuccess()).isTrue();
        assertThat(onlyHolders(provider)).containsExactly(ResourceHolder.resourceHolder("a", "other", WARN),
                                                          ResourceHolder.resourceHolder("b", "store", WARN));
    }

    /// The close of the old pool runs inside the release, so the slice takes the pool again before the release has ended.
    @Test
    void provisionedResources_listsPool_takenAgainDuringReleaseOfTheSameSlice() {
        var factory = new SharedStoreFactory();
        var provider = providerOf(factory);

        assertThat(provide(provider, "a", "store").isSuccess()).isTrue();
        factory.onClose = () -> provideLater(provider, "a", "store", "required");
        provider.releaseAll("a").await(TIMEOUT);
        assertThat(factory.opened).hasSize(2);
        assertThat(onlyHolders(provider)).containsExactly(ResourceHolder.resourceHolder("a", "store", REQUIRED));
    }

    /// Two calls of one slice wait for the same pool; the first one retries before the second one has seen the failure.
    @Test
    void provisionedResources_listsPool_openedByRetryOfFailedProvide() {
        var factory = new SharedStoreFactory();
        var provider = providerOf(factory);
        var pending = Promise.<HealthFixtures.Store> promise();

        factory.opening = _ -> pending;
        var first = provideLater(provider, "a", "store", "warn").withFailure(_ -> reopen(factory, provider));
        var second = provideLater(provider, "a", "store", "warn");

        pending.fail(Causes.cause("refused"));
        assertThat(first.await(TIMEOUT).isFailure()).isTrue();
        assertThat(second.await(TIMEOUT).isFailure()).isTrue();
        assertThat(factory.opened).hasSize(2);
        assertThat(onlyHolders(provider)).containsExactly(ResourceHolder.resourceHolder("a", "store", REQUIRED));
    }

    /// Two sections of one slice wait for the same pool. The failure of `other` reopens it through `store` before the first
    /// call for `store` has seen its own failure, and that call has no earlier line of its section to put back.
    @Test
    void provisionedResources_listsPool_reopenedBeforeTheFailedProvideOfItsSectionEnds() {
        var factory = new SharedStoreFactory();
        var provider = providerOf(factory);
        var pending = Promise.<HealthFixtures.Store> promise();

        factory.opening = _ -> pending;
        var other = provideLater(provider, "a", "other", "warn").withFailure(_ -> reopen(factory, provider));
        var store = provideLater(provider, "a", "store", "warn");

        pending.fail(Causes.cause("refused"));
        assertThat(other.await(TIMEOUT).isFailure()).isTrue();
        assertThat(store.await(TIMEOUT).isFailure()).isTrue();
        assertThat(factory.opened).hasSize(2);
        assertThat(onlyHolders(provider)).containsExactly(ResourceHolder.resourceHolder("a", "store", REQUIRED));
    }

    private static void reopen(SharedStoreFactory factory, SpiResourceProvider provider) {
        factory.opening = Promise::success;
        provideLater(provider, "a", "store", "required");
    }

    @Test
    void provisionedResources_listsSharedPoolOnce_requiredByOneHolder() {
        var provider = providerOf(new SharedStoreFactory());

        assertThat(provide(provider, "a", "store").isSuccess()).isTrue();
        assertThat(provide(provider, "b", "other", "required").isSuccess()).isTrue();
        assertThat(onlyHolders(provider)).containsExactly(ResourceHolder.resourceHolder("a", "store", WARN),
                                                          ResourceHolder.resourceHolder("b", "other", REQUIRED));
        assertThat(provider.provisionedResources().getFirst().required()).isTrue();
        provider.releaseAll("b").await(TIMEOUT);
        assertThat(onlyHolders(provider)).containsExactly(ResourceHolder.resourceHolder("a", "store", WARN));
        assertThat(provider.provisionedResources().getFirst().required()).isFalse();
    }

    @Test
    void provisionedResources_isEmpty_afterCloseShared() {
        var provider = providerOf(new SharedStoreFactory());

        assertThat(provide(provider, "a", "store").isSuccess()).isTrue();
        provider.closeShared().await(TIMEOUT);
        assertThat(provider.provisionedResources()).isEmpty();
    }

    @Test
    void provisionedResources_includesOverlay_untilItsSliceIsReleased() {
        var node = providerOf(new StoreFactory());
        var overlay = providerOf(new StoreFactory());

        node.includeOverlay(overlay);
        assertThat(provide(overlay, "a", "store").isSuccess()).isTrue();
        assertThat(onlyHolders(node)).containsExactly(ResourceHolder.resourceHolder("a", "store", WARN));
        overlay.releaseAll("a").await(TIMEOUT);
        assertThat(node.provisionedResources()).isEmpty();
    }

    /// A topic's section refuses every key its record does not have; `health` is the provider's key, not an unknown one.
    @Test
    void provide_acceptsKey_whenSectionIsStrict() {
        var factory = new StrictFactory();
        var composite = ConfigurationProvider.builder()
                                             .withDefaults(Map.of("events.topic_name", "events", "events.health", "warn"))
                                             .build();
        var context = ProvisioningContext.provisioningContext()
                                         .withExtension(String.class, "a")
                                         .withExtension(ConfigurationProvider.class, composite);

        providerOf(factory).provide(StringBuilder.class, "events", context)
                  .await(TIMEOUT)
                  .onFailure(cause -> Assertions.fail(cause.message()));
    }

    static final class StrictFactory implements ResourceFactory<StringBuilder, TopicConfig> {
        @Override
        public Class<StringBuilder> resourceType() {
            return StringBuilder.class;
        }

        @Override
        public Class<TopicConfig> configType() {
            return TopicConfig.class;
        }

        @Override
        public Promise<StringBuilder> provision(TopicConfig config) {
            return Promise.success(new StringBuilder(config.topicName()));
        }
    }
}
