// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.jbct.slice.generator;

import java.util.Arrays;
import java.util.Locale;
import java.util.stream.Stream;
import javax.lang.model.type.TypeKind;

import org.pragmatica.jbct.platform.PlatformTypes;
import org.pragmatica.jbct.slice.generator.source.TypeRef;


/// What the slice's runtime provides by itself, so the processor does not declare it in the manifest: `void`, a
/// primitive, or a class of the JDK platform's exported packages. The class half is the one shared predicate
/// [PlatformTypes], the same call the Maven plugin's closure gate makes, so the processor keeps no JDK list.
///
/// The codec sweep does not ask [#isProvided] (C-4029-5b): a platform class is on the runtime's classpath, which says
/// nothing about a codec for it. The sweep reads [RuntimeCodecs] and takes only [#isPrimitiveOrVoid] from here.
///
/// The names `void` and the eight primitives are not classes and no platform module holds them, so the predicate cannot
/// answer for them; they come from javac's own [TypeKind] instead of a list of names kept here. An array type is judged
/// by its element: the brackets are stripped here, the predicate takes class names only.
final class ProvidedTypes {
    private ProvidedTypes() {}

    static boolean isProvided(String typeName) {
        var element = typeName.replace("[]", "");

        return isPrimitiveOrVoid(element) || PlatformTypes.isPlatformClass(element);
    }

    /// The codec sweep's question: `void` or a primitive, whose value crosses the wire as its registered box.
    static boolean isPrimitiveOrVoid(TypeRef type) {
        return primitiveOrVoidNames().anyMatch(type::isSameAs);
    }

    private static boolean isPrimitiveOrVoid(String name) {
        return primitiveOrVoidNames().anyMatch(name::equals);
    }

    private static Stream<String> primitiveOrVoidNames() {
        return Arrays.stream(TypeKind.values())
                     .filter(kind -> kind.isPrimitive() || kind == TypeKind.VOID)
                     .map(kind -> kind.name()
                                      .toLowerCase(Locale.ROOT));
    }
}
