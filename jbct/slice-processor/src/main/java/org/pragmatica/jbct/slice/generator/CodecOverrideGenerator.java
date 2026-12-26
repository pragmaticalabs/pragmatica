// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.jbct.slice.generator;

import javax.annotation.processing.ProcessingEnvironment;
import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.Name;
import javax.lang.model.element.RecordComponentElement;
import javax.lang.model.element.TypeElement;
import javax.lang.model.type.ArrayType;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.ExecutableType;
import javax.lang.model.type.TypeKind;
import javax.lang.model.type.TypeMirror;
import javax.lang.model.type.TypeVariable;
import javax.lang.model.type.WildcardType;
import javax.lang.model.util.ElementFilter;
import javax.lang.model.util.Elements;
import javax.lang.model.util.Types;
import javax.tools.Diagnostic;
import java.io.PrintWriter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.pragmatica.jbct.platform.PlatformTypes;
import org.pragmatica.jbct.slice.generator.source.Code;
import org.pragmatica.jbct.slice.generator.source.SourceWriter;
import org.pragmatica.jbct.slice.generator.source.TypeRef;
import org.pragmatica.jbct.slice.model.DependencyModel;
import org.pragmatica.jbct.slice.model.MethodModel;
import org.pragmatica.jbct.slice.model.SliceModel;
import org.pragmatica.lang.Option;
import org.pragmatica.serialization.MessageFormat;
import org.pragmatica.serialization.SliceCodec;
import org.pragmatica.serialization.binary.codegen.BinaryBodyEmitter;
import org.pragmatica.serialization.binary.codegen.BinaryBodyEmitter.FieldKind;

import static org.pragmatica.jbct.slice.generator.NamingHelpers.capitalize;
import static org.pragmatica.jbct.slice.generator.FactoryClassGenerator.hasWireRequestRecord;
import static org.pragmatica.jbct.slice.generator.FactoryClassGenerator.wireRequestRecordName;


/// Generates the `codec()` override of the slice adapter: plans the types crossing the wire (method parameters and
/// responses, publisher and stream payloads, dependency proxy payloads, resource type arguments) and registers a
/// codec entry for each.
final class CodecOverrideGenerator {
    private final ProcessingEnvironment processingEnv;
    private final Elements elements;
    private final Types types;

    /// Past this many steps from a signature a type is taken to expand without end (`Node<List<T>>`).
    /// The refusal of such a type shows only the first [#MAX_REPORTED_STEPS] of them.
    private static final int MAX_CLOSURE_DEPTH = 64;
    private static final int MAX_REPORTED_STEPS = 5;
    /// How deep type arguments nest before the variants of a sealed type count as expanding without end, and before a
    /// message walk leaves any type unfollowed. The second is the larger, so that the sealed type is found first.
    private static final int MAX_SEALED_NESTING = 12;
    private static final int MAX_TYPE_NESTING = 24;
    /// How many types the spelling of a sealed type holds before its variants count as expanding: a variant can repeat an
    /// argument (`Chain<Pair<K, K>>`), and the spelling then multiplies with each step while the nesting only adds.
    private static final int MAX_SEALED_SIZE = 1000;
    private static final String STEP_SEPARATOR = " -> ";
    private static final String ANY_CLASS = "a value of any class can be there";
    private static final String NO_GENERATED_CODEC = "no codec is generated for it";
    private static final String RAW_TYPE = "it is used without type arguments";
    private static final String EXPANDING_VARIANTS = "its variants expand without end or it nests too deeply";
    private static final String EXPANDING_TYPE = "the type expands without end or nests too deeply";
    private static final String CAUSE_OF_FAILURE = "the cause of a failure is written by its own class";

    /// The registered types that write a `Cause`, which their type argument does not name.
    private static final Set<String> CARRY_CAUSE = Set.of("org.pragmatica.lang.Result",
                                                          "org.pragmatica.lang.Result.Failure");

    /// The registered types outside the platform that write nothing their type argument does not name.
    private static final Set<String> NAMED_BY_ARGUMENT = Set.of("org.pragmatica.lang.Option",
                                                                "org.pragmatica.lang.Option.Some",
                                                                "org.pragmatica.lang.Option.None",
                                                                "org.pragmatica.lang.Result.Success");

    private static final String PATCH = "org.pragmatica.lang.Patch";
    private static final String OBJECT = "java.lang.Object";
    private static final String OWN_PACKAGES = "org.pragmatica.";

    // The node's codec for an `InetSocketAddress` carries the host string and the port and reads an unresolved address,
    // which is not equal to a resolved one (#4459). `SocketAddress` is here because that is its only implementation with
    // a codec.
    private static final Set<String> ARRIVES_UNRESOLVED = Set.of("java.net.InetSocketAddress", "java.net.SocketAddress");

    // These JDK types are left without a codec on purpose (#4459), so the warning names what to declare instead.
    private static final Map<String, String> REPLACEMENTS = Map.of("java.util.Date",
                                                                   "java.time.Instant",
                                                                   "java.sql.Timestamp",
                                                                   "java.time.Instant",
                                                                   "java.util.Optional",
                                                                   "org.pragmatica.lang.Option",
                                                                   "java.util.OptionalInt",
                                                                   "org.pragmatica.lang.Option<Integer>",
                                                                   "java.util.OptionalLong",
                                                                   "org.pragmatica.lang.Option<Long>",
                                                                   "java.util.OptionalDouble",
                                                                   "org.pragmatica.lang.Option<Double>",
                                                                   "java.net.URL",
                                                                   "java.net.URI",
                                                                   "java.net.InetAddress",
                                                                   "String");

    /// The closure walk of each slice whose factory was generated, for [#messageFormat] to continue from.
    private final Map<String, Walk> closures = new HashMap<>();
    private final Set<String> reportedUnchecked = new HashSet<>();

    CodecOverrideGenerator(GeneratorContext context) {
        this.processingEnv = context.processingEnv();
        this.elements = context.elements();
        this.types = context.types();
    }

    /// Holds info needed to generate a TypeCodec entry for a single serializable type. `tagSource` is the type whose name
    /// its wire tag derives from: the type itself, except for a dependency proxy's payload record, which takes the tag
    /// of the record the callee decodes it as. `importsType` is whether the generated file has always carried an import
    /// for the type although the entry writes it fully qualified (the factory-generated records never were imported).
    private record CodecTypeEntry(TypeRef type,
                                  CodecTypeKind kind,
                                  List<ComponentInfo> components,
                                  boolean hasUnknownSentinel,
                                  TypeRef tagSource,
                                  boolean importsType) {
        List<BinaryBodyEmitter.Field> fields(SourceWriter writer) {
            return components.stream()
                             .map(component -> component.toField(writer))
                             .toList();
        }

        /// Register the types the file imports for this entry, in the order the collectors have always met them.
        void registerTypes(SourceWriter writer) {
            if (importsType) {
                writer.register(type);
            }

            components.forEach(component -> writer.register(component.type()));
        }

        static CodecTypeEntry record(TypeRef type, List<ComponentInfo> components) {
            return new CodecTypeEntry(type, CodecTypeKind.RECORD, components, false, type, true);
        }

        /// A record this factory generates (a multi-parameter request): named in the output by its qualified name only.
        static CodecTypeEntry generatedRecord(TypeRef type, List<ComponentInfo> components) {
            return new CodecTypeEntry(type, CodecTypeKind.RECORD, components, false, type, false);
        }

        /// A generated record encoded under another record's tag (#2157 A6-1): the bytes it writes are read as that
        /// record.
        static CodecTypeEntry generatedRecordTaggedAs(TypeRef type, List<ComponentInfo> components, TypeRef tagSource) {
            return new CodecTypeEntry(type, CodecTypeKind.RECORD, components, false, tagSource, false);
        }

        static CodecTypeEntry enumType(TypeRef type, boolean hasUnknownSentinel) {
            return new CodecTypeEntry(type, CodecTypeKind.ENUM, List.of(), hasUnknownSentinel, type, true);
        }

        static CodecTypeEntry opaque(TypeRef type) {
            return new CodecTypeEntry(type, CodecTypeKind.OPAQUE, List.of(), false, type, true);
        }
    }

    private enum CodecTypeKind {
        RECORD,
        ENUM,
        OPAQUE
    }

