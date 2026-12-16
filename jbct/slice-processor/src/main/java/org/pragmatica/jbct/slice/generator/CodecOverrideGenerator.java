// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.jbct.slice.generator;

import javax.annotation.processing.ProcessingEnvironment;
import javax.lang.model.element.ElementKind;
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
import java.util.stream.Collectors;

import org.pragmatica.jbct.slice.generator.source.ImportTracker;
import org.pragmatica.jbct.slice.generator.source.TransitionalTypeText;
import org.pragmatica.jbct.slice.generator.source.TypeRef;
import org.pragmatica.jbct.slice.model.MethodModel;
import org.pragmatica.jbct.slice.model.SliceModel;
import org.pragmatica.serialization.binary.codegen.BinaryBodyEmitter;
import org.pragmatica.serialization.binary.codegen.BinaryBodyEmitter.FieldKind;

import static org.pragmatica.jbct.slice.generator.NamingHelpers.escapeJavaString;
import static org.pragmatica.jbct.slice.generator.NamingHelpers.capitalize;
import static org.pragmatica.jbct.slice.generator.FactoryClassGenerator.hasWireRequestRecord;
import static org.pragmatica.jbct.slice.generator.FactoryClassGenerator.wireRequestRecordName;


/// Generates the `codec()` override of the slice adapter: plans the types crossing the wire (method parameters and
/// responses, publisher and stream payloads, dependency proxy payloads, resource type arguments) and registers a
/// codec entry for each.
final class CodecOverrideGenerator {
    private static final String CODEC_BODY_INDENT = "                            ";

    private final ProcessingEnvironment processingEnv;
    private final Elements elements;
    private final Types types;

    CodecOverrideGenerator(GeneratorContext context) {
        this.processingEnv = context.processingEnv();
        this.elements = context.elements();
        this.types = context.types();
    }

    /// Holds info needed to generate a TypeCodec entry for a single serializable type. `tagName` is the name its wire
    /// tag derives from: the type's own name, except for a dependency proxy's payload record, which takes the tag of the
    /// record the callee decodes it as.
    private record CodecTypeEntry(String qualifiedName,
                                  String simpleName,
                                  CodecTypeKind kind,
                                  List<ComponentInfo> components,
                                  boolean hasUnknownSentinel,
                                  String tagName) {
        List<BinaryBodyEmitter.Field> fields() {
            return components.stream()
                             .map(ComponentInfo::toField)
                             .toList();
        }

        static CodecTypeEntry record(String qualifiedName, String simpleName, List<ComponentInfo> components) {
            return new CodecTypeEntry(qualifiedName, simpleName, CodecTypeKind.RECORD, components, false, qualifiedName);
        }

        /// A record encoded under another record's tag (#2157 A6-1): the bytes it writes are read as that record.
        static CodecTypeEntry recordTaggedAs(String qualifiedName,
                                             String simpleName,
                                             List<ComponentInfo> components,
                                             String tagName) {
            return new CodecTypeEntry(qualifiedName, simpleName, CodecTypeKind.RECORD, components, false, tagName);
        }

        static CodecTypeEntry enumType(String qualifiedName, String simpleName, boolean hasUnknownSentinel) {
            return new CodecTypeEntry(qualifiedName,
                                      simpleName,
                                      CodecTypeKind.ENUM,
                                      List.of(),
                                      hasUnknownSentinel,
                                      qualifiedName);
        }

        static CodecTypeEntry opaque(String qualifiedName, String simpleName) {
            return new CodecTypeEntry(qualifiedName, simpleName, CodecTypeKind.OPAQUE, List.of(), false, qualifiedName);
        }
    }

    private enum CodecTypeKind {
        RECORD,
        ENUM,
        OPAQUE
    }

    /// A record component of a codec entry: its name, the source type a dispatched value is cast to, and how the shared
    /// body emitter writes and reads it. `kind` follows from the qualified type, before the import tracker shortens it.
    private record ComponentInfo(String name, String typeName, FieldKind kind) {
        BinaryBodyEmitter.Field toField() {
            return new BinaryBodyEmitter.Field(name, kind, null, typeName);
        }
    }

    private ComponentInfo componentInfo(String name, String qualifiedTypeName, ImportTracker importTracker) {
        return new ComponentInfo(name, importTracker.use(qualifiedTypeName), FieldKind.ofTypeName(qualifiedTypeName));
    }

