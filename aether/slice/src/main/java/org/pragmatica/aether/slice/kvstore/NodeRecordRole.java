// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

import org.pragmatica.serialization.Codec;


/// The role a node record is for: `CORE` in core KV, `WORKER` in a governor's log (membership §7.2).
///
/// A slice-local enum because `NodeRole`, which also has `SPOT`, lives in `aether-config`, and `aether-config` depends on
/// `aether/slice`: the same boundary [AetherValue.TopologyEntry] keeps by carrying its role as a `String`. The deployment
/// layer converts `NodeRole.CORE` and `NodeRole.WORKER` at its boundary.
@Codec
public enum NodeRecordRole {
    CORE,
    WORKER,
    /// Wire sentinel required of every `@Codec` enum; not a role a record holds.
    UNKNOWN
}
