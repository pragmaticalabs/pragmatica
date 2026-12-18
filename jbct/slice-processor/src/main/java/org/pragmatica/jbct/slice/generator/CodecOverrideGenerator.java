// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.jbct.slice.generator;

import javax.annotation.processing.ProcessingEnvironment;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.TypeElement;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.TypeMirror;
import javax.lang.model.util.Elements;
import javax.lang.model.util.Types;
import javax.tools.Diagnostic;
import java.io.PrintWriter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.pragmatica.jbct.slice.generator.source.Code;
import org.pragmatica.jbct.slice.generator.source.SourceWriter;
import org.pragmatica.jbct.slice.generator.source.TypeRef;
import org.pragmatica.jbct.slice.model.MethodModel;
import org.pragmatica.jbct.slice.model.SliceModel;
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

        return new CodecPlan(entries, requiredTypes);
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
        for (var dep : model.dependencies()) {
            if (dep.isResource() && !dep.isConfigurationSection()) {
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
        for (var dep : model.dependencies()) {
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
        for (var dep : model.dependencies()) {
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
        var constants = te.getEnclosedElements()
                          .stream()
                          .filter(enclosed -> enclosed.getKind() == ElementKind.ENUM_CONSTANT)
                          .map(enclosed -> enclosed.getSimpleName()
                                                   .toString())
                          .toList();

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
