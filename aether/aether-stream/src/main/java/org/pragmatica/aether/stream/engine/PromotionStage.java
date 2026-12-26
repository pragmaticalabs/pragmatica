// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.engine;

import java.util.Set;

import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.FenceTarget;
import org.pragmatica.aether.slice.kvstore.StorageId;


/// The stages of the one promotion pipeline (streams spec 5.1), in order.
public sealed interface PromotionStage {
    /// Fencing the committed `activeOwner`. The stage ends when `prior` confirms the target epoch or its lease has run out by the
    /// fencer's clock; a `prior` that cannot be reached is neither.
    record FencingPriorOwner(FenceTarget prior, long priorExpiresAtMs) implements PromotionStage {
        public static FencingPriorOwner fencingPriorOwner(FenceTarget prior, long priorExpiresAtMs) {
            return new FencingPriorOwner(prior, priorExpiresAtMs);
        }
    }

    /// Probing the in-sync members that can be reached. `liveIsr` selects whom to ask; it never replaces the committed in-sync set.
    record ProbingIsr(Set<StorageId> liveIsr) implements PromotionStage {
        public ProbingIsr {
            liveIsr = Set.copyOf(liveIsr);
        }

        public static ProbingIsr probingIsr(Set<StorageId> liveIsr) {
            return new ProbingIsr(liveIsr);
        }
    }

    /// Copying the best probed log from `donor` up to `targetOffset`.
    record CatchingUpToBestIsr(StorageId donor, long targetOffset) implements PromotionStage {
        public static CatchingUpToBestIsr catchingUpToBestIsr(StorageId donor, long targetOffset) {
            return new CatchingUpToBestIsr(donor, targetOffset);
        }
    }

    /// The epoch start is proposed and its commit is awaited.
    record CommittingEpochStart(long startOffset) implements PromotionStage {
        public static CommittingEpochStart committingEpochStart(long startOffset) {
            return new CommittingEpochStart(startOffset);
        }
    }
}
