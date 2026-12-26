// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

import java.util.function.Predicate;
import java.util.stream.Stream;

import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.StreamDefValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.StreamLifecycleState;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;


/// Why a backed-up `StreamDefValue` may not be installed by a restore: each constant is one rule every definition keeps that the steps of
/// `StreamDefValue.admitsFrom` reach. A stream begins active with a positive shape; a step keeps `partitions`, only raises `rf` and `cf`, and never
/// leads to an unknown state. So a value those steps produced is never refused, a tombstoned one included.
enum StreamDefRestoreRefusal implements Cause {
    STATE_UNKNOWN("the lifecycle state is unknown", value -> value.state() == StreamLifecycleState.UNKNOWN),
    PARTITIONS_BELOW_ONE("partitions is below 1", value -> value.partitions() < 1),
    RF_BELOW_ONE("rf is below 1", value -> value.rf() < 1),
    CF_BELOW_ONE("cf is below 1", value -> value.cf() < 1);
    private final String message;
    private final Predicate<StreamDefValue> refuses;
    StreamDefRestoreRefusal(String message, Predicate<StreamDefValue> refuses) {
        this.message = message;
        this.refuses = refuses;
    }
    @Override
    public String message() {
        return message;
    }
    /// The first rule a restore of `value` breaks, none when it may be installed.
    static Option<Cause> restoreRefusal(StreamDefValue value) {
        return Option.from(Stream.of(values())
                                 .filter(refusal -> refusal.refuses.test(value))
                                 .map(Cause.class::cast)
                                 .findFirst());
    }
}