    /// Generate the codec() override for the adapter record.
    /// Returns a SliceCodec composed from TypeCodec entries for all user-defined types this slice transmits.
    void generateCodecOverride(PrintWriter out,
                               SliceModel model,
                               Map<String, List<ProxyMethodInfo>> proxyMethodsCache,
                               ImportTracker importTracker) {
        var plan = collectCodecPlan(model, proxyMethodsCache, importTracker);
        var codecEntries = plan.entries();

        reportTagCollisions(model, codecEntries);
        out.println();
        out.println("            @Override");
        out.println("            public SliceCodec codec(SliceCodec parent) {");
        if (plan.isEmpty()) {
            out.println("                return parent;");
            out.println("            }");

            return;
        }

        out.println("                return SliceCodec.sliceCodec(parent, List.of(");
        for (int i = 0; i < codecEntries.size(); i++) {
            var comma = (i < codecEntries.size() - 1)
                        ? ","
                        : "";

            generateTypeCodecEntry(out, codecEntries.get(i), comma);
        }

        out.println(plan.requiredTypes().isEmpty()
                    ? "                ));"
                    : "                ),");
        generateRequiredTypesArgument(out, plan.requiredTypes(), importTracker);
        out.println("            }");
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
    private void reportTagCollisions(SliceModel model, List<CodecTypeEntry> codecEntries) {
        var byTag = new LinkedHashMap<Integer, String>();

        for (var entry : codecEntries) {
            var name = entry.tagName();
            var existing = byTag.putIfAbsent(CodecTagSpace.hashedTag(name), name);

            if (existing != null && !existing.equals(name)) {
                processingEnv.getMessager()
                             .printMessage(Diagnostic.Kind.ERROR,
                                           "Codec tag collision in slice %s: %s and %s both derive tag %d. Wire tags come from the fully-qualified type name, so rename one of them.".formatted(model.simpleName(),
                                                                                                                                                                                                existing,
                                                                                                                                                                                                name,
                                                                                                                                                                                                CodecTagSpace.hashedTag(name)));
            }
        }
    }

    /// Emit the startup checklist argument of `sliceCodec(parent, codecs, requiredTypes)`.
    ///
    /// These are types the slice must be able to serialize but whose codecs cannot be generated
    /// here — the node has to supply them (`@CodecFor`). Listing them makes their absence fail at
    /// slice load, naming the type, instead of at the first write with `No codec registered`.
    private void generateRequiredTypesArgument(PrintWriter out,
                                               List<String> requiredTypes,
                                               ImportTracker importTracker) {
        if (requiredTypes.isEmpty()) {
            return;
        }

        var classLiterals = requiredTypes.stream().map(name -> name + ".class").collect(Collectors.joining(", "));

        out.println("                    " + importTracker.use("java.util.Set") + ".of(" + classLiterals + "));");
    }

    /// Emit one `TypeCodec` entry. The lambdas are only the frame around the body statements, which come from
    /// [BinaryBodyEmitter]: this factory has no writer or reader of its own (#3920), so a frame is read exactly as the
    /// codec processor's standalone codecs read it, and a field tag that disagrees with the declared type is refused
    /// with `TagMismatchException`.
    private void generateTypeCodecEntry(PrintWriter out, CodecTypeEntry entry, String comma) {
        // Fully-qualify type references: the codec() body lives inside the slice adapter record, which
        // implements the host slice interface. The host's nested Request/Response are inherited member
        // types that shadow single-type imports (JLS 6.5.5.2), so a simple name for an injected slice's
        // Request/Response would silently resolve to the host's types. FQN is always valid and avoids this.
        var name = entry.qualifiedName();

        out.println("                    new SliceCodec.TypeCodec<" + name + ">(" + name + ".class,");
        out.println("                        SliceCodec.deterministicTag(\"" + escapeJavaString(entry.tagName())
                   + "\"),");
        out.println("                        (codec, buf, val) -> {");
        writeBodyStatements(out, entry);
        out.println("                        },");
        out.println("                        (codec, buf) -> {");
        readBodyStatements(out, entry);
        out.println("                        })" + comma);
    }

    private void writeBodyStatements(PrintWriter out, CodecTypeEntry entry) {
        switch (entry.kind()) {
            case RECORD -> BinaryBodyEmitter.writeRecordBody(out, CODEC_BODY_INDENT, "val", entry.fields());
            case ENUM -> BinaryBodyEmitter.writeEnumBody(out, CODEC_BODY_INDENT, "val");
            case OPAQUE -> BinaryBodyEmitter.writeDispatchedBody(out, CODEC_BODY_INDENT, "val");
        }
    }

    private void readBodyStatements(PrintWriter out, CodecTypeEntry entry) {
        // #964: never the raw values()[readCompact(buf)] index. An ordinal past this node's values() array threw
        // AIOOBE, both transport boundaries caught it, and the message was dropped silently and permanently. Which
        // form is emitted depends on whether the application enum can represent a value it does not know, see
        // declaresUnknownSentinel; the emitter takes that as `hasUnknownSentinel`.
        switch (entry.kind()) {
            case RECORD -> BinaryBodyEmitter.readRecordBody(out,
                                                            CODEC_BODY_INDENT,
                                                            entry.qualifiedName(),
                                                            entry.fields());
            case ENUM -> BinaryBodyEmitter.readEnumBody(out,
                                                        CODEC_BODY_INDENT,
                                                        entry.qualifiedName(),
                                                        entry.hasUnknownSentinel());
            case OPAQUE -> BinaryBodyEmitter.readDispatchedBody(out, CODEC_BODY_INDENT, entry.qualifiedName());
        }
    }

    /// The two products of a codec sweep: the entries whose codecs this factory generates, and the
    /// checklist of types it cannot generate but the slice still needs registered somewhere.
    private record CodecPlan(List<CodecTypeEntry> entries, List<String> requiredTypes) {
        boolean isEmpty() {
            return entries.isEmpty() && requiredTypes.isEmpty();
        }
    }

    /// Collect TypeCodec entries for all serializable types in this slice.
    /// Includes method parameter types, response types, multi-param request records, publisher message
    /// types, and the type arguments of resource-qualified factory parameters.
    /// Filters out JDK and Pragmatica framework types.
    private CodecPlan collectCodecPlan(SliceModel model,
                                       Map<String, List<ProxyMethodInfo>> proxyMethodsCache,
                                       ImportTracker importTracker) {
        var seen = new LinkedHashSet<String>();
        var entries = new ArrayList<CodecTypeEntry>();
        var requiredTypes = new ArrayList<String>();

        for (var method : model.methods()) {
            collectParameterCodecEntries(method, model, importTracker, seen, entries);
            collectResponseCodecEntry(method, importTracker, seen, entries);
        }

        collectPublisherMessageCodecEntries(model, importTracker, seen, entries);
        collectStreamEventCodecEntries(model, importTracker, seen, entries);
        collectDependencyProxyCodecEntries(model, proxyMethodsCache, importTracker, seen, entries);
        // Last: a type already reachable from a method signature keeps the entry that walk produced.
        collectResourceTypeArgumentCodecEntries(model, importTracker, seen, entries, requiredTypes);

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
                                                         ImportTracker importTracker,
                                                         Set<String> seen,
                                                         List<CodecTypeEntry> entries,
                                                         List<String> requiredTypes) {
        for (var dep : model.dependencies()) {
            if (dep.isResource() && !dep.isConfigurationSection()) {
                collectTypeArguments(dep.interfaceType(), importTracker, seen, entries, requiredTypes);
            }
        }
    }

    private void collectTypeArguments(TypeMirror resourceType,
                                      ImportTracker importTracker,
                                      Set<String> seen,
                                      List<CodecTypeEntry> entries,
                                      List<String> requiredTypes) {
        if (! (resourceType instanceof DeclaredType dt)) {
            return;
        }

        for (var typeArgument : dt.getTypeArguments()) {
            addResourceTypeArgumentEntry(typeArgument, importTracker, seen, entries, requiredTypes);
        }
    }

    private void addResourceTypeArgumentEntry(TypeMirror typeArgument,
                                              ImportTracker importTracker,
                                              Set<String> seen,
                                              List<CodecTypeEntry> entries,
                                              List<String> requiredTypes) {
        // Type variables and wildcards name no class, so there is nothing to register and nothing to
        // check for at startup either.
        if (! (typeArgument instanceof DeclaredType dt) || !(dt.asElement() instanceof TypeElement te)) {
            return;
        }

        var qualifiedName = getQualifiedTypeName(typeArgument);
        // FrameworkCodecs already registers String, the boxed primitives, List/Set/Map and the
        // org.pragmatica.lang carriers, so those need neither generation nor a checklist entry.
        if (isFrameworkOrJdkType(qualifiedName) || !seen.add(qualifiedName)) {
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
                addResourceTypeArgumentEntry(permitted, importTracker, seen, entries, requiredTypes);
            }

            return;
        }

        if (te.getKind() != ElementKind.RECORD && te.getKind() != ElementKind.ENUM) {
            requiredTypes.add(qualifiedName);

            return;
        }

        entries.add(buildCodecEntryFromElement(te, qualifiedName, importTracker.use(qualifiedName), importTracker));
    }

