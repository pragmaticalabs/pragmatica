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

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import static org.pragmatica.aether.resource.HealthFixtures.TIMEOUT;
import static org.pragmatica.aether.resource.HealthFixtures.provide;
import static org.pragmatica.aether.resource.HealthFixtures.providerOf;
import static org.pragmatica.aether.resource.HealthRequirement.REQUIRED;
import static org.pragmatica.aether.resource.HealthRequirement.WARN;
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
                                                 .contains("\"" + value + "\""));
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
        // The unwind of the failed load releases the scope; then the other slice's release is the last one.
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
