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
package org.pragmatica.serialization.json.codegen;

import javax.lang.model.element.TypeElement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import org.pragmatica.lang.Option;

import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;


/// Emits the source of generated codecs, in one of two layouts.
///
/// A **holder** ([#emit], several roots: a slice's route types) is a public interface with a public nested
/// `<Flat>Json` interface (static `write` and `read`, `CODEC`, the flat name by [JsonNames]) per record or enum, and a `CODECS` map from each
/// record and enum class to its codec. Each distinct `List` or `Set` root gets a nested interface of the same shape
/// too, listed in a `CONTAINERS` map by the root's reflective generic type (what a `TypeToken` of it reports), so
/// a collection route body is decoded by generated code with static element calls instead of a combinator.
///
/// An **entry point** ([#emitEntryPoint], one `@Json` root) is a public final class named after the root
/// (`<Flat>Json`, [JsonNames]) whose public members are the API: `CODEC`, `codec(JsonOptions)` (the same codec under
/// deploy-time options), the `decode` and `encode` shortcuts, `CODECS`, and, for an enum or a value object over a
/// `String`, `KEY` (the type as a map key, for `JsonTypeCodec.mapOf(KEY, values)`). It is also the root's `ServiceLoader`
/// provider (`JsonCodecProvider`, with the public no-argument constructor a class-path provider needs), serving
/// `CODEC` for `JsonCodecs.codecFor`. The code for the root and every record and enum it reaches sits in
/// package-private nested `<Flat>JsonCodec` interfaces, so it is reachable through `CODECS` but is not the surface a
/// caller sees.
///
/// Options never reach the generated code as a parameter: they live in the `JsonReader` and `JsonWriter` a decode or
/// encode is given, and the generated code consults them only on their rare paths (an empty `Option` component, an
/// unknown or repeated key), through reader and writer calls.
///
/// Nested codec names are the reached types' flat names. A flat name is unique within a package only, so types of
/// different packages that share one (`y.Foo` and `z.Foo`) are numbered: names are given the root first (an entry
/// point's root keeps its plain name), then in qualified-name order, and a name already given gets the first free
/// number from 2 (`FooJsonCodec`, `FooJsonCodec2`).
///
/// Either way, every type a codec touches is called through a static method, so call sites stay monomorphic
/// and inline.
///
/// A value object's codec has two forms (owner ruling 2026-10-18): its static `write` and `read` are the bare
/// component, which every generated call site uses, because every call site nests the value; its `writeDocument`
/// and `readDocument` are the object of its one component, the document form its `CODEC` decodes and encodes.
final class JsonCodecEmitter {
    private static final String RT = "org.pragmatica.serialization.json.";
    private static final String SPI = RT + "spi.";
    private static final String HOLDER_SUFFIX = "Json";
    private static final String ENTRY_POINT_SUFFIX = "JsonCodec";

    private final JsonTypeAnalyzer analyzer;
    private final Map<String, Set<String>> requestBound;
    private final boolean unmodifiableContainers;
    private final Map<String, String> names = new HashMap<>();
    private final Set<String> taken = new HashSet<>();

    /// `requestBound` names, per record (by qualified name), the components a route fills from its path or query
    /// (#2957): the record's reader does not require them and skips a body member of the same name unread.
    /// `unmodifiableContainers` wraps every decoded `List`, `Set` and `Map` (stored documents, #3969).
    JsonCodecEmitter(JsonTypeAnalyzer analyzer, Map<String, Set<String>> requestBound, boolean unmodifiableContainers) {
        this.analyzer = analyzer;
        this.requestBound = requestBound;
        this.unmodifiableContainers = unmodifiableContainers;
    }

    /// The holder `holderName`, marked as generated for `generatedFor` (`JsonCodecGenerator.generatedForMarker`).
    String emit(String packageName,
                String holderName,
                String generatedBy,
                String generatedFor,
                List<JsonType> containerRoots) {
        assignNames(none(), HOLDER_SUFFIX);
        var containers = containerNames(containerRoots);
        var out = new ArrayList<String>();

        out.add("package " + packageName + ";");
        out.add("");
        out.add("/// GENERATED by " + generatedBy + ": reflection-free JSON codecs. Do not edit.");
        out.add(JsonCodecGenerator.generatedForMarker(generatedFor));
        out.add("public interface " + holderName + " {");
        out.addAll(codecBlocks());
        containers.forEach((name, root) -> out.addAll(emitContainerRoot(name, root)));
        out.addAll(emitRegistry(""));
        out.add("");
        out.addAll(emitContainers(containers));
        out.add("}");

        return String.join("\n", out) + "\n";
    }

