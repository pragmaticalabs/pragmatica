// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.pg.codegen.processor;

import javax.annotation.processing.ProcessingEnvironment;
import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.TypeElement;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.TypeMirror;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import org.pragmatica.aether.pg.codegen.NamingConvention;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.serialization.json.codegen.JsonCodecGenerator;

import static org.pragmatica.lang.utils.Causes.cause;


/// The generated JSON codecs of one persistence interface's `@Jsonb` types, in the holder `<Interface>JsonCodecs`
/// beside its factory. The codecs come from the same generator the slice processor uses for route types, with its
/// fixed defaults: a stored document is a durable contract, so no deploy-time JSON option changes its bytes.
final class JsonbCodecs {
    private static final String GENERATED_BY = "pg-codegen";

    private final JsonCodecGenerator generator;
    private final String holderName;
    private final Map<String, CodecField> fields = new LinkedHashMap<>();
    private final Set<String> fieldNames = new HashSet<>();

    /// A factory constant holding the codec of `typeName` (qualified, with its type arguments) under `name`. A
    /// `container` (`List`, `Map`) is looked up by generic type, a record or enum by class.
    record CodecField(String name, String typeName, boolean container) {
        static CodecField codecField(String name, String typeName, boolean container) {
            return new CodecField(name, typeName, container);
        }
    }

    JsonbCodecs(ProcessingEnvironment env, String packageName, String interfaceName) {
        this.generator = new JsonCodecGenerator(env, packageName);
        this.holderName = interfaceName + "JsonCodecs";
    }

    /// The factory constant holding the codec of `type`, or why `type` cannot be stored as a document. Codecs are
    /// keyed by the full generic type, so `List<String>` and `List<Long>` are distinct.
    Result<String> field(TypeMirror type) {
        // What a container holds, and a generic record, are the generator's to refuse, with its reason.
        if (!isDocumentRoot(type)) {
            return cause(type + " is not a record, enum, List or Map with String keys").result();
        }

        var key = sourceName(type);
        var known = fields.get(key);

        if (known != null) {
            return Result.success(known.name());
        }

        return generator.addDocumentRoot(type)
                        .fold(() -> Result.success(register(key,
                                                            (DeclaredType) type)),
                              reason -> cause(reason).result());
    }

    List<CodecField> fields() {
        return List.copyOf(fields.values());
    }

    String holderName() {
        return holderName;
    }

    /// Writes the holder when any `@Jsonb` type was registered.
    Result<Unit> write(TypeElement owner) {
        return fields.isEmpty()
               ? Result.unitResult()
               : generator.write(holderName, GENERATED_BY, owner);
    }

    private String register(String key, DeclaredType type) {
        var base = constantBase(type) + "_JSON";
        var name = base;

        for (var n = 2; !fieldNames.add(name); n++) {
            name = base + n;
        }

        fields.put(key,
                   CodecField.codecField(name, key, isContainer(type.asElement())));

        return name;
    }

    // `LIST_OF_STRING`, `MAP_OF_STRING_AND_LIST_OF_TAG`.
    private static String constantBase(TypeMirror type) {
        var declared = (DeclaredType) type;
        var simple = NamingConvention.toSnakeCase(declared.asElement().getSimpleName().toString()).toUpperCase(Locale.ROOT);
        var arguments = declared.getTypeArguments()
                                .stream()
                                .map(JsonbCodecs::constantBase)
                                .collect(Collectors.joining("_AND_"));

        return arguments.isEmpty()
               ? simple
               : simple + "_OF_" + arguments;
    }

    // The type as the generated source names it; `TypeMirror.toString` may carry type annotations.
    private static String sourceName(TypeMirror type) {
        if (! (type instanceof DeclaredType declared) || !(declared.asElement() instanceof TypeElement element)) {
            return type.toString();
        }

        var name = element.getQualifiedName().toString();

        return declared.getTypeArguments()
                       .isEmpty()
               ? name
               : name + declared.getTypeArguments()
                                .stream()
                                .map(JsonbCodecs::sourceName)
                                .collect(Collectors.joining(", ", "<", ">"));
    }

    private static boolean isDocumentRoot(TypeMirror type) {
        return type instanceof DeclaredType declared && (isRecordOrEnum(declared.asElement()) || isList(declared.asElement()) || isStringKeyedMap(declared));
    }

    /// Whether `element` is a JSON-native container: `List` or `Map`.
    static boolean isContainer(Element element) {
        return isList(element) || isMap(element);
    }

    private static boolean isList(Element element) {
        return element instanceof TypeElement type && type.getQualifiedName()
                                                          .contentEquals("java.util.List");
    }

    private static boolean isMap(Element element) {
        return element instanceof TypeElement type && type.getQualifiedName()
                                                          .contentEquals("java.util.Map");
    }

    // A raw `Map` passes, for the generator to refuse as raw.
    private static boolean isStringKeyedMap(DeclaredType declared) {
        return isMap(declared.asElement()) && (declared.getTypeArguments()
                                                       .isEmpty() || isString(declared.getTypeArguments().getFirst()));
    }

    private static boolean isString(TypeMirror type) {
        return type instanceof DeclaredType declared
               && declared.asElement() instanceof TypeElement element
               && element.getQualifiedName()
                         .contentEquals("java.lang.String");
    }

    private static boolean isRecordOrEnum(Element element) {
        return element.getKind() == ElementKind.RECORD || element.getKind() == ElementKind.ENUM;
    }
}