    /// A record component of a codec entry: its name and source type. How the shared body emitter writes and reads it
    /// follows from the qualified type, see [#toField].
    private record ComponentInfo(String name, TypeRef type) {
        static ComponentInfo componentInfo(String name, TypeRef type) {
            return new ComponentInfo(name, type);
        }

        /// The `BinaryBodyEmitter` boundary: that emitter takes type names as text, so this is the one place the
        /// component's type becomes text, rendered through the writer. The kind follows from the qualified name (before
        /// the tracker shortens it); the cast type is the name as the writer imports it.
        BinaryBodyEmitter.Field toField(SourceWriter writer) {
            var kind = FieldKind.ofTypeName(writer.render(Code.of("$Q", type)));

            return new BinaryBodyEmitter.Field(name,
                                               kind,
                                               null,
                                               writer.render(Code.of("$T", type)));
        }
    }

    /// Generate the codec() override for the adapter record.
    /// Returns a SliceCodec composed from TypeCodec entries for all user-defined types this slice transmits.
    void generateCodecOverride(SourceWriter writer,
                               SliceModel model,
                               Map<String, List<ProxyMethodInfo>> proxyMethodsCache) {
        var plan = collectCodecPlan(model, proxyMethodsCache);
        var codecEntries = plan.entries();

        reportTagCollisions(model, writer, codecEntries);
        codecEntries.forEach(entry -> entry.registerTypes(writer));
        writer.blank();
        writer.line("@Override");
        writer.line("public SliceCodec codec(SliceCodec parent) {");
        writer.indent();
        if (plan.isEmpty()) {
            writer.line("return parent;");
            writer.outdent();
            writer.line("}");

            return;
        }

        writer.line("return SliceCodec.sliceCodec(parent, List.of(");
        writer.indent();
        for (int i = 0; i < codecEntries.size(); i++) {
            var comma = (i < codecEntries.size() - 1)
                        ? ","
                        : "";

            generateTypeCodecEntry(writer, codecEntries.get(i), comma);
        }

        writer.outdent();
        writer.line(plan.requiredTypes().isEmpty()
                    ? "));"
                    : "),");
        generateRequiredTypesArgument(writer, plan.requiredTypes());
        writer.outdent();
        writer.line("}");
    }

    /// Fail the build when two types in this slice's registry derive the same wire tag.
    ///
    /// This is the check moved as early as it can go. The registry itself rejects the collision at
    /// slice LOAD (`SliceCodec#validateAndSetTag`), which is correct but late: the developer learns
    /// about it from a deploy, not from `mvn install`. The collision domain is one slice's registry —
    /// each slice layers directly over the shared system parent (`DependencyResolver#resolveBridge`),
    /// so two slices in a blueprint never see each other's types, and a slice type can never reach a
    /// system tag because the two ranges are disjoint. That leaves this list, which the processor
    /// already holds in full.
    ///
    /// The remedy is a rename: the tag is derived from the fully-qualified name, and `@Codec(tag = ...)`
    /// is not read by this generator.
    private void reportTagCollisions(SliceModel model, SourceWriter writer, List<CodecTypeEntry> codecEntries) {
        var byTag = new LinkedHashMap<Integer, TypeRef>();

        for (var entry : codecEntries) {
            var name = entry.tagSource();
            var tag = CodecTagSpace.hashedTag(qualifiedText(writer, name));
            var existing = byTag.putIfAbsent(tag, name);

            if (existing != null && !existing.equals(name)) {
                processingEnv.getMessager()
                             .printMessage(Diagnostic.Kind.ERROR,
                                           "Codec tag collision in slice %s: %s and %s both derive tag %d. Wire tags come from the fully-qualified type name, so rename one of them.".formatted(model.simpleName(),
                                                                                                                                                                                                qualifiedText(writer,
                                                                                                                                                                                                              existing),
                                                                                                                                                                                                qualifiedText(writer,
                                                                                                                                                                                                              name),
                                                                                                                                                                                                tag));
            }
        }
    }

    /// Emit the startup checklist argument of `sliceCodec(parent, codecs, requiredTypes)`.
    ///
    /// These are types the slice must be able to serialize but whose codecs cannot be generated
    /// here — the node has to supply them (`@CodecFor`). Listing them makes their absence fail at
    /// slice load, naming the type, instead of at the first write with `No codec registered`.
    private void generateRequiredTypesArgument(SourceWriter writer, List<TypeRef> requiredTypes) {
        if (requiredTypes.isEmpty()) {
            return;
        }

        var classLiterals = Code.join(requiredTypes.stream().map(type -> Code.of("$Q.class", type)).toList(),
                                      ", ");

        writer.indent();
        writer.line("$T.of($C));", TypeRef.of("java.util.Set"), classLiterals);
        writer.outdent();
    }

    /// Emit one `TypeCodec` entry. The lambdas are only the frame around the body statements, which come from
    /// [BinaryBodyEmitter]: this factory has no writer or reader of its own (#3920), so a frame is read exactly as the
    /// codec processor's standalone codecs read it, and a field tag that disagrees with the declared type is refused
    /// with `TagMismatchException`.
    private void generateTypeCodecEntry(SourceWriter writer, CodecTypeEntry entry, String comma) {
        // Fully-qualify type references: the codec() body lives inside the slice adapter record, which
        // implements the host slice interface. The host's nested Request/Response are inherited member
        // types that shadow single-type imports (JLS 6.5.5.2), so a simple name for an injected slice's
        // Request/Response would silently resolve to the host's types. FQN is always valid and avoids this.
        var type = entry.type();

        writer.line("new SliceCodec.TypeCodec<$Q>($Q.class,", type, type);
        writer.indent();
        writer.line("SliceCodec.deterministicTag($S),", qualifiedText(writer, entry.tagSource()));
        writer.line("(codec, buf, val) -> {");
        writeBodyStatements(writer, entry);
        writer.line("},");
        writer.line("(codec, buf) -> {");
        readBodyStatements(writer, entry);
        writer.line("})$L", comma);
        writer.outdent();
    }

    /// `type` as the qualified text it is written with, never imported: the wire tag derives from it and the diagnostics
    /// name it. Rendered through the writer, the one path from a type to text.
    private static String qualifiedText(SourceWriter writer, TypeRef type) {
        return writer.render(Code.of("$Q", type));
    }

    private void writeBodyStatements(SourceWriter writer, CodecTypeEntry entry) {
        // The shared emitter keeps its PrintWriter and plain indent (ruling C-3931-1); the body sits one level inside
        // the lambda frame.
        writer.withPrintWriter(1, (out, indent) -> emitWriteBody(writer, out, indent, entry));
    }

    private void emitWriteBody(SourceWriter writer, PrintWriter out, String indent, CodecTypeEntry entry) {
        switch (entry.kind()) {
            case RECORD -> BinaryBodyEmitter.writeRecordBody(out, indent, "val", entry.fields(writer));
            case ENUM -> BinaryBodyEmitter.writeEnumBody(out, indent, "val");
            case OPAQUE -> BinaryBodyEmitter.writeDispatchedBody(out, indent, "val");
        }
    }

    private void readBodyStatements(SourceWriter writer, CodecTypeEntry entry) {
        writer.withPrintWriter(1, (out, indent) -> emitReadBody(writer, out, indent, entry));
    }

    private void emitReadBody(SourceWriter writer, PrintWriter out, String indent, CodecTypeEntry entry) {
        // #964: never the raw values()[readCompact(buf)] index. An ordinal past this node's values() array threw
        // AIOOBE, both transport boundaries caught it, and the message was dropped silently and permanently. Which
        // form is emitted depends on whether the application enum can represent a value it does not know, see
        // declaresUnknownSentinel; the emitter takes that as `hasUnknownSentinel`.
        var typeName = qualifiedText(writer, entry.type());

        switch (entry.kind()) {
            case RECORD -> BinaryBodyEmitter.readRecordBody(out, indent, typeName, entry.fields(writer));
            case ENUM -> BinaryBodyEmitter.readEnumBody(out, indent, typeName, entry.hasUnknownSentinel());
            case OPAQUE -> BinaryBodyEmitter.readDispatchedBody(out, indent, typeName);
        }
    }

    /// The two products of a codec sweep: the entries whose codecs this factory generates, and the
    /// checklist of types it cannot generate but the slice still needs registered somewhere.
    private record CodecPlan(List<CodecTypeEntry> entries, List<TypeRef> requiredTypes) {
        boolean isEmpty() {
            return entries.isEmpty() && requiredTypes.isEmpty();
        }
    }

