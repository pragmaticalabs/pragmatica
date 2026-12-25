// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.consensus;

import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.utility.ULID;


/// Why a [StateMachine] refused a whole committed submission: that decision applied nothing (#4334). An earlier decision of the same id can
/// still have applied, when a majority of voters lacked its ledger entry and the id was decided again. The slot is consumed, and every replica
/// refuses alike, so the refusal is kept as the submission's outcome and reaches every caller that submitted it. Terminal: the same submission
/// is refused again, so the caller reads again, decides again and submits anew.
///
/// A core also answers a forwarded submission with one when it did not submit it at all, because it was decided under another cluster
/// incarnation; the caller's part is the same.
///
/// An implementation is a `@Codec` type: it travels in [org.pragmatica.consensus.rabia.SubmissionOutcome].
public interface SubmissionRefusal extends Cause.Terminal {
    /// A revision of the state machine at or past every write that can have refused the submission: the one after the refused submission's own
    /// slot. A store that holds exactly the state at this revision, or at a later one, has seen what refused it.
    long revision();
    /// The stamp a new submission of the same writes must be above to pass where this one was refused. The submitting node mints above it
    /// from the moment the refusal reaches it ([org.pragmatica.consensus.rabia.SubmissionIds]). None when no stamp decided.
    Option<ULID> stampToPass();
}
