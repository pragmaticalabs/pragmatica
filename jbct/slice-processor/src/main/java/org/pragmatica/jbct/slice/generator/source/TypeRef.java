// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.jbct.slice.generator.source;

import javax.lang.model.element.TypeElement;
import javax.lang.model.type.TypeMirror;
import javax.lang.model.util.Elements;

import org.pragmatica.lang.Option;


/// A type named in generated source: a qualified name, possibly generic (`java.util.List<a.B>`) or an array (`a.B[]`).
///
/// The invariant (#3931): the only path from a `TypeRef` to text is rendering inside a [SourceWriter], through its
/// [ImportTracker]. So the class has no public method that answers a `String` or `CharSequence` and does not
/// override `toString`; [TypeRefApiTest] pins that by reflection. Decisions the emitters used to take by comparing
/// type-name strings are the named predicates below, each justified by its call site.
public final class TypeRef {
    private final String name;

    private TypeRef(String name) {
        this.name = name;
    }

    /// A type named by its qualified name, in the forms [ImportTracker#use] accepts: plain, generic, array, primitive.
    public static TypeRef of(String qualifiedName) {
        return new TypeRef(qualifiedName);
    }

    /// A type read from the annotation-processing model; the name is the mirror's own rendering, as before.
    public static TypeRef of(TypeMirror mirror) {
        return new TypeRef(mirror.toString());
    }

    /// True when this type's name is exactly `qualifiedName` (generic arguments included).
    public boolean isSameAs(String qualifiedName) {
        return name.equals(qualifiedName);
    }

    /// True when this is an array type. Site: `CodecOverrideGenerator#hasOnlyProvidedVariants`, which looks a class up
    /// by name, and an array's name names no class.
    public boolean isArray() {
        return name.endsWith("[]");
    }

    /// This type without its type arguments: `java.util.List<java.lang.String>[]` becomes `java.util.List[]`. Site:
    /// `CodecOverrideGenerator`'s sweep, which judges and names a class, and a class literal takes no arguments.
    public TypeRef erasure() {
        var erased = new StringBuilder();
        var depth = 0;

        for (var ch : name.toCharArray()) {
            if (ch == '<') {
                depth++;
            } else if (ch == '>') {
                depth--;
            } else if (depth == 0) {
                erased.append(ch);
            }
        }

        return new TypeRef(erased.toString());
    }

    /// True when this is `raw<...>`, a parameterization of the generic type `raw`.
    public boolean isParameterizationOf(TypeRef raw) {
        return name.startsWith(raw.name + "<");
    }

    /// The argument of `raw<argument>` when this type is exactly that single-argument form.
    public Option<TypeRef> argumentOf(TypeRef raw) {
        var prefix = raw.name + "<";

        return name.startsWith(prefix) && name.endsWith(">")
               ? Option.some(new TypeRef(name.substring(prefix.length(), name.length() - 1)))
               : Option.none();
    }

    /// The declaration of this type in the compilation, when the compiler knows it.
    public Option<TypeElement> declaration(Elements elements) {
        return Option.option(elements.getTypeElement(name));
    }

    String render(ImportTracker tracker) {
        return tracker.use(name);
    }

    String renderQualified() {
        return name;
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof TypeRef that && name.equals(that.name);
    }

    @Override
    public int hashCode() {
        return name.hashCode();
    }
}