    /// Collect TypeCodec entries for all serializable types in this slice.
    /// Includes method parameter types, response types, multi-param request records, publisher message
    /// types, and the type arguments of resource-qualified factory parameters.
    /// Skips what the runtime already registers (see [#isProvidedByRuntime]).
    private CodecPlan collectCodecPlan(SliceModel model, Map<String, List<ProxyMethodInfo>> proxyMethodsCache) {
        var seen = new LinkedHashSet<TypeRef>();
        var entries = new ArrayList<CodecTypeEntry>();
        var requiredTypes = new ArrayList<TypeRef>();

        for (var method : model.methods()) {
            collectParameterCodecEntries(method, model, seen, entries, requiredTypes);
            collectResponseCodecEntry(method, seen, entries, requiredTypes);
        }

        collectPublisherMessageCodecEntries(model, seen, entries, requiredTypes);
        collectStreamEventCodecEntries(model, seen, entries, requiredTypes);
        collectDependencyProxyCodecEntries(model, proxyMethodsCache, seen, entries, requiredTypes);
        // Last: a type already reachable from a method signature keeps the entry that walk produced.
        collectResourceTypeArgumentCodecEntries(model, seen, entries, requiredTypes);
        // #4004: after every named type, so that the entries above keep their order in the generated file.
        var closure = Walk.walk(model, seen, entries, requiredTypes);

        collectClosure(model, proxyMethodsCache, closure);
        closures.put(sliceKey(model), closure);

        return new CodecPlan(entries, requiredTypes);
    }

    private static String sliceKey(SliceModel model) {
        return model.packageName() + "." + model.simpleName();
    }

    /// The format of a message type of `address` (`topic 'orders'`), from the walk that generates the codecs. A component
    /// whose content the walk cannot see is a warning: a change in it leaves the fingerprint as it is. A binding that
    /// names no message type (a raw `Publisher`) carries messages of any class, like `Publisher<?>`.
    MessageFormat messageFormat(SliceModel model, String address, Option<TypeMirror> messageType) {
        var type = messageType.or(this::anyType);
        var closure = Option.option(closures.get(sliceKey(model))).or(() -> Walk.walk(model,
                                                                                      new LinkedHashSet<>(),
                                                                                      new ArrayList<>(),
                                                                                      new ArrayList<>()));
        var walk = followMessage(type, closure, new HashSet<>());

        walk.format().unchecked().forEach((path, reasons) -> warnUnchecked(model, address, path, reasons));

        return MessageFormat.messageFormat(walk.format().lines());
    }

    /// Walks again each time a sealed type turned out to expand without end, so that the lines name its variants as
    /// declared from the first use on.
    private Walk followMessage(TypeMirror type, Walk closure, Set<Element> expanding) {
        var known = expanding.size();
        var walk = closure.forMessage(expanding);

        walk.format().lines().add(MessageFormat.rootLine(formatName(type)));
        follow(Reach.root(type, rootPath(type)), walk);

        return expanding.size() == known
               ? walk
               : followMessage(type, closure, expanding);
    }

    private TypeMirror anyType() {
        return types.getWildcardType(null, null);
    }

    private static String rootPath(TypeMirror type) {
        return type instanceof WildcardType || type instanceof TypeVariable
               ? "the message type"
               : formatName(type);
    }

    private void warnUnchecked(SliceModel model, String address, String path, Set<String> reasons) {
        reasons.forEach(reason -> warnUnchecked(model, address, path, reason));
    }

    private void warnUnchecked(SliceModel model, String address, String path, String reason) {
        var message = "Slice %s: %s: a change in %s is not detected: %s.".formatted(model.simpleName(),
                                                                                    address,
                                                                                    path,
                                                                                    reason);

        if (reportedUnchecked.add(message)) {
            processingEnv.getMessager().printMessage(Diagnostic.Kind.WARNING, message);
        }
    }

    /// What a walk learns about the written format: the named lines of the types it reached, and the paths whose content
    /// it cannot see, each with every reason.
    private record FormatRecord(Set<String> lines, Map<String, Set<String>> unchecked) {
        static FormatRecord formatRecord() {
            return new FormatRecord(new HashSet<>(), new LinkedHashMap<>());
        }

        void leaveUnchecked(Reach reach, String reason) {
            unchecked.computeIfAbsent(reach.location(), _ -> new LinkedHashSet<>()).add(reason);
        }
    }

    /// State of one closure walk: the slice, the plan being filled (shared with the collectors of the named types),
    /// the parameterizations already followed, which is what ends the walk on a self-referencing type, the types
    /// already warned about, whether an endlessly expanding type has already been refused, and, in a walk of one message
    /// type, the sealed types found to expand without end.
    ///
    /// Only a walk of a message type names what is written, so only it follows a variant with the arguments of its use.
    /// The codec of a type does not depend on its arguments: the walk that generates the codecs follows variants as
    /// declared and each type once, and refuses no sealed type for the sake of the format.
    private record Walk(SliceModel model,
                        Set<TypeRef> seen,
                        List<CodecTypeEntry> entries,
                        List<TypeRef> requiredTypes,
                        Set<String> visited,
                        Set<String> warned,
                        AtomicBoolean endless,
                        Option<Set<Element>> expanding,
                        FormatRecord format) {
        static Walk walk(SliceModel model,
                         Set<TypeRef> seen,
                         List<CodecTypeEntry> entries,
                         List<TypeRef> requiredTypes) {
            return new Walk(model,
                            seen,
                            entries,
                            requiredTypes,
                            new HashSet<>(),
                            new HashSet<>(),
                            new AtomicBoolean(),
                            Option.none(),
                            FormatRecord.formatRecord());
        }

        /// A walk of one message type: it follows every type again, repeats no warning of this one and adds nothing to
        /// the plan the factory was generated from.
        Walk forMessage(Set<Element> expandingTypes) {
            return new Walk(model,
                            new HashSet<>(seen),
                            new ArrayList<>(),
                            new ArrayList<>(),
                            new HashSet<>(),
                            warned,
                            endless,
                            Option.some(expandingTypes),
                            FormatRecord.formatRecord());
        }
    }

    /// Where the walk stands: the type reached, the way it was reached, the record components leading to it
    /// (`Request.items.price`, empty before the first component) and how many steps from a signature.
    private record Reach(TypeMirror type, String path, String trail, int depth) {
        static Reach root(TypeMirror type, String path) {
            return new Reach(type, path, "", 0);
        }

        Reach step(TypeMirror next, String label) {
            return new Reach(next, path + STEP_SEPARATOR + label, trail, depth + 1);
        }

        Reach member(TypeMirror next, TypeElement owner, Name component) {
            var from = trail.isEmpty()
                       ? owner.getSimpleName().toString()
                       : trail;

            return new Reach(next,
                             path + STEP_SEPARATOR + owner.getQualifiedName() + "." + component,
                             from + "." + component,
                             depth + 1);
        }

        Reach narrowed(TypeMirror bound) {
            return new Reach(bound, path, trail, depth);
        }

        String location() {
            return trail.isEmpty()
                   ? path
                   : trail;
        }

        String shortPath() {
            return Arrays.stream(path.split(STEP_SEPARATOR))
                         .limit(MAX_REPORTED_STEPS)
                         .collect(Collectors.joining(STEP_SEPARATOR));
        }
    }

    /// #4004: the closure of the slice's wire surface. From every type a signature names (method parameters and
    /// responses, stream events, resource type arguments, proxy payloads), follow record components, sealed variants,
    /// type arguments and array elements. A record or enum gets an entry; a type the runtime registers is only looked
    /// through; a type that gets no codec is a warning naming the path to it. A build error is left for a type that
    /// expands without end.
    private void collectClosure(SliceModel model, Map<String, List<ProxyMethodInfo>> proxyMethodsCache, Walk walk) {
        model.methods().forEach(method -> followMethod(method, walk));
        model.streamSubscriptionMethods().forEach(method -> followStreamEvent(method, walk));
        for (var resource : model.factoryResources()) {
            if (!resource.isConfigurationSection()) {
                followResourceArguments(resource, walk);
            }
        }

        for (var dep : model.dependencies()) {
            if (!dep.isResource() && proxyMethodsCache.containsKey(dep.interfaceQualifiedName())) {
                followProxiedMethods(dep,
                                     proxyMethodsCache.get(dep.interfaceQualifiedName()),
                                     walk);
            }
        }
    }

