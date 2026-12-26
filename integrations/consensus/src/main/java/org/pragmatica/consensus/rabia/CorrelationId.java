/*
 *  Copyright (c) 2020-2025 Sergiy Yevtushenko.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */
package org.pragmatica.consensus.rabia;

import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Verify;
import org.pragmatica.serialization.Codec;
import org.pragmatica.utility.ULID;


/// Correlation identifier for tracking command batches through consensus.
@Codec
public record CorrelationId(String id) {
    private static final String STAMP_PREFIX = "xref-";

    public static Result<CorrelationId> correlationId(String id) {
        return Verify.ensure(id, Verify.Is::notBlank).map(CorrelationId::new);
    }

    /// A new id. Ids minted by one process sort in the order they were minted, also within one millisecond: the
    /// batch id starts with this id, and pending batches are proposed in batch-id order.
    public static CorrelationId randomCorrelationId() {
        return stamped(ULID.monotonicUlid());
    }

    /// The id of the submission stamped `stamp` (#4334). A node mints its stamps in [SubmissionIds].
    static CorrelationId stamped(ULID stamp) {
        return new CorrelationId(STAMP_PREFIX + stamp.encoded());
    }

    /// The stamp in this id; none for an id that was not minted as a submission's.
    public Option<ULID> stamp() {
        return id.startsWith(STAMP_PREFIX)
               ? ULID.parse(id.substring(STAMP_PREFIX.length())).option()
               : Option.none();
    }

    public static CorrelationId emptyCorrelationId() {
        return new CorrelationId("empty");
    }
}
