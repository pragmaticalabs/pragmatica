// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.engine;

import java.util.Set;

import org.pragmatica.aether.slice.kvstore.StorageId;
import org.pragmatica.aether.slice.stream.OwnerEpoch;
import org.pragmatica.lang.Option;


/// What an owner knows at one step, as [AckTracker] needs it to decide whether a parked append may resolve.
///
/// `isr` is the in-sync set of the metadata the owner last APPLIED and includes `self`. `fencedAt` is the highest epoch a probe fenced this
/// replica at, none when no probe came. `leaseMarginMs` is the clock-drift and pause allowance the holder gives up at the end of its lease.
public record OwnerView(StorageId self,
                        OwnerEpoch epoch,
                        Option<OwnerEpoch> fencedAt,
                        Set<StorageId> isr,
                        int cf,
                        long durableOffset,
                        long leaseExpiresAtMs,
                        long leaseMarginMs,
                        long nowMs) {
    public OwnerView {
        isr = Set.copyOf(isr);
    }

    public static OwnerView ownerView(StorageId self,
                                      OwnerEpoch epoch,
                                      Option<OwnerEpoch> fencedAt,
                                      Set<StorageId> isr,
                                      int cf,
                                      long durableOffset,
                                      long leaseExpiresAtMs,
                                      long leaseMarginMs,
                                      long nowMs) {
        return new OwnerView(self, epoch, fencedAt, isr, cf, durableOffset, leaseExpiresAtMs, leaseMarginMs, nowMs);
    }

    boolean leaseHeld() {
        return nowMs < leaseExpiresAtMs - leaseMarginMs;
    }

    boolean unfenced() {
        return fencedAt.filter(fence -> fence.compareTo(epoch) > 0)
                       .isEmpty();
    }
}