    /// The entry point of `root`, which must be the only root the analyzer was given.
    String emitEntryPoint(String packageName, String holderName, TypeElement root, String generatedBy) {
        assignNames(some(root), ENTRY_POINT_SUFFIX);
        var type = typeName(root);
        var out = new ArrayList<String>();

        out.add("package " + packageName + ";");
        out.add("");
        out.add("/// GENERATED by " + generatedBy + ": the reflection-free JSON codec of `" + type + "`. Do not edit.");
        out.add("///");
        out.add("/// `CODEC` and the `decode` and `encode` shortcuts are the API. `CODECS` lists the codec of `" + root.getSimpleName()
               + "` and of every");
        out.add("/// record and enum it reaches, by class. An instance is the type's ServiceLoader provider, for JsonCodecs.codecFor.");
        out.add("/// The nested interfaces are package-private codec machinery.");
        out.add(JsonCodecGenerator.generatedForMarker(type));
        out.add("public final class " + holderName + " implements " + SPI + "JsonCodecProvider {");
        out.add("    public static final " + RT + "JsonTypeCodec<" + type + "> CODEC = " + codecName(root) + ".CODEC;");
        out.add("");
        out.add("    /// The codec reading and writing under `options`.");
        out.add("    public static " + RT + "JsonTypeCodec<" + type + "> codec(" + RT + "JsonOptions options) {");
        out.add("        return CODEC.withOptions(options);");
        out.add("    }");
        out.add("");
        mapKey(root).onPresent(key -> {
            out.add("    /// The type as a map key, for `JsonTypeCodec.mapOf(KEY, values)`: the generated map code's own key form.");
            out.add("    public static final " + RT
                   + "JsonKeyCodec<" + type
                   + "> KEY = " + RT
                   + "JsonKeyCodec.jsonKeyCodec((out, key) -> " + writeKey(key, "key")
                   + ",");
            out.add("                                                                     in -> " + readKey(key) + ");");
            out.add("");
        });
        out.addAll(emitRegistry("public static final "));
        out.add("");
        out.add("    /// The ServiceLoader's instance; the codec itself is the CODEC constant.");
        out.add("    public " + holderName + "() {}");
        out.add("");
        out.add("    @java.lang.Override");
        out.add("    public java.lang.Class<?> type() {");
        out.add("        return " + type + ".class;");
        out.add("    }");
        out.add("");
        out.add("    @java.lang.Override");
        out.add("    public " + RT + "JsonTypeCodec<?> codec() {");
        out.add("        return CODEC;");
        out.add("    }");
        out.add("");
        out.add("    public static org.pragmatica.lang.Result<" + type + "> decode(byte[] json) {");
        out.add("        return CODEC.decode(json);");
        out.add("    }");
        out.add("");
        out.add("    public static org.pragmatica.lang.Result<" + type + "> decode(java.lang.String json) {");
        out.add("        return CODEC.decode(json);");
        out.add("    }");
        out.add("");
        out.add("    public static byte[] encode(" + type + " value) {");
        out.add("        return CODEC.encode(value);");
        out.add("    }");
        out.add("");
        var blocks = codecBlocks();

        out.addAll(blocks.subList(0, blocks.size() - 1));
        out.add("}");

        return String.join("\n", out) + "\n";
    }

    // One block per enum, then per record, each followed by a blank line.
    private List<String> codecBlocks() {
        var blocks = new ArrayList<List<String>>();

        analyzer.enums().values().forEach(definition -> blocks.add(emitEnum(definition)));
        analyzer.records().values().forEach(definition -> blocks.add(emitRecord(definition)));
        var lines = new ArrayList<String>();

        for (var block : blocks) {
            lines.addAll(block);
            lines.add("");
        }

        return lines;
    }

    // ---- naming --------------------------------------------------------------------------------
    // `first` (an entry point's root) is named before the others, which follow in qualified-name order, so the
    // numbering is stable whatever order the types were reached in.
    private void assignNames(Option<TypeElement> first, String suffix) {
        var elements = new TreeMap<String, TypeElement>();

        analyzer.records()
                .values()
                .forEach(definition -> elements.put(typeName(definition.element()),
                                                    definition.element()));
        analyzer.enums()
                .values()
                .forEach(definition -> elements.put(typeName(definition.element()),
                                                    definition.element()));
        first.onPresent(root -> assignName(root, suffix));
        elements.values().forEach(element -> assignName(element, suffix));
    }

    // The type's flat name (JsonNames, injective within a package), numbered when a type of another package already
    // has it.
    private void assignName(TypeElement element, String suffix) {
        names.computeIfAbsent(typeName(element), _ -> freeName(JsonNames.flatName(element) + suffix));
    }

    private String codecName(TypeElement element) {
        return names.get(element.getQualifiedName().toString());
    }

    private static String typeName(TypeElement element) {
        return element.getQualifiedName()
                      .toString();
    }

    // One name per distinct container root type, in root order; a name no record or enum codec took.
    private Map<String, JsonType> containerNames(List<JsonType> containerRoots) {
        var byType = new LinkedHashMap<String, JsonType>();

        containerRoots.forEach(root -> byType.putIfAbsent(javaType(root), root));
        var named = new LinkedHashMap<String, JsonType>();

        byType.values().forEach(root -> named.put(freeName(containerBase(root)), root));

        return named;
    }

