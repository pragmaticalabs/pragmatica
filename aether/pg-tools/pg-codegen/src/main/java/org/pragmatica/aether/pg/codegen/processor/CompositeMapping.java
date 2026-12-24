// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.pg.codegen.processor;

import java.util.List;
import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.TypeElement;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.TypeMirror;

import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.utils.Causes;


/// A value object stored in several columns. Its descriptor is `static ValueMapping<Vo, Columns> valueMapping()`, where
/// `Columns` is a record with one component per column. The rules:
///
/// - The components of `Columns` are the parts, in order. Each part fills one column.
/// - A part is a plain column type, a value object stored in one column, or an `Option` of either. A part that is itself
///   stored in several columns, or is a JSON document, is a compile error.
/// - A composite named `price` with a part `amount` has the placeholder `priceAmount` and the column `price_amount`. This
///   holds for a record component, a `@Query` parameter and an `insert` parameter alike.
/// - A placeholder is always one value: `:price` is a compile error that lists the placeholders of the parts, and a part that
///   the query leaves out is an unused parameter, so a value is never stored without its other parts.
/// - Two values for one placeholder or for one column are a compile error.
/// - Each part is bound by lowering the value object and reading the part. Lowering runs once per part; it is total.
/// - An empty `Option<Vo>` binds NULL to every part. If every part were an `Option`, such NULLs could also be a present
///   value with all parts empty, so `Option<Vo>` of that shape is a compile error. A plain `Vo` of that shape is fine.
/// - A `@Jsonb` marker comes first: a marked value object is one document in one column.
/// - A composite is not a condition of a derived query (`findByPrice`): several columns have no single comparison.
///
/// Generated code names the value object and its parts by qualified name, since the nested `Columns` records of two value
/// objects share a simple name and could not both be imported.
///
/// @param voName   the qualified name of the value object
/// @param parts    one entry per column
/// @param optional whether the bound value is an `Option` of the value object
record CompositeMapping(String voName, List<Part> parts, boolean optional) {
    // A lambda parameter may not shadow a local, so its name cannot be a Java method parameter's.
    private static final String COMPOSITE = "composite$";

    static CompositeMapping compositeMapping(String voName, List<Part> parts, boolean optional) {
        return new CompositeMapping(voName, List.copyOf(parts), optional);
    }

    /// A component of the `Columns` record: `typeName` is the element type when the part is an `Option`, and `binding` is
    /// present when that type is a value object.
    record Part(String name, String typeName, boolean optional, Option<ColumnRepr> binding) {
        static Part part(String name, String typeName, boolean optional, Option<ColumnRepr> binding) {
            return new Part(name, typeName, optional, binding);
        }

        private Option<ColumnRepr> repr(boolean nullable) {
            return nullable
                   ? Option.some(new ColumnRepr.Nullable(typeName, binding))
                   : binding;
        }

        private String slotName(String target) {
            return target + Character.toUpperCase(name.charAt(0)) + name.substring(1);
        }
    }

    /// Reads the parts off the `Columns` record of `descriptor`, for the parameter or record component `target`; fails with
    /// the compile error of the first rule above the record breaks.
    static Result<CompositeMapping> resolve(ValueMappingResolver.Descriptor descriptor,
                                            String target,
                                            boolean optional) {
        var voName = descriptor.vo().getQualifiedName().toString();

        return parts(((DeclaredType) descriptor.columnSide()).asElement()).filter(Causes.cause(ProcessorError.compositeAlwaysNullable(target,
                                                                                                                                      voName)),
                                                                                  parts -> !optional || !parts.stream()
                                                                                                              .allMatch(Part::optional))
                    .map(parts -> compositeMapping(voName, parts, optional));
    }

    private static Result<List<Part>> parts(Element columns) {
        var columnsType = ((TypeElement) columns).getQualifiedName().toString();
        var components = columns.getEnclosedElements()
                                .stream()
                                .filter(element -> element.getKind() == ElementKind.RECORD_COMPONENT)
                                .toList();

        return components.isEmpty()
               ? Causes.cause(ProcessorError.compositeWithoutColumns(columnsType)).result()
               : Result.allOf(components.stream().map(component -> part(component, columnsType)).toList());
    }

    private static Result<Part> part(Element component, String columnsType) {
        var name = component.getSimpleName().toString();
        var element = QueryAnnotationProcessor.optionElement(component.asType());
        var type = element.or(component.asType());
        var binding = ValueMappingResolver.descriptor(type)
                                          .filter(descriptor -> !descriptor.isComposite())
                                          .map(CompositeMapping::partBinding);
        var oneColumn = binding.isPresent() || QueryAnnotationProcessor.isScalarType(type.toString());

        return oneColumn && !QueryAnnotationProcessor.isMarked(component)
               ? Result.success(Part.part(name, boxedName(type), element.isPresent(), binding))
               : Causes.cause(ProcessorError.compositePartUnsupported(name, type.toString(), columnsType)).result();
    }

    private static ColumnRepr partBinding(ValueMappingResolver.Descriptor descriptor) {
        return descriptor.binding(descriptor.vo().getQualifiedName().toString());
    }

    // An `Option` of the value object reads its primitive parts through a class literal, which must be the boxed one.
    private static String boxedName(TypeMirror type) {
        return type.getKind()
                   .isPrimitive()
               ? JavaTypeAccessor.boxedElement(type.toString())
               : type.toString();
    }

    /// The columns of the value `valueExpr` reads, for the parameter or record component `target`.
    List<ColumnSlot> slots(String target, String valueExpr) {
        return parts.stream()
                    .map(part -> slot(part, target, valueExpr))
                    .toList();
    }

    private ColumnSlot slot(Part part, String target, String valueExpr) {
        return ColumnSlot.columnSlot(part.slotName(target),
                                     part.typeName(),
                                     optional
                                     ? optionalPartExpr(part, valueExpr)
                                     : partExpr(part, valueExpr),
                                     part.repr(optional || part.optional()));
    }

    private String optionalPartExpr(Part part, String valueExpr) {
        var combinator = part.optional()
                         ? ".flatMap("
                         : ".map(";

        return valueExpr + combinator + COMPOSITE + " -> " + partExpr(part, COMPOSITE) + ")";
    }

    private String partExpr(Part part, String valueExpr) {
        return voName + ".valueMapping().lower().apply(" + valueExpr + ")." + part.name() + "()";
    }
}
