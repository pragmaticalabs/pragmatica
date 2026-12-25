// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.pg.codegen.processor;

import java.util.List;
import java.util.stream.IntStream;
import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.TypeElement;
import javax.lang.model.type.ArrayType;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.TypeKind;
import javax.lang.model.type.TypeMirror;

import org.pragmatica.aether.pg.codegen.BatchedAllRenderer;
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
/// A query result, or a component of a result record, is read by the same parts:
///
/// - The columns of a record component are those above. A query whose result is the composite itself returns unprefixed
///   columns, one per part (`amount`, `currency`).
/// - The value is only ever built by the `lift` of its value object, from all its parts.
/// - A plain `Vo` needs a value in the column of every part which is not an `Option`; otherwise the decode fails.
/// - An `Option<Vo>` is empty when every column is NULL, and a partly NULL composite fails the decode.
/// - `Promise<Option<Vo>>` means there may be no row; a row is read strictly.
/// - `Columns` and its factory must be accessible from the repository's package, where the generated code reads them.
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

        private String columnType() {
            return binding.map(ColumnRepr::pTypeName)
                          .or(typeName);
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
        var oneColumn = binding.isPresent() || isColumnType(type);

        return oneColumn && !QueryAnnotationProcessor.isMarked(component)
               ? Result.success(Part.part(name, boxedName(type), element.isPresent(), binding))
               : Causes.cause(ProcessorError.compositePartUnsupported(name, type.toString(), columnsType)).result();
    }

    private static boolean isColumnType(TypeMirror type) {
        return type instanceof ArrayType array
               ? isColumnArrayElement(array.getComponentType())
               : QueryAnnotationProcessor.isScalarType(type.toString());
    }

    // `byte[]` is one value; any other array is read through a class literal, which only column types have.
    private static boolean isColumnArrayElement(TypeMirror element) {
        return element.getKind() == TypeKind.BYTE || element.getKind() == TypeKind.DECLARED && JavaTypeAccessor.SCALARS.containsKey(element.toString());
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

    /// The fields of a result row the value fills, one per part: named after the record component `target`, or after
    /// the part itself when the value is the whole result. A field is an `Option` when its column may be NULL.
    List<TypeMirrorResolver.FieldInfo> fields(Option<String> target) {
        return parts.stream()
                    .map(part -> field(part, target))
                    .toList();
    }

    private TypeMirrorResolver.FieldInfo field(Part part, Option<String> target) {
        var name = target.map(part::slotName).or(part.name());
        var type = optional || part.optional()
                   ? "org.pragmatica.lang.Option<" + part.typeName() + ">"
                   : part.typeName();

        return TypeMirrorResolver.FieldInfo.fieldInfo(name, type);
    }

    /// The expression reading the value, as a `Result`, from `columns` (one per part, in part order). `columnsFactory`
    /// builds the `Columns` record the value object's `lift` takes, and `field` names the value in failures.
    String readExpr(String field, List<String> columns, BatchedAllRenderer.Factory columnsFactory) {
        var strict = strictExpr(field, columns, columnsFactory);

        return optional
               ? optionalExpr(field, columns, strict)
               : strict;
    }

    private String strictExpr(String field, List<String> columns, BatchedAllRenderer.Factory columnsFactory) {
        var reads = IntStream.range(0,
                                    parts.size())
                             .mapToObj(index -> partRead(parts.get(index),
                                                         columns.get(index)))
                             .toList();
        var all = reads.size() == 1
                  ? reads.getFirst()
                  : "Result.all(" + String.join(", ", reads) + ")";
        var join = columnsFactory.fallible()
                   ? ".flatMap("
                   : ".map(";

        return "RowDecodeError.guard(\"" + field
             + "\", " + all + join + columnsFactory.typeName()
             + "::" + columnsFactory.methodName()
             + ").flatMap(" + voName
             + ".valueMapping().lift()))";
    }

    private String optionalExpr(String field, List<String> columns, String strict) {
        var presences = IntStream.range(0,
                                        parts.size())
                                 .mapToObj(index -> presence(parts.get(index),
                                                             columns.get(index)))
                                 .toList();

        return "RowDecodeError.optionalComposite(\"" + field
             + "\", java.util.List.of(" + String.join(", ", presences)
             + "), () -> " + strict
             + ")";
    }

    private static String presence(Part part, String column) {
        var kind = part.optional()
                   ? "optional"
                   : "required";

        return "RowDecodeError." + kind
             + "(\"" + column
             + "\", row.getOptional(\"" + column
             + "\", " + part.columnType()
             + ".class))";
    }

    private static String partRead(Part part, String column) {
        var binding = part.repr(part.optional());
        var accessor = binding.filter(_ -> part.optional())
                              .map(ColumnRepr::pAccessor)
                              .or(() -> requiredAccessor(part.columnType()));
        var lift = binding.map(ColumnRepr::liftExpr).or("");

        return FactoryGenerator.columnExpr(FactoryGenerator.MapperColumn.mapperColumn(column,
                                                                                      accessor.method(),
                                                                                      part.name(),
                                                                                      accessor.typeArg(),
                                                                                      lift));
    }

    // A string or byte array read of SQL NULL yields an empty value, so a required part is read as an object, which fails.
    private static JavaTypeAccessor.AccessorInfo requiredAccessor(String columnType) {
        var accessor = JavaTypeAccessor.forField(columnType);

        return accessor.method()
                       .equals("getString") || accessor.method()
                                                       .equals("getBytes")
               ? JavaTypeAccessor.AccessorInfo.object(columnType)
               : accessor;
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