    private void followMethod(MethodModel method, Walk walk) {
        method.payloadParameters()
              .stream()
              .filter(method.wireParameters()::contains)
              .forEach(param -> follow(Reach.root(param.type(),
                                                  "method '" + method.name() + "' parameter '" + param.name() + "'"),
                                       walk));
        follow(Reach.root(method.responseType(), "method '" + method.name() + "' return"),
               walk);
    }

    /// A batch subscription takes `List<T>`; the event the signature names is `T`.
    private void followStreamEvent(MethodModel method, Walk walk) {
        var path = "stream subscription '" + method.name() + "'";

        for (var param : method.payloadParameters()) {
            var type = param.type();
            var event = type instanceof DeclaredType dt && isList(dt)
                        ? dt.getTypeArguments().getFirst()
                        : type;

            follow(Reach.root(event, path), walk);
        }
    }

    private static boolean isList(DeclaredType type) {
        return type.asElement()
                   .toString()
                   .equals("java.util.List") && !type.getTypeArguments()
                                                     .isEmpty();
    }

    private void followResourceArguments(DependencyModel dep, Walk walk) {
        if (dep.interfaceType() instanceof DeclaredType dt) {
            dt.getTypeArguments()
              .forEach(argument -> follow(Reach.root(argument,
                                                     "resource '" + dep.parameterName() + "' type argument"),
                                          walk));
        }
    }

    private void followProxiedMethods(DependencyModel dep, List<ProxyMethodInfo> proxied, Walk walk) {
        if (! (dep.interfaceType() instanceof DeclaredType dt) || !(dt.asElement() instanceof TypeElement te)) {
            return;
        }

        var names = proxied.stream().map(ProxyMethodInfo::name).collect(Collectors.toSet());

        ElementFilter.methodsIn(te.getEnclosedElements())
                     .stream()
                     .filter(method -> names.contains(method.getSimpleName().toString()))
                     .forEach(method -> followProxiedMethod(dep,
                                                            (ExecutableType) types.asMemberOf(dt, method),
                                                            method,
                                                            walk));
    }

    private void followProxiedMethod(DependencyModel dep,
                                     ExecutableType signature,
                                     ExecutableElement method,
                                     Walk walk) {
        var path = "dependency '" + dep.parameterName() + "' method '" + method.getSimpleName() + "'";

        signature.getParameterTypes()
                 .stream()
                 .filter(type -> !isSecurityType(type))
                 .forEach(type -> follow(Reach.root(type, path + " parameter"),
                                         walk));
        if (signature.getReturnType() instanceof DeclaredType promise && !promise.getTypeArguments().isEmpty()) {
            follow(Reach.root(promise.getTypeArguments().getFirst(),
                              path + " return"),
                   walk);
        }
    }

    private boolean isSecurityType(TypeMirror type) {
        var name = types.erasure(type).toString();

        return name.equals(MethodModel.SECURITY_CONTEXT_TYPE) || name.equals(MethodModel.PRINCIPAL_TYPE);
    }

    /// Every way out of the walk names the content in a line or leaves it unchecked with a reason; only a primitive and
    /// `void` need neither. A type variable has no class to register, and a record with a bare `T` component gets no
    /// codec, see [#followRecord].
    private void follow(Reach reach, Walk walk) {
        if (walk.endless().get()) {
            return;
        }

        if (walk.expanding().isPresent()) {
            if (nesting(reach.type()) > MAX_TYPE_NESTING) {
                walk.format().leaveUnchecked(reach, EXPANDING_TYPE);

                return;
            }
        } else if (reach.depth() > MAX_CLOSURE_DEPTH) {
            refuseEndless(reach, walk);

            return;
        }

        switch (reach.type()) {
            case ArrayType array -> followArray(reach, array, walk);
            case DeclaredType declared -> followDeclared(reach, declared, walk);
            case WildcardType wildcard -> followBounds(reach, wildcard, walk);
            default -> leaveUnnamed(reach, walk);
        }
    }

    /// How deep the type arguments of a type nest, those of its enclosing type included (`Outer<List<K>>.Inner`). A walk
    /// that does not end reaches types of any depth, because a slice has finitely many types to nest; a long walk over
    /// many types does not.
    private static int nesting(TypeMirror type) {
        return switch (type) {
            case ArrayType array -> 1 + nesting(array.getComponentType());
            case DeclaredType declared -> Math.max(nesting(declared.getEnclosingType()),
                                                   declared.getTypeArguments().stream().mapToInt(argument -> 1 + nesting(argument)).max().orElse(0));
            case WildcardType wildcard -> Math.max(Option.option(wildcard.getExtendsBound()).map(CodecOverrideGenerator::nesting).or(0),
                                                   Option.option(wildcard.getSuperBound()).map(CodecOverrideGenerator::nesting).or(0));
            default -> 0;
        };
    }

    /// How many types the spelling of a type holds, over the same parts as [#nesting].
    private static int size(TypeMirror type) {
        return switch (type) {
            case ArrayType array -> 1 + size(array.getComponentType());
            case DeclaredType declared -> 1 + size(declared.getEnclosingType()) + declared.getTypeArguments().stream().mapToInt(CodecOverrideGenerator::size).sum();
            case WildcardType wildcard -> Option.option(wildcard.getExtendsBound()).map(CodecOverrideGenerator::size).or(0) + Option.option(wildcard.getSuperBound()).map(CodecOverrideGenerator::size).or(0);
            default -> 1;
        };
    }

    private static void leaveUnnamed(Reach reach, Walk walk) {
        var kind = reach.type().getKind();

        if (!kind.isPrimitive() && kind != TypeKind.VOID) {
            walk.format().leaveUnchecked(reach, ANY_CLASS);
        }
    }

    private void followBounds(Reach reach, WildcardType wildcard, Walk walk) {
        Option.option(wildcard.getExtendsBound()).onPresent(bound -> follow(reach.narrowed(bound), walk));
        Option.option(wildcard.getSuperBound()).onPresent(bound -> follow(reach.narrowed(bound), walk));
        if (wildcard.getExtendsBound() == null) {
            walk.format().leaveUnchecked(reach, ANY_CLASS);
        }
    }

    private void followDeclared(Reach reach, DeclaredType type, Walk walk) {
        if (! (type.asElement() instanceof TypeElement te) || !walk.visited().add(visitKey(reach, type, te, walk))) {
            return;
        }

        var name = qualifiedTypeOf(type);

        if (isRaw(type)) {
            walk.format().leaveUnchecked(reach, RAW_TYPE);
        }

        if (isProvidedByRuntime(name)) {
            unnamedContent(te).onPresent(reason -> walk.format()
                                                       .leaveUnchecked(reach, reason));
            followArguments(reach, type, walk);
        } else if (te.getKind() == ElementKind.RECORD) {
            followRecord(reach, type, te, name, walk);
        } else if (te.getKind() == ElementKind.ENUM) {
            register(reach, te, name, walk);
        } else {
            followArguments(reach, type, walk);
            followContents(reach, type, te, walk);
            followOtherType(reach, type, te, name, walk);
        }
    }

    /// A record or an enum is described once. Any other type is followed again at each component of a message that names
    /// it, because what the format cannot see is reported with its path.
    private static String visitKey(Reach reach, DeclaredType type, TypeElement te, Walk walk) {
        return walk.expanding()
                   .isEmpty() || te.getKind() == ElementKind.RECORD || te.getKind() == ElementKind.ENUM
               ? type.toString()
               : reach.trail() + " " + type;
    }

    private static boolean isRaw(DeclaredType type) {
        return type.asElement() instanceof TypeElement te && type.getTypeArguments()
                                                                 .size() < te.getTypeParameters()
                                                                             .size();
    }

    /// Why the name of a type the runtime encodes does not tell its content, if it does not. Platform values have a fixed
    /// encoding, and what a container holds is named by its type arguments.
    private static Option<String> unnamedContent(TypeElement te) {
        var fqn = te.getQualifiedName().toString();

        if (CARRY_CAUSE.contains(fqn)) {
            return Option.some(CAUSE_OF_FAILURE);
        }

        return PlatformTypes.isPlatformClass(fqn) || NAMED_BY_ARGUMENT.contains(fqn)
               ? Option.none()
               : Option.some(fqn + " is written by the runtime's own codec");
    }

