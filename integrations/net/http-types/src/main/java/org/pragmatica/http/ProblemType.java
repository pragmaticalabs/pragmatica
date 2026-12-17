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
package org.pragmatica.http;

import java.net.URI;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;

import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;


/// The one derivation of the RFC 9457 `type` member from the [Cause] that caused the problem (#2791, ruling C-2791-1).
///
/// The type is the URN `PREFIX + kebab(root) + "." + kebab(leaf)`: `root` is the topmost sealed [Cause] interface in the
/// cause's type chain (outside `org.pragmatica.lang`), `leaf` is the cause's own simple name (an enum constant answers
/// its enum's name). For example `urn:pragmatica:problem:user-error.not-found`. Kebab case treats an acronym run as one
/// word and keeps a digit with the word before it (`HTTPError` is `http-error`, `Http2Error` is `http2-error`).
///
/// Every other cause is `about:blank`: no sealed root (an untyped cause, a caught throwable), more than one unrelated
/// sealed root (the name would be a guess), a composite. A cause implementing [ProblemTypeAware] declares its own type
/// instead. An [HttpError] that is neither of those is seen through to its origin, because `status.with(cause)` is how
/// every mapper wraps a cause.
///
/// The derived names are pinned by a golden test: renaming a sealed type or a variant changes the wire value and shows
/// up there as a diff to be accepted on purpose. [#PREFIX] is the one place the URN namespace is written.
public sealed interface ProblemType {
    /// The namespace of every derived problem type.
    String PREFIX = "urn:pragmatica:problem:";

    /// The RFC 9457 default: no further semantics than the status.
    String ABOUT_BLANK = "about:blank";

    /// The problem type of the cause: a declared one, else the derived URN, else `about:blank`.
    ///
    /// @param cause the cause that caused the problem
    /// @return the type URI, never blank
    static String of(Cause cause) {
        return cause instanceof ProblemTypeAware aware
               ? declared(aware)
               : derived(cause);
    }

    private static String declared(ProblemTypeAware aware) {
        return Option.option(aware.problemType())
                     .filter(ProblemType::isAbsoluteUri)
                     .or(ABOUT_BLANK);
    }

    private static boolean isAbsoluteUri(String value) {
        return Option.lift(() -> URI.create(value))
                     .filter(URI::isAbsolute)
                     .isPresent();
    }

    /// The derived URN of a cause class by the same rules [#of(Cause)] applies to an instance, without the instance-only
    /// steps (a declared [ProblemTypeAware] type, the [HttpError] see-through): the URN `PREFIX + kebab(root) + "." +
    /// kebab(leaf)` when the class has exactly one topmost sealed [Cause] root, else `about:blank`. An enum class, or one
    /// of its constants' bodies, answers the enum's own name as the leaf. This is the entry point for an enumeration of
    /// the causes' classes (the golden test), so nothing outside this type re-implements the root and kebab rules.
    ///
    /// @param type the cause class
    /// @return the derived type URI, never blank
    static String derivedFor(Class<? extends Cause> type) {
        return derivedUrn(type).or(ABOUT_BLANK);
    }

    private static String derived(Cause cause) {
        return derivedUrn(cause.getClass()).or(() -> seenThrough(cause));
    }

    private static Option<String> derivedUrn(Class<? extends Cause> type) {
        return sealedRoot(type).map(root -> PREFIX + kebab(root.getSimpleName()) + "." + kebab(leafName(type)));
    }

    private static String leafName(Class<?> type) {
        return Enum.class.isAssignableFrom(type)
               ? declaringEnum(type).getSimpleName()
               : type.getSimpleName();
    }

    // An enum constant with a body is an anonymous subclass of its enum; the enum class itself is its own declaring class
    private static Class<?> declaringEnum(Class<?> type) {
        return type.isEnum()
               ? type
               : type.getSuperclass();
    }

    private static String seenThrough(Cause cause) {
        return cause instanceof HttpError error
               ? error.source()
                      .map(ProblemType::of)
                      .or(ABOUT_BLANK)
               : ABOUT_BLANK;
    }

    private static Option<Class<?>> sealedRoot(Class<?> type) {
        var sealedCauses = closure(type).distinct().filter(ProblemType::isDomainSealedCause).toList();
        var roots = sealedCauses.stream().filter(candidate -> isTopmost(candidate, sealedCauses)).toList();

        return roots.size() == 1
               ? Option.some(roots.getFirst())
               : Option.none();
    }

    private static boolean isDomainSealedCause(Class<?> type) {
        return type.isSealed()
               && Cause.class.isAssignableFrom(type)
               && !type.getName()
                       .startsWith("org.pragmatica.lang.");
    }

    private static boolean isTopmost(Class<?> candidate, List<Class<?>> sealedCauses) {
        return sealedCauses.stream()
                           .noneMatch(other -> other != candidate && other.isAssignableFrom(candidate));
    }

    // Class.getSuperclass() is a JDK reflection boundary that answers null for an interface or Object
    private static Stream<Class<?>> closure(Class<?> type) {
        return Stream.concat(Stream.of(type),
                             Stream.concat(Stream.<Class<?>> ofNullable(type.getSuperclass()),
                                           Arrays.stream(type.getInterfaces()))
                                   .flatMap(ProblemType::closure));
    }

    private static String kebab(String name) {
        return name.replaceAll("([a-z0-9])([A-Z])",
                               "$1-$2")
                   .replaceAll("([A-Z]+)([A-Z][a-z])",
                               "$1-$2")
                   .toLowerCase(Locale.ROOT);
    }

    record unused() implements ProblemType {}
}
