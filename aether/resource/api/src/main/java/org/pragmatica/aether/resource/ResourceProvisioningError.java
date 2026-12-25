// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.resource;

import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Functions.Fn2;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.utils.Causes;

import static org.pragmatica.lang.Option.some;


public sealed interface ResourceProvisioningError extends Cause {
    record FactoryNotFound(Class<?> resourceType) implements ResourceProvisioningError {
        public static FactoryNotFound factoryNotFound(Class<?> resourceType) {
            return new FactoryNotFound(resourceType);
        }

        @Override
        public String message() {
            return "No factory registered for resource type: " + resourceType.getName();
        }
    }

    static FactoryNotFound factoryNotFound(Class<?> resourceType) {
        return FactoryNotFound.factoryNotFound(resourceType);
    }

    record CreationFailed(Class<?> resourceType, String configSection, Cause underlying) implements ResourceProvisioningError {
        public static CreationFailed creationFailed(Class<?> resourceType, String configSection, Cause underlying) {
            return new CreationFailed(resourceType, configSection, underlying);
        }

        @Override
        public String message() {
            return describe(underlying.message());
        }

        @Override
        public String clientMessage() {
            return describe(underlying.clientMessage());
        }

        private String describe(String reason) {
            return "Failed to create " + resourceType.getSimpleName()
                 + " from config '" + configSection
                 + "': " + reason;
        }

        @Override
        public Option<Cause> source() {
            return some(underlying);
        }
    }

    static CreationFailed creationFailed(Class<?> resourceType, String configSection, Cause underlying) {
        return CreationFailed.creationFailed(resourceType, configSection, underlying);
    }

    record ConfigLoadFailed(String configSection, Cause configError) implements ResourceProvisioningError {
        public static ConfigLoadFailed configLoadFailed(String configSection, Cause configError) {
            return new ConfigLoadFailed(configSection, configError);
        }

        @Override
        public String message() {
            return "Failed to load config for resource: " + configError.message();
        }

        @Override
        public String clientMessage() {
            return "Failed to load config for resource: " + configError.clientMessage();
        }

        @Override
        public Option<Cause> source() {
            return some(configError);
        }
    }

    static ConfigLoadFailed configLoadFailed(String configSection, Cause configError) {
        return ConfigLoadFailed.configLoadFailed(configSection, configError);
    }

    /// A factory that binds its own section ([ResourceFactory#sectionBinder()]) was asked to provision with no
    /// slice configuration provider in the context (#1549). Refused rather than handed to the generic record
    /// binder, which reads different key spellings and defaults whatever it does not find — the silent path
    /// #1549 closed. Reachable only when a slice is loaded without a slice-composite
    /// (`SliceLoadingContext.setSliceComposite` never called, e.g. a node started without a node-composite),
    /// or through the context-free `provide(type, section)` overload.
    record SectionBinderNeedsProvider(Class<?> resourceType, String configSection) implements ResourceProvisioningError {
        @Override
        public String message() {
            return resourceType.getSimpleName()
                 + " binds [" + configSection
                 + "] from the slice's configuration provider, and none is available — refusing rather than binding defaults";
        }
    }

    /// The node's provider has closed its shared pools (node shutdown, #2973): a shared resource is no longer handed out.
    enum ProviderClosed implements ResourceProvisioningError {
        INSTANCE;
        @Override
        public String message() {
            return "The node's resource provider is closed - shared resources are no longer provisioned";
        }
    }

    /// The key `health` in a resource's own section has a value that is neither "warn" nor "required".
    record InvalidHealthValue(String configSection, String value, String message) implements ResourceProvisioningError {
        private static final Fn2<InvalidHealthValue, String, String> FACTORY = Causes.forTwoValues("Config key `%s.health` is \"%s\"; it must be \"warn\" or \"required\"",
                                                                                                   InvalidHealthValue::new);

        public static InvalidHealthValue invalidHealthValue(String configSection, String value) {
            return FACTORY.apply(configSection, value);
        }
    }

    /// A section says `health = "required"` for a resource type that has no health check: nobody could keep that promise.
    record HealthNotChecked(String configSection, String resourceType, String message) implements ResourceProvisioningError {
        private static final Fn2<HealthNotChecked, String, String> FACTORY = Causes.forTwoValues("Config key `%s.health` is \"required\", but %s has no health check; remove the key or set it to \"warn\"",
                                                                                                 HealthNotChecked::new);

        public static HealthNotChecked healthNotChecked(Class<?> resourceType, String configSection) {
            return FACTORY.apply(configSection, resourceType.getSimpleName());
        }
    }

    /// A datasource section sets a key that was removed with the feature it configured (#3927: `r2dbc_url`, the R2DBC
    /// transport). Refused at load rather than bound and ignored, so an operator who still carries the key learns it no
    /// longer does anything and which keys to use instead.
    record RemovedConfigKey(String configSection, String key, String replacement) implements ResourceProvisioningError {
        public static RemovedConfigKey removedConfigKey(String configSection, String key, String replacement) {
            return new RemovedConfigKey(configSection, key, replacement);
        }

        @Override
        public String message() {
            return "Config section [" + configSection
                 + "] sets `" + key
                 + "`, which was removed and is no longer read; delete it. " + replacement;
        }
    }

    static RemovedConfigKey removedConfigKey(String configSection, String key, String replacement) {
        return RemovedConfigKey.removedConfigKey(configSection, key, replacement);
    }

    enum ConfigServiceNotAvailable implements ResourceProvisioningError {
        INSTANCE;
        @Override
        public String message() {
            return "ConfigService not available - call ConfigService.setInstance() first";
        }
    }
}
