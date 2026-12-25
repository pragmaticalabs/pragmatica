// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

/// What an [AetherKey.ConsumerGroupKey] may hold: the assignment of a partition, or the tombstone that released it.
public sealed interface ConsumerGroupEntry permits AetherValue.ConsumerGroupValue, AetherValue.ConsumerGroupTombstone {}
