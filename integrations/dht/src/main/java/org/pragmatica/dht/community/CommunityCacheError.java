// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.dht.community;

import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Functions.Fn2;
import org.pragmatica.lang.utils.Causes;


/// Why a [CommunityCache] refused to be built or refused a put. The cache is best effort (a refusal is a future miss, never
/// a wrong answer), but the caller still learns that the value was not kept.
public sealed interface CommunityCacheError extends Cause {
    /// The byte cap is not positive.
    record InvalidCapacity(long maxBytes, String message) implements CommunityCacheError {
        public static final Fn1<InvalidCapacity, Long> FACTORY = Causes.forOneValue("Community cache byte cap must be positive, got %s",
                                                                                    InvalidCapacity::new);

        public static InvalidCapacity invalidCapacity(long maxBytes) {
            return FACTORY.apply(maxBytes);
        }
    }

    /// The time to live is not positive: an entry that is expired when it is stored is not an entry.
    record InvalidTtl(long ttlMillis, String message) implements CommunityCacheError {
        public static final Fn1<InvalidTtl, Long> FACTORY = Causes.forOneValue("Community cache time to live must be positive, got %s ms",
                                                                               InvalidTtl::new);

        public static InvalidTtl invalidTtl(long ttlMillis) {
            return FACTORY.apply(ttlMillis);
        }
    }

    /// The value alone is larger than the byte cap, so no eviction could make room for it.
    record TooLarge(long size, long maxBytes, String message) implements CommunityCacheError {
        public static final Fn2<TooLarge, Long, Long> FACTORY = Causes.forTwoValues("Value of %s bytes exceeds the community cache byte cap of %s",
                                                                                    TooLarge::new);

        public static TooLarge tooLarge(long size, long maxBytes) {
            return FACTORY.apply(size, maxBytes);
        }
    }
}
