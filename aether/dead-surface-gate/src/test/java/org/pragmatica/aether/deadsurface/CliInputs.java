// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.deadsurface;

import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;


/// Input set 1: every field, method and method parameter of the corpus annotated with picocli `@Option` or
/// `@Parameters`. Options of a mixin or an argument group are found where they are declared.
///
/// - `usageHelp`, `versionHelp` and `help` options: read, by picocli itself.
/// - Field: read when any main code loads it.
/// - Annotated setter method: read when its parameter is used; a setter that only stores needs one of the stored
///   fields to be read.
/// - Annotated method parameter: read when the method body loads it.
/// - An annotated method without a body is reported as unread: the check cannot see who consumes it.
final class CliInputs {
    private static final Set<String> ANNOTATIONS = Set.of("Lpicocli/CommandLine$Option;",
                                                          "Lpicocli/CommandLine$Parameters;");

    /// An option with one of these set is answered by picocli itself, so picocli is its reader.
    private static final Set<String> ANSWERED_BY_PICOCLI = Set.of("usageHelp", "versionHelp", "help");

    private CliInputs() {}

    static List<DeclaredInput> scan(InputCorpus corpus) {
        return corpus.classes()
                     .stream()
                     .flatMap(node -> Stream.concat(fields(corpus, node),
                                                    methods(corpus, node)))
                     .toList();
    }

    private static Stream<DeclaredInput> fields(InputCorpus corpus, ClassNode node) {
        return node.fields.stream()
                          .filter(field -> isInput(field.visibleAnnotations))
                          .map(field -> DeclaredInput.declaredInput(node.name,
                                                                    field.name,
                                                                    isAnsweredByPicocli(field.visibleAnnotations) || corpus.isFieldRead(node.name,
                                                                                                                                        field.name)));
    }

    private static Stream<DeclaredInput> methods(InputCorpus corpus, ClassNode node) {
        return node.methods.stream()
                           .flatMap(method -> Stream.concat(setter(corpus, node, method),
                                                            parameters(node, method)));
    }

    private static Stream<DeclaredInput> setter(InputCorpus corpus, ClassNode node, MethodNode method) {
        return Stream.of(method)
                     .filter(candidate -> isInput(candidate.visibleAnnotations))
                     .map(candidate -> DeclaredInput.declaredInput(node.name,
                                                                   candidate.name + "()",
                                                                   isAnsweredByPicocli(candidate.visibleAnnotations) || isSetterValueRead(corpus,
                                                                                                                                          candidate)));
    }

    private static boolean isSetterValueRead(InputCorpus corpus, MethodNode method) {
        var stored = stream(method).filter(FieldInsnNode.class::isInstance)
                           .map(FieldInsnNode.class::cast)
                           .filter(field -> field.getOpcode() == Opcodes.PUTFIELD || field.getOpcode() == Opcodes.PUTSTATIC)
                           .toList();
        var loaded = Type.getArgumentTypes(method.desc).length > 0 && loads(method, firstSlot(method));

        return loaded && (stored.isEmpty() || stored.stream()
                                                    .anyMatch(field -> corpus.isFieldRead(field.owner, field.name)));
    }

    private static Stream<DeclaredInput> parameters(ClassNode node, MethodNode method) {
        var annotations = method.visibleParameterAnnotations;

        if (annotations == null) {
            return Stream.empty();
        }

        return IntStream.range(0, annotations.length)
                        .filter(index -> isInput(annotations[index]))
                        .mapToObj(index -> DeclaredInput.declaredInput(node.name,
                                                                       method.name + "[" + index + "]",
                                                                       loads(method,
                                                                             slot(method, index))));
    }

    private static boolean isInput(List<AnnotationNode> annotations) {
        return annotations != null && annotations.stream()
                                                 .anyMatch(annotation -> ANNOTATIONS.contains(annotation.desc));
    }

    private static boolean isAnsweredByPicocli(List<AnnotationNode> annotations) {
        return annotations.stream()
                          .filter(annotation -> ANNOTATIONS.contains(annotation.desc) && annotation.values != null)
                          .anyMatch(CliInputs::hasHelpAttribute);
    }

    /// ASM lists annotation values as alternating names and values.
    private static boolean hasHelpAttribute(AnnotationNode annotation) {
        return IntStream.range(0,
                               annotation.values.size() / 2)
                        .map(pair -> pair * 2)
                        .anyMatch(name -> ANSWERED_BY_PICOCLI.contains(String.valueOf(annotation.values.get(name))) && Boolean.TRUE.equals(annotation.values.get(name + 1)));
    }

    private static int firstSlot(MethodNode method) {
        return (method.access & Opcodes.ACC_STATIC) == 0
               ? 1
               : 0;
    }

    private static int slot(MethodNode method, int parameter) {
        return firstSlot(method) + Arrays.stream(Type.getArgumentTypes(method.desc))
                                         .limit(parameter)
                                         .mapToInt(Type::getSize)
                                         .sum();
    }

    private static boolean loads(MethodNode method, int slot) {
        return stream(method).anyMatch(instruction -> instruction instanceof VarInsnNode variable
                                                      && variable.var == slot
                                                      && variable.getOpcode() >= Opcodes.ILOAD
                                                      && variable.getOpcode() <= Opcodes.ALOAD);
    }

    private static Stream<AbstractInsnNode> stream(MethodNode method) {
        return Arrays.stream(method.instructions.toArray());
    }
}
