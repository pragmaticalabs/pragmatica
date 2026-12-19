// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.jbct.slice.generator;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

/// [ProvidedTypes] answers for `void`, the primitives and arrays of them from javac's `TypeKind`, and for every class
/// from the one shared platform predicate. The primitive rows pin that no name is missing (`byte`, `short` and `char`
/// were declared as classes while `int` was not, before the list was dropped).
class ProvidedTypesTest {
    @ParameterizedTest
    @ValueSource(strings = {"void",
                            "boolean",
                            "byte",
                            "short",
                            "char",
                            "int",
                            "long",
                            "float",
                            "double",
                            "byte[]",
                            "int[]",
                            "java.lang.String",
                            "java.time.Instant",
                            "java.time.Instant[]",
                            "java.math.BigDecimal",
                            "java.util.Map.Entry"})
    void isProvided_primitiveOrPlatformElement_isTrue(String typeName) {
        assertThat(ProvidedTypes.isProvided(typeName)).as(typeName).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"org.example.app.shared.Money",
                            "org.example.app.shared.Money[]",
                            "org.pragmatica.lang.Unit",
                            "javax.xml.bind.JAXBContext",
                            "Integer",
                            "integer",
                            ""})
    void isProvided_moduleOrFrameworkClass_isFalse(String typeName) {
        assertThat(ProvidedTypes.isProvided(typeName)).as(typeName).isFalse();
    }
}
