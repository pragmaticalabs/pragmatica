// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.deadsurface;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

import org.objectweb.asm.Handle;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.signature.SignatureReader;
import org.objectweb.asm.signature.SignatureVisitor;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.RecordComponentNode;
import org.objectweb.asm.tree.VarInsnNode;


/// Input set 2: the fields of every management request body.
///
/// **The rule.** A management request body is a type that a class of the management package hands, as a `Class` or a
/// `TypeToken`, to a route binder (`withBody`, `jsonBody`, `fromJson`) or to a JSON reader (`readString`, `readBytes`,
/// `deserialize`). Record components of such a type are inputs, and so are those of every record nested in it.
///
/// **Nothing is skipped quietly.** [#scan] reports as a problem, which fails the build: a binding whose type cannot be
/// resolved from the bytecode, a body type that is not a record, a nested type whose fields cannot be listed, and a
/// route binder called outside both the management package and the tooling package.
final class RequestBodyInputs {
    private static final Set<String> ROUTE_BINDERS = Set.of("withBody", "jsonBody", "fromJson");
    private static final Set<String> JSON_READERS = Set.of("readString", "readBytes", "deserialize");
    private static final String TYPE_TOKEN = "org/pragmatica/lang/type/TypeToken";
    private static final Set<String> CONTAINERS = Set.of("org/pragmatica/lang/Option", TYPE_TOKEN);

    private final InputCorpus corpus;
    private final Set<String> bodyTypes = new LinkedHashSet<>();
    private final List<String> problems = new ArrayList<>();

    private RequestBodyInputs(InputCorpus corpus) {
        this.corpus = corpus;
    }

    record Scan(Set<String> bodyTypes, List<DeclaredInput> fields, List<String> problems) {}

    /// `managementPackage` and `toolingPackage` are internal-name prefixes. The tooling package serves its own HTTP API,
    /// not the management API, and is left out on purpose.
    static Scan scan(InputCorpus corpus, String managementPackage, String toolingPackage) {
        var inputs = new RequestBodyInputs(corpus);

        corpus.classes()
              .stream()
              .filter(node -> !node.name.startsWith(toolingPackage))
              .forEach(node -> inputs.bindings(node,
                                               node.name.startsWith(managementPackage)));
        var fields = inputs.fields();

        return new Scan(inputs.bodyTypes, fields, inputs.problems);
    }

    private void bindings(ClassNode node, boolean management) {
        for (var method : node.methods) {
            for (var instruction : method.instructions) {
                if (instruction instanceof MethodInsnNode call) {
                    binding(node, method, call, management);
                } else if (instruction instanceof InvokeDynamicInsnNode indy && bindsByReference(indy, management)) {
                    problems.add("body binding passed as a method reference in " + site(node, method));
                }
            }
        }
    }

    private void binding(ClassNode node, MethodNode method, MethodInsnNode call, boolean management) {
        if (!isBinder(call.owner, call.name, call.desc, management) || isForwarder(method, call)) {
            return;
        }

        if (!management) {
            problems.add("route body bound outside the management and tooling packages in " + site(node, method));

            return;
        }

        var types = previous(call).map(this::types).orElse(List.of());

        if (types.isEmpty()) {
            problems.add("body type of " + call.name + " cannot be resolved in " + site(node, method));
        }

        bodyTypes.addAll(types);
    }

    private static boolean isBinder(String owner, String name, String descriptor, boolean management) {
        var parameters = Type.getArgumentTypes(descriptor);

        if (parameters.length == 0 || !isTypeCarrier(parameters[parameters.length - 1])) {
            return false;
        }

        return ROUTE_BINDERS.contains(name) && owner.startsWith("org/pragmatica/http/") || management
                                                                                           && JSON_READERS.contains(name)
                                                                                           && owner.startsWith("org/pragmatica/");
    }

    private static boolean isTypeCarrier(Type parameter) {
        return "java.lang.Class".equals(parameter.getClassName()) || TYPE_TOKEN.equals(parameter.getInternalName());
    }

    /// An implementation of a binder handing its own parameter on: the type is chosen by its caller, which is scanned.
    private static boolean isForwarder(MethodNode method, MethodInsnNode call) {
        return ROUTE_BINDERS.contains(method.name) && previous(call).filter(VarInsnNode.class::isInstance)
                                                              .isPresent();
    }