    private static String containerBase(JsonType root) {
        var kind = switch (root) {
            case JsonType.ListOf list when list.set() -> "Set";
            case JsonType.ListOf _ -> "List";
            default -> "Map";
        };

        return kind + "Root" + HOLDER_SUFFIX;
    }

    private String freeName(String base) {
        var name = base;

        for (int i = 2; !taken.add(name); i++) {
            name = base + i;
        }

        return name;
    }

    // ---- container roots -----------------------------------------------------------------------
    // The same write and read code a component of this type gets, as the static methods of its own codec.
    private List<String> emitContainerRoot(String name, JsonType root) {
        var type = javaType(root);
        var lines = new ArrayList<String>();

        lines.add("    interface " + name + " {");
        lines.add("        " + RT
                 + "JsonTypeCodec<" + type
                 + "> CODEC = " + RT
                 + "JsonTypeCodec.jsonTypeCodec(" + name
                 + "::write, " + name
                 + "::read);");
        lines.add("");
        lines.add("        static void write(" + SPI + "JsonWriter out, " + type + " value) {");
        lines.addAll(writeValue(root, "value", "            "));
        lines.add("        }");
        lines.add("");
        lines.add("        static " + type + " read(" + SPI + "JsonReader in) {");
        lines.addAll(readContainerBody(root, "            "));
        lines.add("        }");
        for (var helper : extraHelpers) {
            lines.add("");
            lines.addAll(helper);
        }

        extraHelpers.clear();
        lines.add("    }");
        lines.add("");

        return lines;
    }

    // A holder without a `Map` root (every route holder) keeps the text it has always had.
    private static String rootKinds(Map<String, JsonType> containers) {
        return containers.values()
                         .stream()
                         .anyMatch(JsonType.MapOf.class::isInstance)
               ? "List, Set and Map"
               : "List and Set";
    }

    private List<String> emitContainers(Map<String, JsonType> containers) {
        var entries = new ArrayList<String>();

        containers.forEach((name, root) -> entries.add("java.util.Map.entry(new org.pragmatica.lang.type.TypeToken<" + javaType(root)
                                                      + ">() {}.token(), " + name
                                                      + ".CODEC)"));
        var lines = new ArrayList<String>();

        lines.add("    /// The codec of every " + rootKinds(containers)
                 + " root, by its generic type as a TypeToken of it reports.");
        lines.add("    java.util.Map<java.lang.reflect.Type, " + RT
                 + "JsonTypeCodec<?>> CONTAINERS = java.util.Map.ofEntries(");
        for (int i = 0; i < entries.size(); i++) {
            lines.add("        " + entries.get(i) + (i + 1 < entries.size()
                                                     ? ","
                                                     : ""));
        }

        lines.add("    );");

        return lines;
    }

    // ---- enums ---------------------------------------------------------------------------------
    private List<String> emitEnum(JsonType.EnumDefinition definition) {
        var type = typeName(definition.element());
        var name = codecName(definition.element());
        var constants = String.join(", ",
                                    definition.constants().stream().map(c -> "\"" + c + "\"").toList());
        var read = definition.unknownIndex() >= 0
                   ? "in.readEnumOr(CONSTANTS, " + definition.unknownIndex() + ")"
                   : "in.readEnum(CONSTANTS)";

        return List.of("    interface " + name + " {",
                       "        " + SPI + "FieldNames CONSTANTS = " + SPI + "FieldNames.fieldNames(" + constants + ");",
                       "        " + type + "[] VALUES = " + type + ".values();",
                       "        " + RT
                      + "JsonTypeCodec<" + type
                      + "> CODEC = " + RT
                      + "JsonTypeCodec.jsonTypeCodec(" + name
                      + "::write, " + name
                      + "::read);",
                       "",
                       "        static void write(" + SPI + "JsonWriter out, " + type + " value) {",
                       "            out.writeRaw(CONSTANTS.quoted(value.ordinal()));",
                       "        }",
                       "",
                       "        static " + type + " read(" + SPI + "JsonReader in) {",
                       "            var index = " + read + ";",
                       "            return index < 0",
                       "                   ? null",
                       "                   : VALUES[index];",
                       "        }",
                       "    }");
    }

    // ---- records -------------------------------------------------------------------------------
    private List<String> emitRecord(JsonType.RecordDefinition definition) {
        return definition.isValueObject()
               ? emitValueObject(definition)
               : emitObject(definition);
    }

