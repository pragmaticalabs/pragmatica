// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.cluster.state.kvstore;

import org.pragmatica.consensus.SubmissionRefusal;
import org.pragmatica.lang.Functions.Fn2;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.serialization.Codec;
import org.pragmatica.utility.ULID;


/// The applier refused a whole submission because its stamp is below the stamp recorded for a key it writes (#4334): nothing of it was
/// applied. `key` is the text of the FIRST refused key in command order (the refusal travels, and a key interface has no codec); `refusingStamp` is the HIGHEST stamp that won over any refused key of the
/// submission, so a submitter that mints above it is not refused again by the next key. Terminal: the same stamp never passes, so the caller
/// reads again and submits a new decision. `refusingStamp` is the encoded [ULID], whose text order is the stamp order.
@Codec
public record StaleSubmission(String key, String refusingStamp, String message) implements SubmissionRefusal {
    static final Fn2<StaleSubmission, String, String> FACTORY = Causes.forTwoValues("Submission is older than the committed state of %s (recorded stamp %s)",
                                                                                    StaleSubmission::new);

    public static StaleSubmission staleSubmission(StructuredKey key, ULID refusingStamp) {
        return FACTORY.apply(key.asString(), refusingStamp.encoded());
    }

    /// One refusal for two refused keys: the first key, the higher stamp.
    StaleSubmission joined(StaleSubmission later) {
        return later.refusingStamp.compareTo(refusingStamp) > 0
               ? FACTORY.apply(key, later.refusingStamp)
               : this;
    }
}
