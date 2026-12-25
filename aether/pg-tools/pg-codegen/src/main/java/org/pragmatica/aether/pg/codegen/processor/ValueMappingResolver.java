// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.pg.codegen.processor;

import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.TypeElement;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.TypeMirror;

import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;


/// Discovers the `ValueMapping` descriptor a value object declares, via the reflection-free
/// convention that the value object exposes a `public static ValueMapping<Self, P> valueMapping()`
/// method. The processor never invokes the method; it reads the declared return type at compile time
/// to learn the primitive column representation `P`, then generates code that calls
/// `Vo.valueMapping()` at runtime.
///
/// Because the convention is a single conventionally-named static method, a value object can carry
/// at most one `ValueMapping` — two descriptors for one value object is a compiler error by
/// construction (Java forbids two static methods with the same signature), so no ambiguity check is
/// required.
@Contract
public final class ValueMappingResolver {
    private ValueMappingResolver() {}

    /// The `P` (primitive column) side of a discovered `ValueMapping<Vo, P>`, plus the value
    /// object's simple name used to reference `Vo.valueMapping()` in generated code.
    public record Binding(String voSimpleName, String pTypeName) implements ColumnRepr {
        /// Bind expression: lower the value object to its column value (total, cannot fail).
        @Override
        public String lowerExpr(String valueExpr) {
            return voSimpleName + ".valueMapping().lower().apply(" + valueExpr + ")";
        }

        /// The `lift` function reference used inside a row decode's `flatMap`.
        @Override
        public String liftExpr() {
            return voSimpleName + ".valueMapping().lift()";
        }

        /// Row accessor (method + class-literal type argument) for reading `P` from a row.
        @Override
        public JavaTypeAccessor.AccessorInfo pAccessor() {
            return JavaTypeAccessor.forField(pTypeName);
        }
    }

    /// The declaration `ValueMapping<vo, columnSide>` a value object carries.
    record Descriptor(TypeElement vo, TypeMirror columnSide) {
        static Descriptor descriptor(TypeElement vo, TypeMirror columnSide) {
            return new Descriptor(vo, columnSide);
        }

        /// Whether the value object is stored in several columns: its column side is a record of columns. A record that is
        /// itself a column type (`JsonText`) is one column.
        boolean isComposite() {
            return columnSide instanceof DeclaredType declared
                   && declared.asElement()
                              .getKind() == ElementKind.RECORD
                   && !JavaTypeAccessor.SCALARS.containsKey(columnSide.toString());
        }

        /// The binding of a value object stored in one column, naming it `voName` in generated code.
        Binding binding(String voName) {
            return new Binding(voName, columnSide.toString());
        }
    }

    /// Returns the `ValueMapping` binding for the given type, or empty when the type declares no
    /// conforming `static valueMapping()` method or is stored in several columns (`CompositeMapping`).
    public static Option<Binding> resolve(TypeMirror type) {
        return descriptor(type).filter(descriptor -> !descriptor.isComposite())
                         .map(descriptor -> descriptor.binding(descriptor.vo().getSimpleName().toString()));
    }

    /// The `ValueMapping` declaration of the given type, whether it is stored in one column or in several.
    static Option<Descriptor> descriptor(TypeMirror type) {
        if (! (type instanceof DeclaredType declaredType)) {
            return Option.empty();
        }

        if (! (declaredType.asElement() instanceof TypeElement voType)) {
            return Option.empty();
        }

        for (var enclosed : voType.getEnclosedElements()) {
            if (enclosed.getKind() != ElementKind.METHOD) {
                continue;
            }

            var descriptor = descriptorFor(voType, (ExecutableElement) enclosed);

            if (descriptor.isPresent()) {
                return descriptor;
            }
        }

        return Option.empty();
    }

    private static Option<Descriptor> descriptorFor(TypeElement voType, ExecutableElement method) {
        if (!method.getSimpleName().contentEquals("valueMapping") || !method.getModifiers().contains(Modifier.STATIC) || !method.getParameters()
                                                                                                                                .isEmpty()) {
            return Option.empty();
        }

        if (! (method.getReturnType() instanceof DeclaredType returnType) || !returnType.asElement()
                                                                                        .getSimpleName()
                                                                                        .contentEquals("ValueMapping")) {
            return Option.empty();
        }

        var typeArgs = returnType.getTypeArguments();

        if (typeArgs.size() != 2) {
            return Option.empty();
        }

        return Option.present(Descriptor.descriptor(voType, typeArgs.get(1)));
    }
}