    // The nested form is the bare component, read through `parse`; the document form is the object a record of the
    // same components gets, decoded through the factory like any record that has one.
    private List<String> emitValueObject(JsonType.RecordDefinition definition) {
        var type = typeName(definition.element());
        var name = codecName(definition.element());
        var component = definition.components().getFirst();
        var lines = new ArrayList<String>();

        lines.add("    interface " + name + " {");
        lines.addAll(objectConstants(definition, requestBound(definition)));
        lines.add("        " + RT
                 + "JsonTypeCodec<" + type
                 + "> CODEC = " + RT
                 + "JsonTypeCodec.jsonTypeCodec(" + name
                 + "::writeDocument, " + name
                 + "::readDocument, " + name
                 + "::write, " + name
                 + "::read);");
        lines.add("");
        lines.add("        /// The nested form: the bare component.");
        lines.add("        static void write(" + SPI + "JsonWriter out, " + type + " value) {");
        lines.addAll(writeValue(component.type(), "value." + component.name() + "()", "            "));
        lines.add("        }");
        lines.add("");
        lines.add("        /// The value object as its factory judges the bare value.");
        lines.add("        static org.pragmatica.lang.Result<" + type + "> parse(" + SPI + "JsonReader in) {");
        lines.add("            return " + type
                 + "." + definition.factoryName()
                 + "(" + readScalar((JsonType.Scalar) component.type())
                 + ");");
        lines.add("        }");
        lines.add("");
        lines.add("        static " + type + " read(" + SPI + "JsonReader in) {");
        lines.add("            return in.accept(parse(in), \"" + definition.element().getSimpleName() + "\");");
        lines.add("        }");
        lines.add("");
        lines.add("        /// The document form: an object of the one component.");
        lines.addAll(objectWriter(definition, "writeDocument"));
        lines.add("");
        lines.addAll(objectReader(definition, "readDocument"));
        lines.add("    }");

        return lines;
    }

    private List<String> emitObject(JsonType.RecordDefinition definition) {
        var type = typeName(definition.element());
        var name = codecName(definition.element());
        var components = definition.components();
        var lines = new ArrayList<String>();

        lines.add("    interface " + name + " {");
        lines.addAll(objectConstants(definition, requestBound(definition)));
        lines.add("        " + RT
                 + "JsonTypeCodec<" + type
                 + "> CODEC = " + RT
                 + "JsonTypeCodec.jsonTypeCodec(" + name
                 + "::write, " + name
                 + "::read);");
        lines.add("");
        lines.addAll(objectWriter(definition, "write"));
        lines.add("");
        lines.addAll(objectReader(definition, "read"));
        for (int i = 0; i < components.size(); i++) {
            var component = components.get(i);

            if (needsHelper(component.type())) {
                lines.add("");
                lines.addAll(readHelper(component, i));
            }
        }
        // Helpers for nested containers, collected while the component helpers above were emitted.
        for (int i = 0; i < extraHelpers.size(); i++) {
            lines.add("");
            lines.addAll(extraHelpers.get(i));
        }

        extraHelpers.clear();
        lines.add("    }");

        return lines;
    }

    // The components of `definition` a route fills from its path or query, none for most records.
    private Set<String> requestBound(JsonType.RecordDefinition definition) {
        return requestBound.getOrDefault(definition.element().getQualifiedName().toString(),
                                         Set.of());
    }

    private static List<String> objectConstants(JsonType.RecordDefinition definition, Set<String> requestBound) {
        var components = definition.components();
        var nameList = String.join(", ",
                                   components.stream().map(c -> "\"" + c.wireName() + "\"").toList());
        var required = 0L;

        for (int i = 0; i < components.size(); i++) {
            if (!isOptionalMember(components.get(i).type()) && !requestBound.contains(components.get(i).name())) {
                required |= 1L << i;
            }
        }

        return List.of("        " + SPI + "FieldNames NAMES = " + SPI + "FieldNames.fieldNames(" + nameList + ");",
                       "        long REQUIRED = " + required + "L;");
    }

    // A member that may be missing: an `Option` reads it as empty, a `Patch` as `Absent`.
    static boolean isOptionalMember(JsonType type) {
        return type instanceof JsonType.OptionalOf || type instanceof JsonType.PatchOf;
    }

    // The object form of a record: one member per component, in declaration order.
    private List<String> objectWriter(JsonType.RecordDefinition definition, String method) {
        var type = typeName(definition.element());
        var components = definition.components();
        var lines = new ArrayList<String>();

        lines.add("        static void " + method + "(" + SPI + "JsonWriter out, " + type + " value) {");
        lines.add("            out.writeByte('{');");
        for (int i = 0; i < components.size(); i++) {
            var component = components.get(i);

            lines.addAll(writeMember(component, i, "            "));
        }

        if (components.isEmpty()) {
            lines.add("            // no components");
        }

        lines.add("            out.writeByte('}');");
        lines.add("        }");

        return lines;
    }