    /// A subtype of a registered type (`class Items extends ArrayList<Leaf>`) is written by that type's codec, so what
    /// it holds is named by its supertypes' arguments, not by its own. The supertypes of a raw type have none.
    private void followContents(Reach reach, DeclaredType type, TypeElement te, Walk walk) {
        if (!isRaw(type) && registeredSupertype(te.asType()).isPresent()) {
            followSupertypeArguments(reach, reach.type(), walk);
        }
    }

    private void followSupertypeArguments(Reach reach, TypeMirror type, Walk walk) {
        types.directSupertypes(type).forEach(supertype -> followSupertype(reach, supertype, walk));
    }

    private void followSupertype(Reach reach, TypeMirror supertype, Walk walk) {
        if (! (supertype instanceof DeclaredType declared)) {
            return;
        }

        if (isRaw(declared)) {
            leaveRawSupertype(reach, declared, walk);

            return;
        }

        followArguments(reach, declared, walk);
        followSupertypeArguments(reach, declared, walk);
    }

    /// Only a supertype that leads to the registered one says what is written: a raw `Comparable` hides nothing.
    private void leaveRawSupertype(Reach reach, DeclaredType supertype, Walk walk) {
        if (RuntimeCodecs.isRegistered(TypeRef.of(types.erasure(supertype))) || registeredSupertype(supertype).isPresent()) {
            walk.format()
                .leaveUnchecked(reach,
                                "its supertype " + supertype.asElement() + " is used without type arguments");
        }
    }

    /// Generic records are supported when a type variable appears only as a type argument (`List<T>`, `Option<T>`): the
    /// component types are then read as used. A record with a component that is `T` or `T[]` itself has no codec, and
    /// neither has one with a component whose class the generated read code cannot name; the components of the latter
    /// are still followed, so that the hidden type is warned about.
    private void followRecord(Reach reach, DeclaredType type, TypeElement te, TypeRef name, Walk walk) {
        if (hasBareTypeVariableComponent(te)) {
            leaveWithoutCodec(reach, name, walk);

            return;
        }

        if (canNameComponents(te,
                              walk.model().packageName())) {
            if (!register(reach, te, name, walk)) {
                return;
            }
        } else {
            leaveWithoutCodec(reach, name, walk);
        }

        walk.format().lines().add(MessageFormat.shapeLine(formatName(type), formatComponents(type, te)));
        te.getRecordComponents().forEach(component -> followComponent(reach, type, te, component, walk));
    }

    private List<String> formatComponents(DeclaredType owner, TypeElement te) {
        return te.getRecordComponents()
                 .stream()
                 .map(component -> MessageFormat.component(component.getSimpleName().toString(),
                                                           formatName(usedType(owner, component))))
                 .toList();
    }

    /// A type as the format lines name it: canonical, with its type arguments, without annotations. A type variable names
    /// no class, so it reads as the unbounded wildcard.
    private static String formatName(TypeMirror type) {
        return switch (type) {
            case ArrayType array -> formatName(array.getComponentType()) + "[]";
            case DeclaredType declared -> declared.asElement() + formatArguments(declared.getTypeArguments());
            case WildcardType wildcard -> "?" + formatBound("+", wildcard.getExtendsBound()) + formatBound("-",
                                                                                                           wildcard.getSuperBound());
            case TypeVariable _ -> "?";
            default -> type.getKind().name().toLowerCase(Locale.ROOT);
        };
    }

    private static String formatBound(String direction, TypeMirror bound) {
        return Option.option(bound)
                     .map(type -> direction + formatName(type))
                     .or("");
    }

    private static String formatArguments(List<? extends TypeMirror> arguments) {
        return arguments.isEmpty()
               ? ""
               : arguments.stream()
                          .map(CodecOverrideGenerator::formatName)
                          .collect(Collectors.joining(",", "<", ">"));
    }

    private boolean canNameComponents(TypeElement te, String packageName) {
        return te.getRecordComponents()
                 .stream()
                 .allMatch(component -> canName(component.asType(),
                                                packageName));
    }

    private boolean canName(TypeMirror type, String packageName) {
        return switch (type) {
            case ArrayType array -> canName(array.getComponentType(), packageName);
            case DeclaredType declared when declared.asElement() instanceof TypeElement te -> isVisibleFrom(te,
                                                                                                            packageName);
            default -> true;
        };
    }

    private static boolean hasBareTypeVariableComponent(TypeElement te) {
        return te.getRecordComponents()
                 .stream()
                 .anyMatch(component -> isTypeVariableOrArrayOfOne(component.asType()));
    }

    private static boolean isTypeVariableOrArrayOfOne(TypeMirror type) {
        return type instanceof ArrayType array
               ? isTypeVariableOrArrayOfOne(array.getComponentType())
               : type.getKind() == TypeKind.TYPEVAR;
    }

    private void followArguments(Reach reach, DeclaredType type, Walk walk) {
        var container = type.asElement().getSimpleName().toString();

        type.getTypeArguments().forEach(argument -> follow(reach.step(argument, container + " element"), walk));
    }

    /// Neither record nor enum: a sealed type is its variants; a subtype of a registered type is written by that type's
    /// codec; any other open interface or abstract class has no codec of its own, which only the runtime's and the
    /// platform's polymorphic types may rely on; any other concrete class has none.
    ///
    /// A type the closure reaches is never put on the required-codec list: that list holds only what a signature names,
    /// filled by the collectors of the named types. A component without a codec is warned about, so that a slice which
    /// only takes it over HTTP or calls locally still loads.
    private void followOtherType(Reach reach, DeclaredType type, TypeElement te, TypeRef name, Walk walk) {
        var fqn = te.getQualifiedName().toString();
        // Known gap: `Patch<T>` has no codec anywhere and its `Value(T)` cannot be generated here. The walk of a message
        // type warns about it; the walk that generates codecs says nothing.
        if (PATCH.equals(fqn)) {
            walk.format().leaveUnchecked(reach, NO_GENERATED_CODEC);

            return;
        }

        if (!te.getPermittedSubclasses().isEmpty() && !PlatformTypes.isPlatformClass(fqn)) {
            followVariants(reach, type, te, walk);
        } else {
            registeredSupertype(reach.type()).onPresent(supertype -> followWrittenAs(reach, supertype, walk))
                               .onEmpty(() -> followUnregistered(reach, te, name, walk));
        }
    }

    private void followVariants(Reach reach, DeclaredType type, TypeElement te, Walk walk) {
        var variants = variants(reach, type, te, walk);

        walk.format().lines().add(MessageFormat.variantsLine(formatName(type), formatNames(variants)));
        if (!isAbstract(te)) {
            walk.format().leaveUnchecked(reach, handWritten(te));
        }

        variants.forEach(variant -> follow(reach.step(variant, "variant of " + te.getSimpleName()),
                                           walk));
    }

    /// The variants as used in a message, or as declared where only the declaration ends the walk: naming a type that
    /// nests itself in its variant with a longer argument each time (`Link<K>(Chain<List<K>> next) implements Chain<K>`)
    /// has no end. A type variable of the declaration reads as `?`, which is all the format says about it.
    private List<? extends TypeMirror> variants(Reach reach, DeclaredType type, TypeElement te, Walk walk) {
        var declared = te.getPermittedSubclasses();

        if (!walk.expanding().isPresent()) {
            return declared;
        }

        if (isExpanding(type, te, walk)) {
            walk.format().leaveUnchecked(reach, EXPANDING_VARIANTS);

            return declared;
        }

        return declared.stream()
                       .map(variant -> asUsed(variant, type))
                       .toList();
    }

    private static boolean isExpanding(DeclaredType type, TypeElement te, Walk walk) {
        var expanding = walk.expanding().or(Set.of());

        if (nesting(type) > MAX_SEALED_NESTING || size(type) > MAX_SEALED_SIZE) {
            expanding.add(te);
        }

        return expanding.contains(te);
    }

    /// A variant with the type arguments that `sealed`, the type it is a variant of, gives it: where
    /// `S<String, Integer>` is used, `P<K, V> implements S<K, V>` is `P<String, Integer>`. A type variable that `sealed`
    /// does not determine can stand for any class.
    private TypeMirror asUsed(TypeMirror variant, DeclaredType sealed) {
        return types.asElement(variant) instanceof TypeElement te && !te.getTypeParameters()
                                                                        .isEmpty()
               ? types.getDeclaredType(te, argumentsWithin(te, sealed))
               : variant;
    }

