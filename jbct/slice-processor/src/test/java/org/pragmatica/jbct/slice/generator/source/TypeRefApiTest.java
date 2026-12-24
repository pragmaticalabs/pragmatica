// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.jbct.slice.generator.source;

import java.lang.reflect.Modifier;
import java.util.Arrays;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;


/// Pins the invariant of [TypeRef] (#3931): text is reachable only by rendering through a [SourceWriter].
class TypeRefApiTest {
    @Test
    void noPublicMethodAnswersText() {
        // Declared here, not inherited: `Object#toString` is public and answers text, `toStringIsNotDeclared` pins that
        // TypeRef does not override it.
        var textual = Arrays.stream(TypeRef.class.getMethods())
                            .filter(m -> m.getDeclaringClass() == TypeRef.class)
                            .filter(m -> String.class.isAssignableFrom(m.getReturnType()) || CharSequence.class.isAssignableFrom(m.getReturnType()))
                            .map(m -> m.getName())
                            .toList();

        assertThat(textual).isEmpty();
    }

    @Test
    void nonPublicMethodsAnsweringTextStayHiddenFromEmitters() {
        var visible = Arrays.stream(TypeRef.class.getDeclaredMethods())
                            .filter(m -> Modifier.isPublic(m.getModifiers()) || Modifier.isProtected(m.getModifiers()))
                            .filter(m -> CharSequence.class.isAssignableFrom(m.getReturnType()))
                            .toList();

        assertThat(visible).isEmpty();
    }

    @Test
    void toStringIsNotDeclared() {
        var declared = Arrays.stream(TypeRef.class.getDeclaredMethods()).anyMatch(m -> m.getName()
                                                                                        .equals("toString") && m.getParameterCount() == 0);

        assertThat(declared).isFalse();
    }

    @Test
    void isFinalAndConstructedOnlyThroughFactories() {
        assertThat(Modifier.isFinal(TypeRef.class.getModifiers())).isTrue();
        assertThat(TypeRef.class.getConstructors()).isEmpty();
    }

    @Test
    void predicatesCompareByQualifiedName() {
        var list = TypeRef.of("java.util.List<java.lang.String>");

        assertThat(list.isSameAs("java.util.List<java.lang.String>")).isTrue();
        assertThat(list.isSameAs("java.util.List")).isFalse();
        assertThat(list.isParameterizationOf(TypeRef.of("java.util.List"))).isTrue();
        assertThat(list.isParameterizationOf(TypeRef.of("java.util.Set"))).isFalse();
    }

    @Test
    void erasureDropsTypeArgumentsAtEveryDepth() {
        assertThat(TypeRef.of("java.util.List<java.lang.String>").erasure()).isEqualTo(TypeRef.of("java.util.List"));
        assertThat(TypeRef.of("java.util.Map<a.B, java.util.List<a.C>>[]").erasure()).isEqualTo(TypeRef.of("java.util.Map[]"));
        assertThat(TypeRef.of("a.B").erasure()).isEqualTo(TypeRef.of("a.B"));
    }

    @Test
    void isArrayFollowsTheBrackets() {
        assertThat(TypeRef.of("a.B[]").isArray()).isTrue();
        assertThat(TypeRef.of("java.util.List<a.B[]>").isArray()).isFalse();
    }

    @Test
    void argumentOfUnwrapsExactlyTheNamedGeneric() {
        var option = TypeRef.of("org.pragmatica.lang.Option<a.B>");

        assertThat(option.argumentOf(TypeRef.of("org.pragmatica.lang.Option")).map(arg -> arg.isSameAs("a.B")).or(false)).isTrue();
        assertThat(option.argumentOf(TypeRef.of("java.util.List")).isPresent()).isFalse();
        assertThat(TypeRef.of("a.B").argumentOf(TypeRef.of("org.pragmatica.lang.Option")).isPresent()).isFalse();
    }

    @Test
    void equalityFollowsTheName() {
        assertThat(TypeRef.of("a.B")).isEqualTo(TypeRef.of("a.B")).hasSameHashCodeAs(TypeRef.of("a.B"));
        assertThat(TypeRef.of("a.B")).isNotEqualTo(TypeRef.of("a.C"));
    }
}