    // Reads the object form; a record with a factory is built through it, every refusal collected by the reader.
    private List<String> objectReader(JsonType.RecordDefinition definition, String method) {
        var type = typeName(definition.element());
        var components = definition.components();
        var bound = requestBound(definition);
        var lines = new ArrayList<String>();

        lines.add("        static " + type + " " + method + "(" + SPI + "JsonReader in) {");
        lines.add("            if (!in.beginObject()) {");
        lines.add("                return null;");
        lines.add("            }");
        for (var component : components) {
            lines.add("            " + localType(component.type())
                     + " f_" + component.name()
                     + " = " + defaultValue(component.type())
                     + ";");
        }

        lines.add("            var seen = 0L;");
        lines.add("            var expected = 0;");
        lines.add("            java.util.Set<java.lang.String> unknown = null;");
        lines.add("            for (var field = in.firstField(NAMES); field != " + SPI
                 + "JsonReader.END_OF_OBJECT; field = in.nextField(NAMES, expected)) {");
        lines.add("                if (field >= 0) {");
        lines.add("                    if ((seen & 1L << field) != 0) {");
        lines.add("                        in.repeatedField(NAMES, field);");
        lines.add("                    }");
        lines.add("                    seen |= 1L << field;");
        lines.add("                    expected = field + 1;");
        lines.add("                }");
        lines.add("                switch (field) {");
        for (int i = 0; i < components.size(); i++) {
            var component = components.get(i);

            lines.add(bound.contains(component.name())
                      ? "                    case " + i + " -> in.skipValue();"
                      : "                    case " + i
                       + " -> f_" + component.name()
                       + " = " + readField(component, i)
                       + ";");
        }

        lines.add("                    default -> unknown = in.skipUnknown(unknown);");
        lines.add("                }");
        lines.add("            }");
        for (int i = 0; i < components.size(); i++) {
            if (components.get(i).type() instanceof JsonType.OptionalOf) {
                lines.add("            if ((seen & " + (1L << i) + "L) == 0) {");
                lines.add("                f_" + components.get(i).name() + " = org.pragmatica.lang.Option.none();");
                lines.add("            }");
            }

            if (components.get(i).type() instanceof JsonType.PatchOf) {
                lines.add("            if ((seen & " + (1L << i) + "L) == 0) {");
                lines.add("                f_" + components.get(i).name() + " = org.pragmatica.lang.Patch.absent();");
                lines.add("            }");
            }
        }

        lines.add("            if ((seen & REQUIRED) != REQUIRED) {");
        lines.add("                in.failMissing(NAMES, seen, REQUIRED);");
        lines.add("            }");
        lines.add("            if (in.hasError()) {");
        lines.add("                return null;");
        lines.add("            }");
        var args = String.join(", ",
                               components.stream().map(c -> "f_" + c.name()).toList());
        // A request-bound component is not in the body, so the factory cannot judge this partial value: the route
        // builds the record again from the request and the body, and validates it then.
        lines.add(definition.factory().isEmpty() || !bound.isEmpty()
                  ? "            return new " + type + "(" + args + ");"
                  : "            return in.accept(" + type
                   + "." + definition.factoryName()
                   + "(" + args
                   + "), \"" + definition.element().getSimpleName()
                   + "\");");
        lines.add("        }");

        return lines;
    }

    // ---- writing -------------------------------------------------------------------------------
    // One member: its pre-encoded name, then its value. An `Option` component writes its name only when present and
    // leaves an empty one to `writeEmpty`, which writes the name and `null`, or nothing when the options exclude empty
    // values: the option is consulted on the empty path alone. A `Patch` component ignores the option: `Absent` is
    // left out (`writeAbsent`) and `Null` is always written.
    private List<String> writeMember(JsonType.Component component, int index, String ind) {
        var name = "NAMES." + (index == 0
                               ? "first"
                               : "next") + "(" + index + ")";
        var expr = "value." + component.name() + "()";

        if (component.type() instanceof JsonType.PatchOf patch) {
            return writePatchMember(patch, name, expr, ind);
        }

        if (! (component.type() instanceof JsonType.OptionalOf optional)) {
            var lines = new ArrayList<String>();

            lines.add(ind + "out.writeRaw(" + name + ");");
            lines.addAll(writeValue(component.type(), expr, ind));

            return lines;
        }

        var boxed = javaType(optional.element());
        var lines = new ArrayList<String>();

        lines.add(ind + "switch (" + expr + ") {");
        lines.add(ind + "    case org.pragmatica.lang.Option.Some<" + boxed + ">(var present) -> {");
        lines.add(ind + "        out.writeRaw(" + name + ");");
        depth++;
        lines.addAll(writeValue(optional.element(), "present", ind + "        "));
        depth--;
        lines.add(ind + "    }");
        lines.add(ind + "    case org.pragmatica.lang.Option.None<" + boxed + "> _ -> out.writeEmpty(" + name + ");");
        lines.add(ind + "}");

        return lines;
    }

    private List<String> writePatchMember(JsonType.PatchOf patch, String name, String expr, String ind) {
        var boxed = javaType(patch.element());
        var lines = new ArrayList<String>();

        lines.add(ind + "switch (" + expr + ") {");
        lines.add(ind + "    case org.pragmatica.lang.Patch.Value<" + boxed + ">(var present) -> {");
        lines.add(ind + "        out.writeRaw(" + name + ");");
        depth++;
        lines.addAll(writeValue(patch.element(), "present", ind + "        "));
        depth--;
        lines.add(ind + "    }");
        lines.add(ind + "    case org.pragmatica.lang.Patch.Null<" + boxed + "> _ -> {");
        lines.add(ind + "        out.writeRaw(" + name + ");");
        lines.add(ind + "        out.writeNull();");
        lines.add(ind + "    }");
        lines.add(ind + "    case org.pragmatica.lang.Patch.Absent<" + boxed + "> _ -> out.writeAbsent();");
        lines.add(ind + "}");

        return lines;
    }