    private TypeMirror[] argumentsWithin(TypeElement variant, DeclaredType sealed) {
        var bound = new HashMap<Element, TypeMirror>();

        types.directSupertypes(variant.asType()).forEach(parent -> bind(parent, sealed, bound));

        return variant.getTypeParameters()
                      .stream()
                      .map(parameter -> Option.option(bound.get(parameter)).or(this::anyType))
                      .toArray(TypeMirror[]::new);
    }

    /// Records in `bound` what each type variable of `declared` stands for in `used`, where the two have one structure.
    private static void bind(TypeMirror declared, TypeMirror used, Map<Element, TypeMirror> bound) {
        switch (declared) {
            case TypeVariable variable -> bound.putIfAbsent(variable.asElement(), used);
            case ArrayType array when used instanceof ArrayType usedArray -> bind(array.getComponentType(),
                                                                                  usedArray.getComponentType(),
                                                                                  bound);
            case DeclaredType type when used instanceof DeclaredType usedType && type.asElement().equals(usedType.asElement()) -> bindAll(type.getTypeArguments(),
                                                                                                                                          usedType.getTypeArguments(),
                                                                                                                                          bound);
            default -> {}
        }
    }

    private static void bindAll(List<? extends TypeMirror> declared,
                                List<? extends TypeMirror> used,
                                Map<Element, TypeMirror> bound) {
        IntStream.range(0,
                        Math.min(declared.size(),
                                 used.size()))
                 .forEach(index -> bind(declared.get(index),
                                        used.get(index),
                                        bound));
    }

    private static String handWritten(TypeElement te) {
        return "the codec of " + te.getQualifiedName() + " is written by hand";
    }

    private static List<String> formatNames(List<? extends TypeMirror> types) {
        return types.stream()
                    .map(CodecOverrideGenerator::formatName)
                    .toList();
    }

    private void followWrittenAs(Reach reach, TypeMirror supertype, Walk walk) {
        walk.format().lines().add(MessageFormat.writtenAsLine(formatName(reach.type()), formatName(supertype)));
        warnReadAsSupertype(reach, supertype, walk);
    }

    private void followUnregistered(Reach reach, TypeElement te, TypeRef name, Walk walk) {
        walk.format()
            .leaveUnchecked(reach,
                            isAbstract(te) || OBJECT.equals(te.getQualifiedName().toString())
                            ? ANY_CLASS
                            : handWritten(te));
        if (!isLeftUnwarned(te)) {
            warnNoCodec(reach, name, walk);
        }
    }

    /// Never warned about: `Object`. Nor is an interface or abstract class that a
    /// supported class implements (`Number`, `CharSequence`, `Collection`: the value is written by its own class) or one
    /// from `org.pragmatica` (the node registers the implementations of `Cause`, for one). `slice-api.md` states this list,
    /// and what [#isPlacedForTheNode] adds to it, to users.
    private boolean isLeftUnwarned(TypeElement te) {
        var fqn = te.getQualifiedName().toString();

        return OBJECT.equals(fqn) || isAbstract(te) && (hasSupportedSubtype(te) || fqn.startsWith(OWN_PACKAGES));
    }

    private boolean hasSupportedSubtype(TypeElement te) {
        var open = types.erasure(te.asType());

        return RuntimeCodecs.registered()
                            .stream()
                            .anyMatch(supported -> isSubtype(supported, open));
    }

    private boolean isSubtype(String supported, TypeMirror open) {
        return Option.option(elements.getTypeElement(supported))
                     .map(element -> types.isAssignable(types.erasure(element.asType()),
                                                        open))
                     .or(false);
    }

    /// #4474: a subtype of a registered type (`ArrayList`, `TreeMap`, `SortedSet`, `class Items extends
    /// ArrayList<Leaf>`) is written by that type's codec and read back as that type's value, which is not an instance of
    /// the subtype. A signature naming it is warned about too, because the load check accepts it.
    private void warnReadAsSupertype(Reach reach, TypeMirror supertype, Walk walk) {
        var type = types.erasure(reach.type()).toString();
        var readAs = types.erasure(supertype).toString();

        if (walk.warned().add(type)) {
            processingEnv.getMessager()
                         .printMessage(Diagnostic.Kind.WARNING,
                                       "Slice %s: %s, reached via %s, is read back as %s, not as this type; a call that crosses nodes fails. Declare %s instead.".formatted(walk.model()
                                                                                                                                                                                .simpleName(),
                                                                                                                                                                            type,
                                                                                                                                                                            reach.location(),
                                                                                                                                                                            readAs,
                                                                                                                                                                            readAs));
        }
    }

    /// A type above `type` that the runtime registers a codec for, if there is one.
    private Option<TypeMirror> registeredSupertype(TypeMirror type) {
        for (var supertype : types.directSupertypes(type)) {
            var found = RuntimeCodecs.isRegistered(TypeRef.of(types.erasure(supertype)))
                        ? Option.<TypeMirror> some(supertype)
                        : registeredSupertype(supertype);

            if (found.isPresent()) {
                return found;
            }
        }

        return Option.none();
    }

    /// An array the runtime registers no codec for (only `byte[]` and the like are) has none anywhere: nothing
    /// generates one.
    private void followArray(Reach reach, ArrayType array, Walk walk) {
        var name = TypeRef.of(types.erasure(array));

        if (isProvidedByRuntime(name)) {
            return;
        }

        follow(reach.step(array.getComponentType(), "array element"),
               walk);
        leaveWithoutCodec(reach, name, walk);
    }

    private void followComponent(Reach reach,
                                 DeclaredType owner,
                                 TypeElement te,
                                 RecordComponentElement component,
                                 Walk walk) {
        follow(reach.member(usedType(owner, component), te, component.getSimpleName()),
               walk);
    }

    private TypeMirror usedType(DeclaredType owner, RecordComponentElement component) {
        return ((ExecutableType) types.asMemberOf(owner, component.getAccessor())).getReturnType();
    }

    /// Returns whether the type has a codec: a type the generated factory cannot see gets none.
    private boolean register(Reach reach, TypeElement te, TypeRef name, Walk walk) {
        if (!isVisibleFrom(te,
                           walk.model().packageName())) {
            leaveWithoutCodec(reach, name, walk);

            return false;
        }

        describe(te, walk);
        if (walk.seen().add(name)) {
            walk.entries().add(buildCodecEntryFromElement(te, name));
        }

        return true;
    }

    private static void describe(TypeElement te, Walk walk) {
        var name = te.getQualifiedName().toString();

        walk.format().lines().add(MessageFormat.tagLine(name, SliceCodec.deterministicTag(name)));
        if (te.getKind() == ElementKind.ENUM) {
            walk.format().lines().add(MessageFormat.enumLine(name, constantNames(te)));
        }
    }

    private boolean isVisibleFrom(TypeElement te, String packageName) {
        var samePackage = elements.getPackageOf(te).getQualifiedName().contentEquals(packageName);

        for (Element element = te; element instanceof TypeElement; element = element.getEnclosingElement()) {
            var modifiers = element.getModifiers();

            if (modifiers.contains(Modifier.PRIVATE) || !samePackage && !modifiers.contains(Modifier.PUBLIC)) {
                return false;
            }
        }

        return true;
    }

    private void leaveWithoutCodec(Reach reach, TypeRef name, Walk walk) {
        walk.format().leaveUnchecked(reach, NO_GENERATED_CODEC);
        warnNoCodec(reach, name, walk);
    }

    /// Once per slice and type.
    private void warnNoCodec(Reach reach, TypeRef name, Walk walk) {
        var type = types.erasure(reach.type()).toString();

        if (!isPlacedForTheNode(reach, name, walk) && walk.warned().add(type)) {
            processingEnv.getMessager()
                         .printMessage(Diagnostic.Kind.WARNING,
                                       "Slice %s: %s, reached via %s, %s".formatted(walk.model().simpleName(),
                                                                                    type,
                                                                                    reach.location(),
                                                                                    codecProblem(type)));
        }
    }

    private static String codecProblem(String type) {
        return ARRIVES_UNRESOLVED.contains(type)
               ? "arrives unresolved, so not equal to a resolved address that was sent. Declare the host and the port instead."
               : "has no codec on a node; a call that crosses nodes fails." + replacementHint(type);
    }

