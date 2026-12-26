// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.cluster.state.kvstore;

import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;


/// Marker for a value whose every replacement is a legal STEP of the value it replaces, and whose removal is legal only in a quiescent state,
/// both decided inside the Rabia applier ([KVStore]) — #3413 P5c (rulings G10, G32).
///
/// A [KVCommand.LeaderTransaction] mutation whose new value is `TransitionFenced` is refused when [#admitsFrom], given the committed value
/// or none, says the step is illegal (G36: a first write is a step from the empty value, so it is judged too); a removal of a committed
/// `TransitionFenced` value is refused when [#admitsRemoval] says it is not. The decision is a pure function of the committed value and the
/// incoming one, so every replica refuses identically and a refused transaction applies none of its mutations. The one write judged by
/// [#restoreRefusal] instead is a restore's, into an absent key: normally a first write must be a legal beginning, under the restore
/// authority a legal state.
///
/// **Why the substrate and not the writer:** the single transition function the writer calls is a convention; a writer that skips it, or a
/// future second writer, commits whatever it proposes. The applier is the one place every committed ledger passes.
///
/// Limits: the arm reads only the two values, so it cannot check evidence that is not committed (a pong, an attestation). Snapshot restore
/// bypasses it, as it does every other fence. Same detection caveat as [CommunityFenced]: a refused plain `Put` mutates nothing and emits NO
/// notification.
public interface TransitionFenced {
    /// True iff replacing `committed` (the committed value, none when nothing is committed) with this value is a legal step.
    boolean admitsFrom(Option<Object> committed);
    /// True iff this committed value may be removed.
    boolean admitsRemoval();
    /// Why this value is no legal state, by name; none when it is one, and then the restore may install it into an absent key although it is no
    /// legal first write ([#admitsFrom] of none). Asked only of a transaction that witnesses the committed [RestoreAuthority] while that decision
    /// admits restore writes; every other fence still judges the write, and a value refused here keeps the first-write rule. A pure function of
    /// this value. Abstract, so that every fenced type decides: a rule stricter than the states its steps reach loses backed-up data.
    Option<Cause> restoreRefusal();
}