    private List<String> writeValue(JsonType type, String expr, String ind) {
        return switch (type) {
            case JsonType.Scalar scalar -> List.of(ind + writeScalar(scalar, expr) + ";");
            case JsonType.EnumRef ref -> List.of(ind + codecName(ref.element()) + ".write(out, " + expr + ");");
            case JsonType.RecordRef ref -> List.of(ind + codecName(ref.element()) + ".write(out, " + expr + ");");
            case JsonType.OptionalOf optional -> writeOptional(optional, expr, ind);
            case JsonType.PatchOf _ -> throw new IllegalStateException("a Patch is written only as a member: " + type);
            case JsonType.ListOf list -> writeList(list, expr, ind);
            case JsonType.MapOf map -> writeMap(map, expr, ind);
        };
    }

    private static String writeScalar(JsonType.Scalar scalar, String expr) {
        return switch (scalar.kind()) {
            case INT -> "out.writeInt(" + expr + ")";
            case LONG -> "out.writeLong(" + expr + ")";
            case DOUBLE -> "out.writeDouble(" + expr + ")";
            case BOOLEAN -> "out.writeBoolean(" + expr + ")";
            case STRING -> "out.writeString(" + expr + ")";
            case DECIMAL -> "out.writeDecimal(" + expr + ")";
            case INSTANT -> "out.writeInstant(" + expr + ")";
            case UUID -> "out.writeUuid(" + expr + ")";
            case LOCAL_DATE -> "out.writeLocalDate(" + expr + ")";
            case CURRENCY -> "out.writeAsciiString(" + expr + ".getCurrencyCode())";
        };
    }

    private int depth;

    private String local(String base) {
        return base + (depth == 0
                       ? ""
                       : String.valueOf(depth));
    }

    private List<String> writeOptional(JsonType.OptionalOf optional, String expr, String ind) {
        var boxed = javaType(optional.element());
        var present = local("present");
        var lines = new ArrayList<String>();

        lines.add(ind + "switch (" + expr + ") {");
        lines.add(ind + "    case org.pragmatica.lang.Option.Some<" + boxed + ">(var " + present + ") -> {");
        depth++;
        lines.addAll(writeValue(optional.element(), present, ind + "        "));
        depth--;
        lines.add(ind + "    }");
        lines.add(ind + "    case org.pragmatica.lang.Option.None<" + boxed + "> _ -> out.writeNull();");
        lines.add(ind + "}");

        return lines;
    }

    private List<String> writeList(JsonType.ListOf list, String expr, String ind) {
        var lines = new ArrayList<String>();
        var element = local("element");
        var first = local("first");

        lines.add(ind + "out.writeByte('[');");
        lines.add(ind + "var " + first + " = true;");
        lines.add(ind + "for (var " + element + " : " + expr + ") {");
        lines.add(ind + "    if (!" + first + ") {");
        lines.add(ind + "        out.writeByte(',');");
        lines.add(ind + "    }");
        lines.add(ind + "    " + first + " = false;");
        depth++;
        lines.addAll(writeValue(list.element(), element, ind + "    "));
        depth--;
        lines.add(ind + "}");
        lines.add(ind + "out.writeByte(']');");

        return wrapBlock(lines, ind);
    }

    private List<String> writeMap(JsonType.MapOf map, String expr, String ind) {
        var lines = new ArrayList<String>();
        var entry = local("entry");
        var first = local("first");

        lines.add(ind + "out.writeByte('{');");
        lines.add(ind + "var " + first + " = true;");
        lines.add(ind + "for (var " + entry + " : " + expr + ".entrySet()) {");
        lines.add(ind + "    if (!" + first + ") {");
        lines.add(ind + "        out.writeByte(',');");
        lines.add(ind + "    }");
        lines.add(ind + "    " + first + " = false;");
        lines.add(ind + "    " + writeKey(map.key(), entry + ".getKey()") + ";");
        lines.add(ind + "    out.writeByte(':');");
        depth++;
        lines.addAll(writeValue(map.value(), entry + ".getValue()", ind + "    "));
        depth--;
        lines.add(ind + "}");
        lines.add(ind + "out.writeByte('}');");

        return wrapBlock(lines, ind);
    }

    // A block keeps loop locals from colliding with a sibling field's loop in the same method.
    private static List<String> wrapBlock(List<String> lines, String ind) {
        var wrapped = new ArrayList<String>();

        wrapped.add(ind + "{");
        lines.forEach(line -> wrapped.add("    " + line));
        wrapped.add(ind + "}");

        return wrapped;
    }

    // The root as a map key, when the generator accepts it as one: an enum, or a value object over a String.
    private Option<JsonType> mapKey(TypeElement root) {
        if (root.getKind() == javax.lang.model.element.ElementKind.ENUM) {
            return some(new JsonType.EnumRef(root));
        }

        return Option.option(analyzer.records().get(typeName(root)))
                     .filter(JsonType.RecordDefinition::isValueObject)
                     .filter(definition -> definition.components()
                                                     .stream()
                                                     .anyMatch(component -> component.type() instanceof JsonType.Scalar scalar && scalar.kind() == JsonType.ScalarKind.STRING))
                     .map(_ -> new JsonType.RecordRef(root));
    }