    /// A type of the application or of `org.pragmatica` that the collectors of the named types placed has a generated
    /// codec or is on the startup checklist for the node to supply. A platform type or an array has only a registered
    /// codec, wherever it is named, so naming it in a signature does not silence the warning.
    private static boolean isPlacedForTheNode(Reach reach, TypeRef name, Walk walk) {
        return walk.seen()
                   .contains(name)
               && reach.type() instanceof DeclaredType declared
               && declared.asElement() instanceof TypeElement te
               && !PlatformTypes.isPlatformClass(te.getQualifiedName().toString());
    }

    private static String replacementHint(String type) {
        return Option.option(REPLACEMENTS.get(type))
                     .map(replacement -> " Declare " + replacement + " instead.")
                     .or("");
    }

    private void refuseEndless(Reach reach, Walk walk) {
        walk.endless().set(true);
        processingEnv.getMessager()
                     .printMessage(Diagnostic.Kind.ERROR,
                                   "Slice %s: no codec can be generated for %s, reached via %s: the type expands without end.".formatted(walk.model()
                                                                                                                                             .simpleName(),
                                                                                                                                         types.erasure(reach.type()),
                                                                                                                                         reach.shortPath()));
    }

    /// Collect codec entries for the type arguments of resource-qualified factory parameters.
    ///
    /// A resource such as `DurableEntity<String, OrderState, OrderCommand>` serializes its type arguments through
    /// the slice codec, yet the author never names them in a slice method signature — the fixture
    /// this was found on deliberately keeps entity state off the HTTP boundary. Walking
    /// `model.methods()` alone therefore leaves the state type without a codec and the first write
    /// fails with `No codec registered`. The parameter's `DeclaredType` carries the arguments, so
    /// collect ALL of them: key and state are both encoded.
    ///
    /// Subsumes the `Publisher<T>` / `StreamPublisher<T>` / `StreamAccess<T>` sweeps above; the
    /// shared `seen` set makes the overlap idempotent.
    private void collectResourceTypeArgumentCodecEntries(SliceModel model,
                                                         Set<TypeRef> seen,
                                                         List<CodecTypeEntry> entries,
                                                         List<TypeRef> requiredTypes) {
        for (var dep : model.factoryResources()) {
            if (!dep.isConfigurationSection()) {
                collectTypeArguments(dep.interfaceType(), seen, entries, requiredTypes);
            }
        }
    }

    private void collectTypeArguments(TypeMirror resourceType,
                                      Set<TypeRef> seen,
                                      List<CodecTypeEntry> entries,
                                      List<TypeRef> requiredTypes) {
        if (! (resourceType instanceof DeclaredType dt)) {
            return;
        }

        for (var typeArgument : dt.getTypeArguments()) {
            addResourceTypeArgumentEntry(typeArgument, seen, entries, requiredTypes);
        }
    }

    private void addResourceTypeArgumentEntry(TypeMirror typeArgument,
                                              Set<TypeRef> seen,
                                              List<CodecTypeEntry> entries,
                                              List<TypeRef> requiredTypes) {
        // Type variables and wildcards name no class, so there is nothing to register and nothing to
        // check for at startup either.
        if (! (typeArgument instanceof DeclaredType dt) || !(dt.asElement() instanceof TypeElement te)) {
            return;
        }

        var qualifiedName = qualifiedTypeOf(typeArgument);
        // What the runtime already registers needs neither generation nor a checklist entry.
        if (isProvidedByRuntime(qualifiedName) || !seen.add(qualifiedName)) {
            return;
        }
        // A SEALED interface names no codec of its own, but its permitted subclasses do. Without this
        // recursion a sealed command hierarchy (`Mutator` variants) landed in `requiredTypes` with no
        // codec generated for any variant, so the type checked out at compile time and failed at the
        // first attempt to put one on the wire. Each variant is a record and takes the branch below;
        // every variant is its own registered codec type, so the TAG is already the discriminator and
        // no new wire concept is needed.
        if (!te.getPermittedSubclasses().isEmpty()) {
            for (var permitted : te.getPermittedSubclasses()) {
                addResourceTypeArgumentEntry(permitted, seen, entries, requiredTypes);
            }

            return;
        }

        if (te.getKind() != ElementKind.RECORD && te.getKind() != ElementKind.ENUM) {
            requiredTypes.add(qualifiedName);

            return;
        }

        entries.add(buildCodecEntryFromElement(te, qualifiedName));
    }

    private void collectParameterCodecEntries(MethodModel method,
                                              SliceModel model,
                                              Set<TypeRef> seen,
                                              List<CodecTypeEntry> entries,
                                              List<TypeRef> requiredTypes) {
        if (method.hasNoParams()) {
            return;
        }

        if (method.hasSingleParam()) {
            addCodecEntry(method.parameters().getFirst().type(),
                          seen,
                          entries,
                          requiredTypes);
        } else {
            // Multi-param: the generated request record — we know its components from the method parameters
            var requestRecordName = capitalize(method.name()) + "Request";
            var fqn = TypeRef.of(model.packageName() + "." + model.simpleName() + "Factory." + requestRecordName);

            if (seen.add(fqn)) {
                var components = method.parameters()
                                       .stream()
                                       .map(p -> ComponentInfo.componentInfo(p.name(),
                                                                             qualifiedTypeOf(p.type())))
                                       .toList();

                entries.add(CodecTypeEntry.generatedRecord(fqn, components));
            }
            // Also include individual user-defined parameter types
            for (var param : method.parameters()) {
                addCodecEntry(param.type(), seen, entries, requiredTypes);
            }
        }

        if (hasWireRequestRecord(method)) {
            var wireRecordName = wireRequestRecordName(method);
            var wireFqn = TypeRef.of(model.packageName() + "." + model.simpleName() + "Factory." + wireRecordName);

            if (seen.add(wireFqn)) {
                var components = method.wireParameters()
                                       .stream()
                                       .map(p -> ComponentInfo.componentInfo(p.name(),
                                                                             qualifiedTypeOf(p.type())))
                                       .toList();

                entries.add(CodecTypeEntry.generatedRecord(wireFqn, components));
            }
        }
    }

    private void collectResponseCodecEntry(MethodModel method,
                                           Set<TypeRef> seen,
                                           List<CodecTypeEntry> entries,
                                           List<TypeRef> requiredTypes) {
        addCodecEntry(method.responseType(), seen, entries, requiredTypes);
    }

    private void collectPublisherMessageCodecEntries(SliceModel model,
                                                     Set<TypeRef> seen,
                                                     List<CodecTypeEntry> entries,
                                                     List<TypeRef> requiredTypes) {
        for (var dep : model.factoryResources()) {
            if (dep.isPublisher()) {
                dep.publisherMessageType()
                   .onPresent(msgType -> addCodecEntryByName(TypeRef.of(msgType),
                                                             seen,
                                                             entries,
                                                             requiredTypes));
            }
        }
    }

    private void collectStreamEventCodecEntries(SliceModel model,
                                                Set<TypeRef> seen,
                                                List<CodecTypeEntry> entries,
                                                List<TypeRef> requiredTypes) {
        // From StreamPublisher<T> and StreamAccess<T> dependencies
        for (var dep : model.factoryResources()) {
            if (dep.isStreamResource()) {
                dep.streamEventType()
                   .onPresent(eventType -> addCodecEntryByName(TypeRef.of(eventType),
                                                               seen,
                                                               entries,
                                                               requiredTypes));
            }
        }
        // From stream subscription methods
        for (var method : model.streamSubscriptionMethods()) {
            method.streamConsumerEventType()
                  .onPresent(eventType -> addCodecEntryByName(TypeRef.of(eventType),
                                                              seen,
                                                              entries,
                                                              requiredTypes));
        }
    }

    private void collectDependencyProxyCodecEntries(SliceModel model,
                                                    Map<String, List<ProxyMethodInfo>> proxyMethodsCache,
                                                    Set<TypeRef> seen,
                                                    List<CodecTypeEntry> entries,
                                                    List<TypeRef> requiredTypes) {
        for (var methodList : proxyMethodsCache.values()) {
            for (var method : methodList) {
                addCodecEntryByName(method.responseType(), seen, entries, requiredTypes);
                for (var param : method.params()) {
                    addCodecEntryByName(param.type(), seen, entries, requiredTypes);
                }

                addProxyPayloadRecordCodecEntry(model, method, seen, entries);
            }
        }
    }

