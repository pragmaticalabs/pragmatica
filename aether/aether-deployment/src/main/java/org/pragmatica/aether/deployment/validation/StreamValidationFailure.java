// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.validation;

import org.pragmatica.lang.Cause;


/// One semantic failure produced by [StreamResourceValidator].
///
/// Per spec §15.1.2 the on-the-wire transport is a structured triple of `field`/`rule`/`message`
/// — `field` is the offending TOML section (e.g., `[streams.orders]`) or blueprint coordinate
/// pointer, `rule` is a stable machine-readable tag (e.g., `producer-version-must-be-exact`),
/// and `message` is the human-readable diagnostic. Multiple of these are aggregated into a
/// single [StreamValidationFailures] composite.
///
/// #4080: `clientMessage` is the text a client reads. A failure raised by a validator rule carries schema-only text
/// (section and key names, the rule's own wording), so its client text is its message; a failure that reports a held
/// cause derives the client text from that cause's `clientMessage()`, never from its `message()`.
public record StreamValidationFailure(String field, String rule, String message, String clientMessage) implements Cause {
    public static StreamValidationFailure streamValidationFailure(String field, String rule, String message) {
        return new StreamValidationFailure(field, rule, message, message);
    }

    public static StreamValidationFailure streamValidationFailure(String field, String rule, Cause cause) {
        return new StreamValidationFailure(field, rule, cause.message(), cause.clientMessage());
    }

    /// A held cause reported under a prefix both texts carry: the message keeps the cause's `message()`, the client text the
    /// cause's `clientMessage()`. A prefix is schema-only text (an alias the client declared), so it is safe in both.
    public static StreamValidationFailure streamValidationFailure(String field,
                                                                  String rule,
                                                                  String prefix,
                                                                  Cause cause) {
        return new StreamValidationFailure(field, rule, prefix + cause.message(), prefix + cause.clientMessage());
    }
}
