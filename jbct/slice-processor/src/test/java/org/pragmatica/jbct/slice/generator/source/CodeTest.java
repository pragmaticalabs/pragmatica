// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.jbct.slice.generator.source;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.List;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;


class CodeTest {
    private final ImportTracker tracker = new ImportTracker("p.q");

    private String render(Code code) {
        return code.render(tracker);
    }

    @Test
    void typeHoleRendersSimpleNameAndRegistersImport() {
        var text = render(Code.of("new $T()", TypeRef.of("a.b.Foo")));

        assertThat(text).isEqualTo("new Foo()");
        assertThat(tracker.imports()).containsExactly("a.b.Foo");
    }

    @Test
    void typeHoleFallsBackToQualifiedNameOnCollision() {
        var text = render(Code.of("$T $T", TypeRef.of("a.Foo"), TypeRef.of("b.Foo")));

        assertThat(text).isEqualTo("Foo b.Foo");
    }

    @Test
    void typeHoleKeepsGenericAndArrayForms() {
        var text = render(Code.of("$T $T", TypeRef.of("java.util.List<a.B>"), TypeRef.of("a.C[]")));
        // Only the raw type of a generic is registered (ImportTracker#use): its arguments stay as written.
        assertThat(text).isEqualTo("List<a.B> C[]");
        assertThat(tracker.imports()).containsExactly("a.C", "java.util.List");
    }

    @Test
    void qualifiedHoleIsNeverImported() {
        var text = render(Code.of("$Q.none()", TypeRef.of("org.pragmatica.lang.Option")));

        assertThat(text).isEqualTo("org.pragmatica.lang.Option.none()");
        assertThat(tracker.imports()).isEmpty();
    }

    @Test
    void literalHoleIsCopiedVerbatim() {
        assertThat(render(Code.of("x = $L;", "a $T \" b"))).isEqualTo("x = a $T \" b;");
    }

    @Test
    void stringHoleEscapesLikeTheNamingHelper() {
        var raw = "a\"b\\c\nd\re\tf";

        assertThat(render(Code.of("$S", raw))).isEqualTo("\"a\\\"b\\\\c\\nd\\re\\tf\"");
        assertThat(Code.escapeJavaString(raw)).isEqualTo("a\\\"b\\\\c\\nd\\re\\tf");
    }

    @Test
    void stringHoleOfNullIsTheEmptyLiteral() {
        assertThat(render(Code.of("$S", new Object[]{null}))).isEqualTo("\"\"");
    }

    @Test
    void nestedCodeIsRenderedInPlaceThroughTheSameTracker() {
        var inner = Code.of("$T::$L", TypeRef.of("a.Foo"), "make");
        var text = render(Code.of("map($C, $T)", inner, TypeRef.of("a.Foo")));

        assertThat(text).isEqualTo("map(Foo::make, Foo)");
        assertThat(tracker.imports()).containsExactly("a.Foo");
    }

    @Test
    void dollarEscapeProducesOneDollar() {
        assertThat(render(Code.of("a$$b $L", "c"))).isEqualTo("a$b c");
    }

    @Test
    void joinPutsTheSeparatorBetweenPartsOnly() {
        var joined = Code.join(List.of(Code.literal("a"),
                                       Code.of("$T", TypeRef.of("x.Y")),
                                       Code.literal("c")),
                               ",\n  ");

        assertThat(render(joined)).isEqualTo("a,\n  Y,\n  c");
        assertThat(render(Code.join(List.of(), ", "))).isEmpty();
        assertThat(render(Code.join(List.of(Code.literal("only")),
                                    ", "))).isEqualTo("only");
    }

    @Test
    void joinKeepsADollarSeparatorLiteral() {
        assertThat(render(Code.join(List.of(Code.literal("a"), Code.literal("b")),
                                    "$"))).isEqualTo("a$b");
    }

    @Test
    void holesAreRenderedInTemplateOrder() {
        var writer = SourceWriter.sourceWriter(new PrintWriter(new StringWriter()), tracker, 0);

        writer.line("$T $T", TypeRef.of("a.Foo"), TypeRef.of("b.Foo"));
        assertThat(tracker.imports()).containsExactly("a.Foo");
    }

    @Test
    void templateAndArgumentsMustAgree() {
        assertThatThrownBy(() -> Code.of("$T")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Code.of("x", "extra")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Code.of("$T", "not a type")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Code.of("$L", TypeRef.of("a.B"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Code.of("$C", "text")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Code.of("$X", "a")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Code.of("tail$")).isInstanceOf(IllegalArgumentException.class);
    }
}