    /// #2157 A6-1: a multi-parameter payload leaves this slice as its factory-level proxy record, so this slice's codec
    /// must encode it, under the callee's tag for the record it decodes the payload as. Without the entry the call fails
    /// with `No codec registered` before it is sent.
    private void addProxyPayloadRecordCodecEntry(SliceModel model,
                                                 ProxyMethodInfo method,
                                                 Set<TypeRef> seen,
                                                 List<CodecTypeEntry> entries) {
        var fqn = TypeRef.of(model.packageName() + "." + model.simpleName() + "Factory." + method.requestRecordName());

        if (!method.hasPayloadRecord() || !seen.add(fqn)) {
            return;
        }

        var components = method.wireParams()
                               .stream()
                               .map(p -> ComponentInfo.componentInfo(p.name(),
                                                                     p.type()))
                               .toList();

        entries.add(CodecTypeEntry.generatedRecordTaggedAs(fqn,
                                                           components,
                                                           TypeRef.of(method.receiverRecordName())));
    }

    /// Add a codec entry from a TypeMirror — can inspect the actual TypeElement for record/enum info. The name is erased
    /// (an array of a parameterized type keeps its arguments in the mirror's rendering): the sweep names a class.
    private void addCodecEntry(TypeMirror type,
                               Set<TypeRef> seen,
                               List<CodecTypeEntry> entries,
                               List<TypeRef> requiredTypes) {
        var qualifiedName = qualifiedTypeOf(type).erasure();

        if (isProvidedByRuntime(qualifiedName) || !seen.add(qualifiedName)) {
            return;
        }

        if (type instanceof DeclaredType dt && dt.asElement() instanceof TypeElement te) {
            addSweptType(te, qualifiedName, entries, requiredTypes);

            return;
        }
        // An array, or any other type with no class element: concrete, with nothing to generate (C-4029-6).
        requiredTypes.add(qualifiedName);
    }

    /// Add a codec entry from a type name — looks up the TypeElement via elements utility. The name is erased first: a
    /// dependency proxy's types arrive as javac's type text, which spells the type arguments
    /// (`java.util.List<java.lang.String>`), while the sweep names a class, and a class literal takes no arguments.
    private void addCodecEntryByName(TypeRef typeName,
                                     Set<TypeRef> seen,
                                     List<CodecTypeEntry> entries,
                                     List<TypeRef> requiredTypes) {
        var qualifiedName = typeName.erasure();

        if (isProvidedByRuntime(qualifiedName) || !seen.add(qualifiedName)) {
            return;
        }
        // No element: an array name, or any other name javac cannot resolve to a class. Concrete, with nothing to
        // generate (C-4029-6).
        qualifiedName.declaration(elements)
                     .onPresent(te -> addSweptType(te, qualifiedName, entries, requiredTypes))
                     .onEmpty(() -> requiredTypes.add(qualifiedName));
    }

    /// C-4029-6: where a type the runtime registers no codec for goes. A record or an enum gets a generated codec; an
    /// interface or an abstract class gets an OPAQUE entry, which dispatches on the value's runtime class. Any other
    /// class is concrete with nothing to generate: an OPAQUE entry for it would dispatch back to itself and overflow
    /// the stack at the first write, so it goes on the startup checklist instead, where the load check resolves it
    /// through a registered supertype codec (`ArrayList` through `List`) or refuses the load, naming it (`UUID`).
    private void addSweptType(TypeElement te,
                              TypeRef qualifiedName,
                              List<CodecTypeEntry> entries,
                              List<TypeRef> requiredTypes) {
        if (te.getKind() == ElementKind.RECORD || te.getKind() == ElementKind.ENUM || isAbstract(te)) {
            entries.add(buildCodecEntryFromElement(te, qualifiedName));

            return;
        }

        requiredTypes.add(qualifiedName);
    }

    private static boolean isAbstract(TypeElement te) {
        return te.getKind()
                 .isInterface() || te.getModifiers()
                                     .contains(Modifier.ABSTRACT);
    }

    /// Whether an application enum can represent a value this node does not know (#964).
    ///
    /// Framework `@Codec` enums are REQUIRED to declare a last `UNKNOWN` by `CodecProcessor`, because
    /// they are the cluster's own protocol: a node has to keep parsing a consensus or membership
    /// message whose enum field it cannot read. Slice enums are APPLICATION types, so the same rule
    /// would be an API tax on every enum an author ever puts in a durable entity. Here it is opt-in:
    /// declare `UNKNOWN` last and an unrecognised ordinal decodes to it with the rest of the message
    /// intact; leave it off and the decode fails with a typed exception naming the enum and the
    /// ordinal, which drops the message exactly as before but ATTRIBUTABLY.
    ///
    /// To make it mandatory for slice enums too, turn the warning below into a
    /// `Diagnostic.Kind.ERROR` — the generator already emits the correct call for both shapes.
    private boolean declaresUnknownSentinel(TypeElement te) {
        var constants = constantNames(te);

        if (!constants.isEmpty() && "UNKNOWN".equals(constants.getLast())) {
            return true;
        }

        processingEnv.getMessager()
                     .printMessage(Diagnostic.Kind.WARNING,
                                   "Enum " + te.getQualifiedName()
                                  + " crosses the wire as an ordinal but declares no UNKNOWN sentinel,"
                                  + " so a node running an older copy of it cannot decode a constant added"
                                  + " later — the whole message is dropped, with a named error rather than"
                                  + " silently (#964). Append UNKNOWN as the LAST constant to have"
                                  + " unrecognised values decode to it and keep the rest of the message.",
                                   te);

        return false;
    }

    private static List<String> constantNames(TypeElement te) {
        return te.getEnclosedElements()
                 .stream()
                 .filter(enclosed -> enclosed.getKind() == ElementKind.ENUM_CONSTANT)
                 .map(enclosed -> enclosed.getSimpleName()
                                          .toString())
                 .toList();
    }

    private CodecTypeEntry buildCodecEntryFromElement(TypeElement te, TypeRef qualifiedName) {
        if (te.getKind() == ElementKind.ENUM) {
            return CodecTypeEntry.enumType(qualifiedName, declaresUnknownSentinel(te));
        }

        if (te.getKind() == ElementKind.RECORD) {
            var components = te.getRecordComponents()
                               .stream()
                               .map(rc -> ComponentInfo.componentInfo(rc.getSimpleName().toString(),
                                                                      qualifiedTypeOf(rc.asType())))
                               .toList();

            return CodecTypeEntry.record(qualifiedName, components);
        }

        return CodecTypeEntry.opaque(qualifiedName);
    }

    private TypeRef qualifiedTypeOf(TypeMirror type) {
        if (type instanceof DeclaredType dt) {
            return TypeRef.of(dt.asElement().toString());
        }

        return TypeRef.of(type);
    }

    /// A type the runtime already serializes, so the sweep neither generates a codec for it nor lists it (C-4029-5b):
    /// one `FrameworkCodecs` registers (read through [RuntimeCodecs], no list here); `void` or a primitive (javac's
    /// `TypeKind`, see [ProvidedTypes]), whose value crosses the wire as its registered box; or a sealed type whose
    /// every permitted subclass is provided. `FrameworkCodecs` registers the variants, never the sealed parent, so the
    /// last rule is what covers `Option` (through `Some` and `None`) and `Result` (through `Success` and `Failure`).
    /// A platform type the registry does not hold is swept like any other: `DayOfWeek` gets a generated ENUM codec.
    /// The name is the erasure: the registry holds classes.
    private boolean isProvidedByRuntime(TypeRef type) {
        return RuntimeCodecs.isRegistered(type) || ProvidedTypes.isPrimitiveOrVoid(type) || hasOnlyProvidedVariants(type);
    }

    // An array is never sealed, and its name is no element name to look up.
    private boolean hasOnlyProvidedVariants(TypeRef type) {
        return ! type.isArray() && type.declaration(elements)
                                       .map(TypeElement::getPermittedSubclasses)
                                       .filter(permitted -> !permitted.isEmpty())
                                       .map(this::allProvidedByRuntime)
                                       .or(false);
    }

    private boolean allProvidedByRuntime(List<? extends TypeMirror> variants) {
        return variants.stream()
                       .allMatch(variant -> isProvidedByRuntime(qualifiedTypeOf(variant)));
    }
}
