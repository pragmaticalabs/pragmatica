// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.cluster.state.kvstore;

import org.pragmatica.consensus.SubmissionRefusal;
import org.pragmatica.lang.Functions.Fn3;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.serialization.Codec;
import org.pragmatica.utility.ULID;


/// The applier refused a whole submission because its stamp is below the stamp recorded for a key it writes (#4334): that decision applied
/// nothing. An earlier decision of the same id can still have applied: when a majority of voters lacks its ledger entry (restart, snapshot
/// catch-up, 65,536 later committed batches), the id is decided again.
/// `key` is the text of the FIRST refused key in command order (the refusal travels, and a key interface has no codec); `refusingStamp` is the HIGHEST stamp that won over any refused key of the
/// submission, so a submitter that mints above it is not refused again by the next key. Terminal: the same stamp never passes, so the caller
/// reads again and submits a new decision. `refusingStamp` is the encoded [ULID], whose text order is the stamp order. `revision` is the one
/// after the refused batch's own slot, so the read counts only from a store that is exact at it or past it.
@Codec
public record StaleSubmission(String key, String refusingStamp, long revision, String message) implements SubmissionRefusal {
    static final Fn3<StaleSubmission, String, String, Long> FACTORY = Causes.forThreeValues("Submission is older than the committed state of %s (recorded stamp %s, refused at revision %d)",
                                                                                            StaleSubmission::new);

    public static StaleSubmission staleSubmission(StructuredKey key, ULID refusingStamp, long revision) {
        return FACTORY.apply(key.asString(), refusingStamp.encoded(), revision);
    }

    @Override
    public Option<ULID> stampToPass() {
        return ULID.parse(refusingStamp).option();
    }

    /// One refusal for two refused keys: the first key, the higher stamp, the higher revision.
    StaleSubmission joined(StaleSubmission later) {
        var higher = later.refusingStamp.compareTo(refusingStamp) > 0
                     ? later.refusingStamp
                     : refusingStamp;

        return FACTORY.apply(key, higher, Math.max(revision, later.revision));
    }
}