    private static boolean bindsByReference(InvokeDynamicInsnNode indy, boolean management) {
        return Stream.of(indy.bsmArgs).anyMatch(argument -> argument instanceof Handle handle
                                                            && handle.getTag() > Opcodes.H_PUTSTATIC
                                                            && isBinder(handle.getOwner(),
                                                                        handle.getName(),
                                                                        handle.getDesc(),
                                                                        management));
    }

    private static Optional<AbstractInsnNode> previous(AbstractInsnNode instruction) {
        var candidate = instruction.getPrevious();

        while (candidate != null && candidate.getOpcode() < 0) {
            candidate = candidate.getPrevious();
        }

        return Optional.ofNullable(candidate);
    }

    /// The types named by the instruction that produced a binder's last argument; empty when it cannot be told.
    private List<String> types(AbstractInsnNode producer) {
        return switch (producer) {
            case LdcInsnNode ldc when ldc.cst instanceof Type type -> List.of(elementName(type));
            case MethodInsnNode call when TYPE_TOKEN.equals(call.owner) && "typeToken".equals(call.name) -> previous(call).map(this::types).orElse(List.of());
            case MethodInsnNode call when"<init>".equals(call.name) -> tokenSubclassTypes(call.owner);
            case FieldInsnNode field when field.getOpcode() == Opcodes.GETSTATIC -> constantTypes(field);
            default -> List.of();
        };
    }

    private static String elementName(Type type) {
        return type.getSort() == Type.ARRAY
               ? type.getElementType()
                     .getInternalName()
               : type.getInternalName();
    }

    private List<String> tokenSubclassTypes(String name) {
        return corpus.find(name)
                     .filter(node -> TYPE_TOKEN.equals(node.superName) && node.signature != null)
                     .map(node -> namedTypes(node.signature, false))
                     .orElse(List.of());
    }

    private List<String> constantTypes(FieldInsnNode constant) {
        return corpus.find(constant.owner)
                     .stream()
                     .flatMap(node -> node.methods.stream())
                     .filter(method -> "<clinit>".equals(method.name))
                     .flatMap(method -> Stream.of(method.instructions.toArray()))
                     .filter(instruction -> instruction instanceof FieldInsnNode store
                                            && store.getOpcode() == Opcodes.PUTSTATIC
                                            && store.name.equals(constant.name))
                     .findFirst()
                     .flatMap(RequestBodyInputs::previous)
                     .map(this::types)
                     .orElse(List.of());
    }

    private static List<String> namedTypes(String signature, boolean isFieldSignature) {
        var names = new ArrayList<String>();
        var visitor = new SignatureVisitor(Opcodes.ASM9) {
            @Override
            public void visitClassType(String name) {
                names.add(name);
            }
        };
        var reader = new SignatureReader(signature);

        if (isFieldSignature) {
            reader.acceptType(visitor);
        } else {
            reader.accept(visitor);
        }

        return names;
    }

    /// Walks the body types and everything nested in them, adding the nested records to [#bodyTypes].
    private List<DeclaredInput> fields() {
        var fields = new ArrayList<DeclaredInput>();
        Deque<String> pending = new ArrayDeque<>(bodyTypes);
        var seen = new LinkedHashSet<String>();

        while (!pending.isEmpty()) {
            var type = pending.removeFirst();

            if (!seen.add(type) || type.startsWith("java/") || CONTAINERS.contains(type)) {
                continue;
            }

            var node = corpus.find(type);

            if (node.filter(candidate -> (candidate.access & Opcodes.ACC_ENUM) != 0).isPresent()) {
                continue;
            }

            if (node.filter(InputCorpus::isRecord).isEmpty()) {
                problems.add("request body type " + type + " is not a record of the corpus: its fields cannot be listed");
                continue;
            }

            for (var component : componentsOf(node.orElseThrow())) {
                fields.add(field(type, component));
                pending.addAll(namedTypes(signatureOf(component), true));
            }
        }

        return fields;
    }

    private static List<RecordComponentNode> componentsOf(ClassNode node) {
        return Optional.ofNullable(node.recordComponents).orElse(List.of());
    }

    private static String signatureOf(RecordComponentNode component) {
        return component.signature != null
               ? component.signature
               : component.descriptor;
    }

    private DeclaredInput field(String owner, RecordComponentNode component) {
        var read = corpus.isCalled(owner, component.name, "()" + component.descriptor) || corpus.isFieldRead(owner,
                                                                                                             component.name);

        return DeclaredInput.declaredInput(owner, component.name, read);
    }

    private static String site(ClassNode node, MethodNode method) {
        return node.name.replace('/', '.') + "#" + method.name;
    }
}