    private String writeKey(JsonType key, String expr) {
        return switch (key) {
            case JsonType.EnumRef ref -> "out.writeRaw(" + codecName(ref.element()) + ".CONSTANTS.quoted(" + expr + ".ordinal()))";
            case JsonType.RecordRef ref -> "out.writeString(" + expr + "." + analyzer.records().get(typeName(ref.element())).components().getFirst().name() + "())";
            default -> "out.writeString(" + expr + ")";
        };
    }

    // ---- reading -------------------------------------------------------------------------------
    private String readField(JsonType.Component component, int index) {
        var type = component.type();

        if (needsHelper(type)) {
            return "read_" + component.name() + "(in)";
        }

        if (type instanceof JsonType.RecordRef ref && isValueObject(ref)) {
            return "in.accept(" + codecName(ref.element()) + ".parse(in), NAMES, " + index + ")";
        }

        return readValue(type);
    }

    private String readValue(JsonType type) {
        return switch (type) {
            case JsonType.Scalar scalar -> readScalar(scalar);
            case JsonType.EnumRef ref -> codecName(ref.element()) + ".read(in)";
            case JsonType.RecordRef ref -> codecName(ref.element()) + ".read(in)";
            default -> throw new IllegalStateException("container read is emitted as a helper: " + type);
        };
    }

    private static String readScalar(JsonType.Scalar scalar) {
        return switch (scalar.kind()) {
            case INT -> "in.readInt()";
            case LONG -> "in.readLong()";
            case DOUBLE -> "in.readDouble()";
            case BOOLEAN -> "in.readBoolean()";
            case STRING -> "in.readString()";
            case DECIMAL -> "in.readDecimal()";
            case INSTANT -> "in.readInstant()";
            case UUID -> "in.readUuid()";
            case LOCAL_DATE -> "in.readLocalDate()";
            case CURRENCY -> "in.readCurrency()";
        };
    }

    private static boolean needsHelper(JsonType type) {
        return type instanceof JsonType.OptionalOf || type instanceof JsonType.PatchOf || type instanceof JsonType.ListOf || type instanceof JsonType.MapOf;
    }

    private boolean isValueObject(JsonType.RecordRef ref) {
        return analyzer.records()
                       .get(typeName(ref.element()))
                       .isValueObject();
    }

    private List<String> readHelper(JsonType.Component component, int index) {
        var lines = new ArrayList<String>();

        lines.add("        private static " + javaType(component.type())
                 + " read_" + component.name()
                 + "(" + SPI
                 + "JsonReader in) {");
        lines.addAll(readContainerBody(component.type(), "            "));
        lines.add("        }");

        return lines;
    }

    // Statements that read one value of a container type and `return` it.
    private List<String> readContainerBody(JsonType type, String ind) {
        return switch (type) {
            case JsonType.OptionalOf optional -> List.of(ind + "return in.isNull()",
                                                         ind + "       ? org.pragmatica.lang.Option.none()",
                                                         ind + "       : org.pragmatica.lang.Option.some(" + readElement(optional.element()) + ");");
            // Reached only for a present member: a missing one is set to `Absent` after the member loop.
            case JsonType.PatchOf patch -> List.of(ind + "return in.isNull()",
                                                   ind + "       ? org.pragmatica.lang.Patch.nullValue()",
                                                   ind + "       : org.pragmatica.lang.Patch.value(" + readElement(patch.element()) + ");");
            case JsonType.ListOf list -> {
                var impl = list.set()
                           ? "java.util.LinkedHashSet"
                           : "java.util.ArrayList";

                yield List.of(ind + "var values = new " + impl + "<" + javaType(list.element()) + ">();",
                              ind + "if (in.beginArray()) {",
                              ind + "    for (var more = in.firstElement(); more; more = in.nextElement()) {",
                              ind + "        values.add(" + readElement(list.element()) + ");",
                              ind + "    }",
                              ind + "}",
                              ind + "return " + decoded(list.set()
                                                        ? "unmodifiableSet"
                                                        : "unmodifiableList") + ";");
            }
            case JsonType.MapOf map -> List.of(ind + "var values = new java.util.LinkedHashMap<" + javaType(map.key()) + ", " + javaType(map.value()) + ">();",
                                               ind + "if (in.beginObject()) {",
                                               ind + "    for (var more = in.firstEntry(); more; more = in.nextEntry()) {",
                                               ind + "        if (values.put(" + readKey(map.key()) + ", " + readElement(map.value()) + ") != null) {",
                                               ind + "            in.repeatedKey();",
                                               ind + "        }",
                                               ind + "    }",
                                               ind + "}",
                                               ind + "return " + decoded("unmodifiableMap") + ";");
            default -> List.of(ind + "return " + readValue(type) + ";");
        };
    }