    private void collectParameterCodecEntries(MethodModel method,
                                              SliceModel model,
                                              ImportTracker importTracker,
                                              Set<String> seen,
                                              List<CodecTypeEntry> entries) {
        if (method.hasNoParams()) {
            return;
        }

        if (method.hasSingleParam()) {
            addCodecEntry(method.parameters().getFirst().type(),
                          importTracker,
                          seen,
                          entries);
        } else {
            // Multi-param: the generated request record — we know its components from the method parameters
            var requestRecordName = capitalize(method.name()) + "Request";
            var fqn = model.packageName() + "." + model.simpleName() + "Factory." + requestRecordName;

            if (seen.add(fqn)) {
                var components = method.parameters()
                                       .stream()
                                       .map(p -> componentInfo(p.name(),
                                                               getQualifiedTypeName(p.type()),
                                                               importTracker))
                                       .toList();

                entries.add(CodecTypeEntry.record(fqn, requestRecordName, components));
            }
            // Also include individual user-defined parameter types
            for (var param : method.parameters()) {
                addCodecEntry(param.type(), importTracker, seen, entries);
            }
        }

        if (hasWireRequestRecord(method)) {
            var wireRecordName = wireRequestRecordName(method);
            var wireFqn = model.packageName() + "." + model.simpleName() + "Factory." + wireRecordName;

            if (seen.add(wireFqn)) {
                var components = method.wireParameters()
                                       .stream()
                                       .map(p -> componentInfo(p.name(),
                                                               getQualifiedTypeName(p.type()),
                                                               importTracker))
                                       .toList();

                entries.add(CodecTypeEntry.record(wireFqn, wireRecordName, components));
            }
        }
    }

