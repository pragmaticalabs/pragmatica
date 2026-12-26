// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.stream;

import org.pragmatica.serialization.Codec;


/// The identity of a consumer group (streams spec 3.1, where it is spelled `GroupId`): renamed per C-STR-1 Q5 because
/// `org.pragmatica.aether.artifact.GroupId` exists. It carries no blueprint version: a group, and with it its cursor on
/// each partition, is the same one across the versions of the blueprint that declares it. The spec states no validation
/// for it, so none is added.
@Codec
public record ConsumerGroupId(String namespace, String name) {
    public static ConsumerGroupId consumerGroupId(String namespace, String name) {
        return new ConsumerGroupId(namespace, name);
    }
}
