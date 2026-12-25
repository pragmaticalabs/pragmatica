// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.resource;

import org.junit.jupiter.api.Test;
import org.pragmatica.lang.Promise;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// A resource type without a health check says so; it must never read as healthy.
class ResourceFactoryHealthDefaultTest {
    private static final ResourceFactory<String, String> WITHOUT_CHECK = new ResourceFactory<>() {
        @Override
        public Class<String> resourceType() {
            return String.class;
        }

        @Override
        public Class<String> configType() {
            return String.class;
        }

        @Override
        public Promise<String> provision(String config) {
            return Promise.success(config);
        }
    };

    @Test
    void health_factoryWithoutCheck_answersNotChecked() {
        var health = WITHOUT_CHECK.health("resource").await(timeSpan(5).seconds()).unwrap();

        assertThat(health).isInstanceOf(ResourceHealth.NotChecked.class);
    }
}
