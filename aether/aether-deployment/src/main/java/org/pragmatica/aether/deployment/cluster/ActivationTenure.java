// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster;

import java.util.concurrent.atomic.AtomicLong;

import org.pragmatica.lang.Contract;


/// The tenure of an activation (#3413): one value that is either 0 (not active) or the epoch of the activation in force. There is no separate
/// "active" flag to read, so no reader can see "active" together with the previous activation's epoch.
///
/// The rule for a reader: a decision reads the tenure ONCE, by [#current], and every later check of that decision is [#holds] of what it
/// captured. A capture of 0 never holds. The only writers are [#begin] and [#end], each one a single write to the [TenureCell]; the sequence
/// of written values is `e1, 0, e2, 0, e3 ...`, every epoch greater than all earlier ones, so a stale holder can never match a later tenure.
///
/// [#begin] and [#end] are serialized by this object's monitor; [#current] and [#holds] take no lock.
final class ActivationTenure {
    /// AT's write seam: the one place its state lives and the only thing a reader of the tenure reads. Holds 0 or the current epoch.
    interface TenureCell {
        long get();

        @Contract
        void set(long value);
    }

    /// The production cell: a volatile long, 0 until the first [#begin].
    record VolatileCell(AtomicLong value) implements TenureCell {
        static VolatileCell volatileCell() {
            return new VolatileCell(new AtomicLong());
        }

        @Override
        public long get() {
            return value.get();
        }

        @Contract
        @Override
        public void set(long next) {
            value.set(next);
        }
    }

    private final TenureCell published;
    private long lastEpoch;

    ActivationTenure(TenureCell published) {
        this.published = published;
    }

    static ActivationTenure activationTenure() {
        return new ActivationTenure(VolatileCell.volatileCell());
    }

    /// Starts a tenure: one write of an epoch never published before, returned. A no-op returning 0 while a tenure is in force.
    synchronized long begin() {
        if (published.get() != 0) {
            return 0;
        }

        lastEpoch++;
        published.set(lastEpoch);

        return lastEpoch;
    }

    /// Ends the tenure: one write of 0. Returns whether a tenure was in force.
    synchronized boolean end() {
        if (published.get() == 0) {
            return false;
        }

        published.set(0);

        return true;
    }

    /// The epoch in force, or 0 when no tenure is. One volatile read, no lock.
    long current() {
        return published.get();
    }

    /// Whether the tenure `epoch` is still the one in force. One read; a captured 0 never holds.
    boolean holds(long epoch) {
        return epoch != 0 && published.get() == epoch;
    }
}
