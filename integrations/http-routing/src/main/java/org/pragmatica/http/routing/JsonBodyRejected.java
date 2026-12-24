// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.http.routing;

import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.util.Arrays;
import java.util.stream.Collectors;

import org.pragmatica.lang.Cause;
import org.pragmatica.lang.type.TypeToken;


/// A JSON request body a codec refused, naming the target type. Its message reaches the client as the 400's problem
/// `detail`, so it also states the decoder's finding (offset, missing or refused field, a value object's refusal) as the
/// decoder's own client text, never its `message()`: that is client input diagnostics, not internals. Both the generated
/// codecs and the Jackson path ([JsonCodecAdapter]) answer this one shape, so the same refusal reads the same either way.
/// The decoder's cause still travels as `origin`.
///
/// @param type    the target type's simple name
/// @param origin  the decoder's failure
/// @param message the client-facing text
public record JsonBodyRejected(String type, Cause origin, String message) implements Cause.Wrapped {
    public static JsonBodyRejected jsonBodyRejected(String type, Cause origin) {
        return new JsonBodyRejected(type, origin, "Invalid JSON body for " + type + ": " + origin.clientMessage());
    }

    /// A body refused for the type `token` names: `List<CreateItem>` for a collection body, so the 400 names the element
    /// type as well as the container.
    public static JsonBodyRejected jsonBodyRejected(TypeToken<?> token, Cause origin) {
        return jsonBodyRejected(simpleName(token.token()), origin);
    }

    /// The text is the one stated above over the origin's client text: the wrapper's default, which answers the origin's
    /// text alone when the origin hides something, would drop the type name.
    @Override
    public String clientMessage() {
        return message;
    }

    private static String simpleName(Type type) {
        return type instanceof ParameterizedType parameterized
               ? simpleName(parameterized.getRawType()) + typeArguments(parameterized)
               : lastSegment(type.getTypeName());
    }

    private static String typeArguments(ParameterizedType type) {
        return Arrays.stream(type.getActualTypeArguments())
                     .map(JsonBodyRejected::simpleName)
                     .collect(Collectors.joining(", ", "<", ">"));
    }

    private static String lastSegment(String name) {
        return name.substring(Math.max(name.lastIndexOf('.'), name.lastIndexOf('$')) + 1);
    }
}
