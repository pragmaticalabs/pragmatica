// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.deadsurface;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;


/// The methods of the corpus that something can call. A read inside any other method is not a reader: a field consulted
/// only by a method nobody calls has no effect at all.
///
/// Taken as called without a caller in the corpus: constructors and static initializers, `static main`, a method with a
/// runtime-visible annotation (picocli and the like call it by reflection), and a method that overrides one of a type
/// outside the corpus (the JDK and libraries call it). From those, calls and method references are followed; a call on a
/// type also reaches every override in the corpus subtypes.
///
/// Both directions of error remain. Taken as called is not proven called. And a method that only reflection calls, with
/// no runtime annotation, is taken as uncalled.
final class CalledMethods {
    private final Map<String, List<ClassNode>> corpus;
    private final Map<String, List<String>> subtypes = new HashMap<>();
    private final Map<String, Set<String>> externalSignatures = new HashMap<>();
    private final Set<MethodNode> called = new LinkedHashSet<>();
    private final Deque<MethodNode> pending = new ArrayDeque<>();

    private CalledMethods(Map<String, List<ClassNode>> corpus) {
        this.corpus = corpus;
        copies().forEach(node -> supertypes(node).forEach(parent -> subtypes.computeIfAbsent(parent,
                                                                                             key -> new ArrayList<>())
                                                                            .add(node.name)));
    }

    static Set<MethodNode> of(Map<String, List<ClassNode>> corpus) {
        var methods = new CalledMethods(corpus);

        methods.copies().forEach(methods::addRoots);
        methods.follow();

        return methods.called;
    }

    private void addRoots(ClassNode node) {
        node.methods.stream().filter(CalledMethods::isEntryPoint).forEach(this::reach);
        external(node.name).forEach(signature -> declared(node.name, signature).forEach(this::reach));
    }

    private static boolean isEntryPoint(MethodNode method) {
        var main = "main".equals(method.name) && "([Ljava/lang/String;)V".equals(method.desc) && (method.access & Opcodes.ACC_STATIC) != 0;
        var annotated = method.visibleAnnotations != null && !method.visibleAnnotations.isEmpty();

        return main || annotated || method.name.startsWith("<");
    }

    private void reach(MethodNode method) {
        if (called.add(method)) {
            pending.add(method);
        }
    }

    private void follow() {
        while (!pending.isEmpty()) {
            for (var instruction : pending.removeFirst().instructions) {
                if (instruction instanceof MethodInsnNode call) {
                    invoke(call.owner, call.name + call.desc);
                } else if (instruction instanceof InvokeDynamicInsnNode indy) {
                    handles(indy);
                }
            }
        }
    }

    private void handles(InvokeDynamicInsnNode indy) {
        if (InputCorpus.isGeneratedIdentity(indy)) {
            return;
        }

        for (var argument : indy.bsmArgs) {
            if (argument instanceof Handle handle && handle.getTag() > Opcodes.H_PUTSTATIC) {
                invoke(handle.getOwner(),
                       handle.getName() + handle.getDesc());
            }
        }
    }

    private void invoke(String owner, String signature) {
        var seen = new LinkedHashSet<String>();
        Deque<String> types = new ArrayDeque<>(List.of(owner));

        while (!types.isEmpty()) {
            var type = types.removeFirst();

            if (seen.add(type)) {
                declared(type, signature).forEach(this::reach);
                types.addAll(subtypes.getOrDefault(type, List.of()));
            }
        }
    }

    /// The corpus methods that run for `signature` on `type`: its own, or else the inherited ones.
    private List<MethodNode> declared(String type, String signature) {
        return corpus.getOrDefault(type,
                                   List.of())
                     .stream()
                     .flatMap(node -> declared(node, signature))
                     .toList();
    }

    private Stream<MethodNode> declared(ClassNode node, String signature) {
        var own = node.methods.stream().filter(method -> signature.equals(method.name + method.desc)).toList();

        return own.isEmpty()
               ? supertypes(node).flatMap(parent -> declared(parent, signature).stream())
               : own.stream();
    }

    private Stream<ClassNode> copies() {
        return corpus.values()
                     .stream()
                     .flatMap(List::stream);
    }

    private static Stream<String> supertypes(ClassNode node) {
        return Stream.concat(Stream.ofNullable(node.superName), node.interfaces.stream());
    }

    /// Overridable methods that any supertype of `type` from outside the corpus declares.
    private Set<String> external(String type) {
        var known = externalSignatures.get(type);

        if (known != null) {
            return known;
        }

        var signatures = new LinkedHashSet<String>();
        var node = Optional.ofNullable(corpus.get(type)).map(List::getFirst).orElseGet(() -> load(type));

        if (!corpus.containsKey(type)) {
            signatures.addAll(overridable(node.methods));
        }

        supertypes(node).forEach(parent -> signatures.addAll(external(parent)));
        externalSignatures.put(type, signatures);

        return signatures;
    }

    private static List<String> overridable(Collection<MethodNode> methods) {
        return methods.stream()
                      .filter(method -> (method.access & (Opcodes.ACC_STATIC | Opcodes.ACC_PRIVATE)) == 0)
                      .filter(method -> !method.name.startsWith("<"))
                      .map(method -> method.name + method.desc)
                      .toList();
    }

    /// A type that cannot be loaded would hide its callbacks, and their reads with them: fail instead.
    private static ClassNode load(String type) {
        try (var bytes = ClassLoader.getSystemResourceAsStream(type + ".class")) {
            if (bytes == null) {
                throw new IllegalStateException("Supertype " + type + " is not on the test classpath");
            }

            var node = new ClassNode();

            new ClassReader(bytes).accept(node, ClassReader.SKIP_CODE);

            return node;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