    private void collectResponseCodecEntry(MethodModel method,
                                           ImportTracker importTracker,
                                           Set<String> seen,
                                           List<CodecTypeEntry> entries) {
        addCodecEntry(method.responseType(), importTracker, seen, entries);
    }

    private void collectPublisherMessageCodecEntries(SliceModel model,
                                                     ImportTracker importTracker,
                                                     Set<String> seen,
                                                     List<CodecTypeEntry> entries) {
        for (var dep : model.dependencies()) {
            if (dep.isPublisher()) {
                dep.publisherMessageType()
                   .onPresent(msgType -> addCodecEntryByName(msgType, importTracker, seen, entries));
            }
        }
    }

    private void collectStreamEventCodecEntries(SliceModel model,
                                                ImportTracker importTracker,
                                                Set<String> seen,
                                                List<CodecTypeEntry> entries) {
        // From StreamPublisher<T> and StreamAccess<T> dependencies
        for (var dep : model.dependencies()) {
            if (dep.isStreamResource()) {
                dep.streamEventType()
                   .onPresent(eventType -> addCodecEntryByName(eventType, importTracker, seen, entries));
            }
        }
        // From stream subscription methods
        for (var method : model.streamSubscriptionMethods()) {
            method.streamConsumerEventType()
                  .onPresent(eventType -> addCodecEntryByName(eventType, importTracker, seen, entries));
        }
    }

    private void collectDependencyProxyCodecEntries(SliceModel model,
                                                    Map<String, List<ProxyMethodInfo>> proxyMethodsCache,
                                                    ImportTracker importTracker,
                                                    Set<String> seen,
                                                    List<CodecTypeEntry> entries) {
        for (var methodList : proxyMethodsCache.values()) {
            for (var method : methodList) {
                addCodecEntryByName(qualifiedName(method.responseType()), importTracker, seen, entries);
                for (var param : method.params()) {
                    addCodecEntryByName(qualifiedName(param.type()), importTracker, seen, entries);
                }

                addProxyPayloadRecordCodecEntry(model, method, importTracker, seen, entries);
            }
        }
    }

