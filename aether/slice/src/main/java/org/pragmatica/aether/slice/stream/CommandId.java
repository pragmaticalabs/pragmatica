// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.stream;

import java.util.regex.Pattern;

import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Verify;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.serialization.Codec;


/// The caller-chosen idempotency key of a stream command (streams spec 3.1): non-blank, at most 128 characters, all of
/// them ASCII. The ONE enforcer is the canonical constructor, for the reason [OwnerEpoch] gives (the generated codec
/// decodes through it); [#commandId] reports the same checks as a typed [Cause].
@Codec
public record CommandId(String value) {
    private static final int MAX_LENGTH = 128;
    private static final Pattern ASCII = Pattern.compile("\\p{ASCII}+");
    private static final Cause BLANK = Causes.cause("Command id must not be blank");
    private static final Cause TOO_LONG = Causes.cause("Command id must be at most " + MAX_LENGTH + " characters");
    private static final Cause NOT_ASCII = Causes.cause("Command id must be ASCII");

    /// Refuses at the codec decode path as well: the canonical constructor is the one enforcer (see the type).
    public CommandId {
        value = checked(value).fold(CommandId::refuse, text -> text);
    }

    public static Result<CommandId> commandId(String value) {
        return checked(value).map(CommandId::new);
    }

    private static Result<String> checked(String value) {
        return Verify.ensure(value, Verify.Is::notBlank, BLANK)
                     .flatMap(text -> Verify.ensure(text, Verify.Is::lenBetween, 1, MAX_LENGTH, TOO_LONG))
                     .flatMap(text -> Verify.ensure(text, Verify.Is::matches, ASCII, NOT_ASCII));
    }

    @SuppressWarnings("JBCT-EX-01")
    private static String refuse(Cause cause) {
        throw new IllegalArgumentException(cause.message());
    }
}
