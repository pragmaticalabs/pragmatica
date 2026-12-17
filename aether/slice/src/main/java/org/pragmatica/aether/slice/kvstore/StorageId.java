// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

import org.pragmatica.serialization.Codec;


/// The stable id of the storage volume a node mounts (membership plan §3 S1; shared with the stream redesign, #3923).
///
/// Opaque to membership: it is carried, compared and committed, never parsed. Wave 1 commits `Option.none()` in a
/// [AetherValue.NodeRecordValue]; #3923 fills the value, and the stream side adopts this type then.
@Codec
public record StorageId(String value) {
    public static StorageId storageId(String value) {
        return new StorageId(value);
    }
}
