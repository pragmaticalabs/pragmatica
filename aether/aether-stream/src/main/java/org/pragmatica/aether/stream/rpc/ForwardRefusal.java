// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.rpc;

import org.pragmatica.aether.slice.kvstore.StorageId;
import org.pragmatica.lang.Option;
import org.pragmatica.serialization.Codec;


/// Why a forwarded request was not served. `ownerHint` names the owner the refusing node knows of, when it knows one.
@Codec
public record ForwardRefusal(Kind kind, String message, Option<StorageId> ownerHint) {
    /// What the sender may do next.
    @Codec
    public enum Kind {
        /// The receiver does not own the partition; nothing was applied.
        NOT_OWNER,
        /// Nothing was applied and the same request may be sent again.
        RETRYABLE,
        /// The request may have been applied: an append may already be in the log.
        OUTCOME_UNKNOWN,
        /// Sending the same request again cannot succeed.
        PERMANENT,
        /// A read starts below the oldest record the serving node retains. Reads only: the reply's `earliestOffset`
        /// says where to resume.
        CURSOR_EXPIRED,
        /// A kind this node does not know, so nothing can be assumed: read it as `OUTCOME_UNKNOWN`. Must stay last.
        UNKNOWN
    }

    public static ForwardRefusal forwardRefusal(Kind kind, String message, Option<StorageId> ownerHint) {
        return new ForwardRefusal(kind, message, ownerHint);
    }
}
