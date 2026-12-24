// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.deadsurface;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;


/// The compiled corpus of the #4545 input-reader check: every class of the given roots, and the reads found in them.
///
/// Only methods that something can call are searched, see [CalledMethods]. What counts as a read there:
/// - a field load (`GETFIELD`/`GETSTATIC`, or a field handle of a lambda), attributed to the class that declares the
///   field, so a subclass reading an inherited option counts;
/// - a method call or method reference, used for record accessors.
///
/// What does not count: anything inside the declaring class's own `equals`, `hashCode` or `toString`; its constructor;
/// a record accessor reading its own component; and the method handles `java.lang.runtime.ObjectMethods` is given to
/// generate a record's `equals`/`hashCode`/`toString`.
final class InputCorpus {
    private static final Set<String> IDENTITY_METHODS = Set.of("equals", "hashCode", "toString");
    private static final String OBJECT_METHODS = "java/lang/runtime/ObjectMethods";

    /// Name to every compiled copy: two modules may generate the same class, and each copy is examined.
    private final Map<String, List<ClassNode>> classes;
    private final Set<String> fieldReads = new HashSet<>();
    private final Set<String> calls = new HashSet<>();
    private final Set<String> unloadableTypes;

    private InputCorpus(Map<String, List<ClassNode>> classes) {
        this.classes = classes;
        var reachable = CalledMethods.of(classes);
        var called = reachable.methods();

        this.unloadableTypes = reachable.unloadable();
        for (var caller : classes()) {
            caller.methods.stream().filter(called::contains).forEach(method -> indexReads(caller, method));
        }
    }

    static InputCorpus read(List<Path> roots) {
        var classes = new LinkedHashMap<String, List<ClassNode>>();

        roots.forEach(root -> BytecodeReachability.forEachClassFile(root, bytes -> add(classes, bytes)));

        return new InputCorpus(classes);
    }

    private static void add(Map<String, List<ClassNode>> classes, byte[] bytes) {
        var node = new ClassNode();

        new ClassReader(bytes).accept(node, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        if (node.name.endsWith("module-info") || node.name.endsWith("package-info")) {
            return;
        }

        classes.computeIfAbsent(node.name, key -> new ArrayList<>()).add(node);
    }

    /// A record's generated `equals`/`hashCode`/`toString`: it names every component and reads none for any purpose.
    static boolean isGeneratedIdentity(InvokeDynamicInsnNode indy) {
        return OBJECT_METHODS.equals(indy.bsm.getOwner());
    }

    Set<String> unloadableTypes() {
        return unloadableTypes;
    }

    Collection<ClassNode> classes() {
        return classes.values()
                      .stream()
                      .flatMap(List::stream)
                      .toList();
    }

    Optional<ClassNode> find(String internalName) {
        return Optional.ofNullable(classes.get(internalName)).map(List::getFirst);
    }

    static boolean isRecord(ClassNode node) {
        return "java/lang/Record".equals(node.superName);
    }

    boolean isFieldRead(String owner, String name) {
        return fieldReads.contains(owner + "#" + name);
    }

    /// A call of `name` on the class itself or on any supertype of it (an accessor reached through an interface).
    boolean isCalled(String owner, String name, String descriptor) {
        return calls.contains(owner + "#" + name + descriptor) || supertypes(owner).anyMatch(parent -> isCalled(parent,
                                                                                                                name,
                                                                                                                descriptor));
    }

    private Stream<String> supertypes(String owner) {
        return find(owner).stream()
                   .flatMap(node -> Stream.concat(Stream.ofNullable(node.superName),
                                                  node.interfaces.stream()));
    }

    private void indexReads(ClassNode caller, MethodNode method) {
        for (var instruction : method.instructions) {
            index(caller, method, instruction);
        }
    }

    private void index(ClassNode caller, MethodNode method, AbstractInsnNode instruction) {
        switch (instruction) {
            case FieldInsnNode field when field.getOpcode() == Opcodes.GETFIELD || field.getOpcode() == Opcodes.GETSTATIC -> fieldRead(caller,
                                                                                                                                       method,
                                                                                                                                       field.owner,
                                                                                                                                       field.name);
            case MethodInsnNode call -> called(caller, method, call.owner, call.name, call.desc);
            case InvokeDynamicInsnNode indy when!isGeneratedIdentity(indy) -> handles(caller, method, indy);
            default -> {}
        }
    }

    private void handles(ClassNode caller, MethodNode method, InvokeDynamicInsnNode indy) {
        for (var argument : indy.bsmArgs) {
            if (argument instanceof Handle handle && handle.getTag() <= Opcodes.H_PUTSTATIC) {
                fieldRead(caller, method, handle.getOwner(), handle.getName());
            } else if (argument instanceof Handle handle) {
                called(caller, method, handle.getOwner(), handle.getName(), handle.getDesc());
            }
        }
    }

    private void called(ClassNode caller, MethodNode method, String owner, String name, String descriptor) {
        var ownIdentity = owner.equals(caller.name) && IDENTITY_METHODS.contains(method.name);
        var itself = owner.equals(caller.name) && method.name.equals(name) && method.desc.equals(descriptor);

        if (!ownIdentity && !itself) {
            calls.add(owner + "#" + name + descriptor);
        }
    }

    private void fieldRead(ClassNode caller, MethodNode method, String owner, String name) {
        var declaring = declaringClass(owner, name);

        if (declaring.filter(node -> !isDeclarationRead(caller, method, node, name)).isPresent()) {
            fieldReads.add(declaring.orElseThrow().name + "#" + name);
        }
    }

    private static boolean isDeclarationRead(ClassNode caller, MethodNode method, ClassNode declaring, String name) {
        if (!caller.name.equals(declaring.name)) {
            return false;
        }

        var ownAccessor = isRecord(caller) && method.name.equals(name) && method.desc.startsWith("()");

        return ownAccessor || IDENTITY_METHODS.contains(method.name) || "<init>".equals(method.name);
    }

    private Optional<ClassNode> declaringClass(String owner, String field) {
        return find(owner).flatMap(node -> node.fields.stream()
                                                      .anyMatch(candidate -> candidate.name.equals(field))
                                           ? Optional.of(node)
                                           : declaringClass(node.superName, field));
    }
}