    /// #2157 A6-1: a multi-parameter payload leaves this slice as its factory-level proxy record, so this slice's codec
    /// must encode it, under the callee's tag for the record it decodes the payload as. Without the entry the call fails
    /// with `No codec registered` before it is sent.
    private void addProxyPayloadRecordCodecEntry(SliceModel model,
                                                 ProxyMethodInfo method,
                                                 ImportTracker importTracker,
                                                 Set<String> seen,
                                                 List<CodecTypeEntry> entries) {
        var fqn = model.packageName() + "." + model.simpleName() + "Factory." + method.requestRecordName();

        if (!method.hasPayloadRecord() || !seen.add(fqn)) {
            return;
        }

        var components = method.wireParams()
                               .stream()
                               .map(p -> componentInfo(p.name(),
                                                       qualifiedName(p.type()),
                                                       importTracker))
                               .toList();

        entries.add(CodecTypeEntry.recordTaggedAs(fqn,
                                                  method.requestRecordName(),
                                                  components,
                                                  method.receiverRecordName()));
    }

    /// Add a codec entry from a TypeMirror — can inspect the actual TypeElement for record/enum info.
    private void addCodecEntry(TypeMirror type,
                               ImportTracker importTracker,
                               Set<String> seen,
                               List<CodecTypeEntry> entries) {
        var qualifiedName = getQualifiedTypeName(type);

        if (isFrameworkOrJdkType(qualifiedName) || !seen.add(qualifiedName)) {
            return;
        }

        var simpleName = importTracker.use(qualifiedName);

        if (type instanceof DeclaredType dt) {
            var element = dt.asElement();

            if (element instanceof TypeElement te) {
                entries.add(buildCodecEntryFromElement(te, qualifiedName, simpleName, importTracker));

                return;
            }
        }

        entries.add(CodecTypeEntry.opaque(qualifiedName, simpleName));
    }

    /// Add a codec entry from a qualified name string — looks up the TypeElement via elements utility.
    private void addCodecEntryByName(String qualifiedName,
                                     ImportTracker importTracker,
                                     Set<String> seen,
                                     List<CodecTypeEntry> entries) {
        if (isFrameworkOrJdkType(qualifiedName) || !seen.add(qualifiedName)) {
            return;
        }

        var simpleName = importTracker.use(qualifiedName);
        var te = elements.getTypeElement(qualifiedName);

        if (te != null) {
            entries.add(buildCodecEntryFromElement(te, qualifiedName, simpleName, importTracker));
        } else {
            entries.add(CodecTypeEntry.opaque(qualifiedName, simpleName));
        }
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

    private CodecTypeEntry buildCodecEntryFromElement(TypeElement te,
                                                      String qualifiedName,
                                                      String simpleName,
                                                      ImportTracker importTracker) {
        if (te.getKind() == ElementKind.ENUM) {
            return CodecTypeEntry.enumType(qualifiedName, simpleName, declaresUnknownSentinel(te));
        }

        if (te.getKind() == ElementKind.RECORD) {
            var components = te.getRecordComponents()
                               .stream()
                               .map(rc -> componentInfo(rc.getSimpleName().toString(),
                                                        getQualifiedTypeName(rc.asType()),
                                                        importTracker))
                               .toList();

            return CodecTypeEntry.record(qualifiedName, simpleName, components);
        }

        return CodecTypeEntry.opaque(qualifiedName, simpleName);
    }

    /// TRANSITIONAL (#3931): this emitter keys its codec plan on qualified-name text, see [TransitionalTypeText].
    private static String qualifiedName(TypeRef type) {
        return TransitionalTypeText.qualifiedName(type);
    }

    private String getQualifiedTypeName(TypeMirror type) {
        if (type instanceof DeclaredType dt) {
            return dt.asElement()
                     .toString();
        }

        return type.toString();
    }

    private boolean isFrameworkOrJdkType(String typeName) {
        return typeName.startsWith("java.lang.") || typeName.startsWith("java.util.") || typeName.startsWith("org.pragmatica.lang.") || typeName.equals("void") || typeName.equals("int") || typeName.equals("long") || typeName.equals("boolean") || typeName.equals("double") || typeName.equals("float") || typeName.equals("byte") || typeName.equals("short") || typeName.equals("char") || typeName.equals("byte[]");
    }
}
