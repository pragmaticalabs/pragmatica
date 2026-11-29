// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.metrics;

import java.util.List;

import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.DrainLedgerKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DrainLedger;
import org.pragmatica.cluster.state.kvstore.KVStore.RevisionedSnapshot;
import org.pragmatica.consensus.drain.DrainView;
import org.pragmatica.lang.Option;

import static org.pragmatica.consensus.drain.DrainView.drainView;
import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;


/// #3413 P10b, INV-L4: the leader stamps a drain view only from a snapshot whose content is exactly the state at its revision
/// (`exact`, r3:189-191). A store that is not exact (after `onPhaseAdopted`) stamps nothing until a commit or an install re-labels it,
/// so a follower keeps the last exact view it holds instead of reading a revision label over content it does not match.
/// An exact snapshot with no ledger row is the empty ledger at that revision.
public interface DrainViewStamp {
    /// The view of `snapshot`, or none when the snapshot is not exact.
    static Option<DrainView> stamp(RevisionedSnapshot<AetherKey, AetherValue> snapshot) {
        return snapshot.exact()
               ? some(viewOf(snapshot))
               : none();
    }

    private static DrainView viewOf(RevisionedSnapshot<AetherKey, AetherValue> snapshot) {
        return Option.option(snapshot.entries().get(DrainLedgerKey.INSTANCE))
                     .filter(DrainLedger.class::isInstance)
                     .map(DrainLedger.class::cast)
                     .map(ledger -> drainView(snapshot.revision(),
                                              ledger.queue(),
                                              ledger.ends()))
                     .or(() -> drainView(snapshot.revision(),
                                         List.of(),
                                         List.of()));
    }

    record unused() implements DrainViewStamp {}
}