    // The `values` local of a container reader, wrapped by `wrapper` when containers must be unmodifiable.
    private String decoded(String wrapper) {
        return unmodifiableContainers
               ? "java.util.Collections." + wrapper + "(values)"
               : "values";
    }

    // An element of a container: nested containers go through a lambda-free inline helper chain.
    private String readElement(JsonType type) {
        if (type instanceof JsonType.RecordRef ref && isValueObject(ref)) {
            return codecName(ref.element()) + ".read(in)";
        }

        if (needsHelper(type)) {
            return nestedHelper(type);
        }

        return readValue(type);
    }

    private final List<List<String>> extraHelpers = new ArrayList<>();
    private int helperCount;

    // Nested containers (List<List<X>>, Map<String, Option<Y>>) get their own private static method. Every
    // name derived from a component starts with `read_` or `f_`, so `readNested<N>` cannot meet one.
    private String nestedHelper(JsonType type) {
        var name = "readNested" + helperCount++;
        var lines = new ArrayList<String>();

        lines.add("        private static " + javaType(type) + " " + name + "(" + SPI + "JsonReader in) {");
        lines.addAll(readContainerBody(type, "            "));
        lines.add("        }");
        extraHelpers.add(lines);

        return name + "(in)";
    }

    private String readKey(JsonType key) {
        return switch (key) {
            case JsonType.EnumRef ref -> codecName(ref.element()) + ".VALUES[Math.max(0, in.readEnumKey(" + codecName(ref.element()) + ".CONSTANTS))]";
            case JsonType.RecordRef ref -> "in.accept(" + typeName(ref.element()) + "." + analyzer.records().get(typeName(ref.element())).factoryName() + "(in.readKey()), \"" + ref.element().getSimpleName() + "\")";
            default -> "in.readKey()";
        };
    }

    // ---- types ---------------------------------------------------------------------------------
    private String javaType(JsonType type) {
        return switch (type) {
            case JsonType.Scalar scalar -> switch (scalar.kind()) {
                case INT -> "java.lang.Integer";
                case LONG -> "java.lang.Long";
                case DOUBLE -> "java.lang.Double";
                case BOOLEAN -> "java.lang.Boolean";
                case STRING -> "java.lang.String";
                case DECIMAL -> "java.math.BigDecimal";
                case INSTANT -> "java.time.Instant";
                case UUID -> "java.util.UUID";
                case LOCAL_DATE -> "java.time.LocalDate";
                case CURRENCY -> "java.util.Currency";
            };
            case JsonType.EnumRef ref -> typeName(ref.element());
            case JsonType.RecordRef ref -> typeName(ref.element());
            case JsonType.OptionalOf optional -> "org.pragmatica.lang.Option<" + javaType(optional.element()) + ">";
            case JsonType.PatchOf patch -> "org.pragmatica.lang.Patch<" + javaType(patch.element()) + ">";
            case JsonType.ListOf list -> (list.set()
                                          ? "java.util.Set<"
                                          : "java.util.List<") + javaType(list.element()) + ">";
            case JsonType.MapOf map -> "java.util.Map<" + javaType(map.key()) + ", " + javaType(map.value()) + ">";
        };
    }

    // Scalars that read as primitives stay primitive in locals: boxing a long id per field would allocate.
    private String localType(JsonType type) {
        if (type instanceof JsonType.Scalar scalar) {
            return switch (scalar.kind()) {
                case INT -> "int";
                case LONG -> "long";
                case DOUBLE -> "double";
                case BOOLEAN -> "boolean";
                default -> javaType(type);
            };
        }

        return javaType(type);
    }

    private static String defaultValue(JsonType type) {
        if (type instanceof JsonType.Scalar scalar) {
            return switch (scalar.kind()) {
                case INT, LONG, DOUBLE -> "0";
                case BOOLEAN -> "false";
                default -> "null";
            };
        }

        return "null";
    }

    // ---- registry ------------------------------------------------------------------------------
    // `modifiers` is empty in an interface and `public static final ` in the entry-point class.
    private List<String> emitRegistry(String modifiers) {
        var entries = new ArrayList<String>();

        analyzer.enums()
                .values()
                .forEach(d -> entries.add("java.util.Map.entry(" + typeName(d.element())
                                         + ".class, " + codecName(d.element())
                                         + ".CODEC)"));
        analyzer.records()
                .values()
                .forEach(d -> entries.add("java.util.Map.entry(" + typeName(d.element())
                                         + ".class, " + codecName(d.element())
                                         + ".CODEC)"));
        var lines = new ArrayList<String>();

        lines.add("    /// Every record and enum codec in this holder, by exact class (records and enums are final).");
        lines.add("    " + modifiers
                 + "java.util.Map<java.lang.Class<?>, " + RT
                 + "JsonTypeCodec<?>> CODECS = java.util.Map.ofEntries(");
        for (int i = 0; i < entries.size(); i++) {
            lines.add("        " + entries.get(i) + (i + 1 < entries.size()
                                                     ? ","
                                                     : ""));
        }

        lines.add("    );");

        return lines;
    }
}
