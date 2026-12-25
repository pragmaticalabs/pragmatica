// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.stream;

import java.util.List;

import org.pragmatica.aether.slice.kvstore.AetherKey.Streams.PartitionMetaKey;
import org.pragmatica.aether.slice.kvstore.StorageId;


/// What the leader knows of the storages when it decides on partition metadata ([PartitionMetaPlan]). Supplied to [PartitionMetaWriter], which
/// derives none of it. One view does not change its answers: a pass takes one and decides everything by it.
public interface StorageView {
    /// Whether a storage may own a partition.
    enum Eligibility {
        ELIGIBLE,
        /// Positively known to be unfit. Only this verdict takes a partition from its owner.
        NOT_ELIGIBLE,
        /// Nothing is known at the moment, for example because no node answers for the storage. Never a reason to change anything. A storage
        /// whose node is gone for good must not stay here: it must be reported as [#NOT_ELIGIBLE], or its partitions never get another owner.
        /// The supplier of the view decides when.
        UNKNOWN
    }

    Eligibility eligibility(StorageId storage);
    /// The storages the partition may be placed on, the preferred ones first.
    List<StorageId> candidates(PartitionMetaKey partition);
}
