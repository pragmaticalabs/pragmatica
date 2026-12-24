// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

import org.pragmatica.serialization.Codec;


/// How a node's drain ended, recorded when the node reaches `DEPARTED` (membership §7.2). The three `None` and `Safe`
/// outcomes carry nothing; [AtRisk] carries the reason the data may not be safe.
///
/// A `@Codec` sealed interface of its own, not nested in [AetherValue], for the reason [RouteState] gives.
@Codec
public sealed interface DrainOutcome {
    /// The node was never a member, so there was nothing to drain.
    record NoneNeverJoined() implements DrainOutcome {
        public static NoneNeverJoined noneNeverJoined() {
            return new NoneNeverJoined();
        }
    }

    /// The node failed without a drain order: no planned drain happened.
    record NoneUnplannedFailure() implements DrainOutcome {
        public static NoneUnplannedFailure noneUnplannedFailure() {
            return new NoneUnplannedFailure();
        }
    }

    /// The node halted after its data was safe elsewhere.
    record SafeHalt() implements DrainOutcome {
        public static SafeHalt safeHalt() {
            return new SafeHalt();
        }
    }

    /// The node left while its data may not be safe elsewhere, for `reason`.
    record AtRisk(String reason) implements DrainOutcome {
        public static AtRisk atRisk(String reason) {
            return new AtRisk(reason);
        }
    }
}
