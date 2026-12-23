// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.consensus.rabia;

import org.pragmatica.serialization.Codec;


/// What became of a submission whose slot was decided (#4333): kept by [CommittedBatchLedger] and carried by
/// `BatchCommitted`, so a retry of a committed submission is told the outcome instead of taking a second slot.
@Codec
public enum CommittedOutcome {
    /// The commands were handed to the state machine, once. Their results are not kept, so this does not say what each
    /// command did (a compare-and-set that did not match was applied too).
    APPLIED,
    /// The state machine refused the whole submission (#4334): nothing of it was applied, and the same submission never will be.
    REFUSED,
    /// Wire sentinel (#964): an ordinal this node cannot name decodes here instead of throwing. It never confirms that
    /// the commands were applied. Must stay LAST, as in [StateValue].
    UNKNOWN
}
