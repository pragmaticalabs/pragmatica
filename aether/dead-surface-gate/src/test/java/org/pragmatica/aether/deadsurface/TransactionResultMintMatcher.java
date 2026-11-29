// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.deadsurface;

import java.util.Map;
import java.util.TreeMap;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ConstantDynamic;
import org.objectweb.asm.Handle;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.pragmatica.cluster.state.kvstore.KVCommand;

/// Counts the mint sites of `KVCommand.TransactionResult` in one compiled class, per INSTRUCTION (#3885, memo check K).
///
/// A site is: (1) an `invokespecial` of `<init>` (a `new`, a `this(...)` delegation, a lambda body); (2) an `invokestatic` of
/// `transactionResult` (the factory call); (3) a `Handle` `REF_newInvokeSpecial` to `<init>` or `REF_invokeStatic` to
/// `transactionResult`, as an `invokedynamic` bootstrap argument or an `ldc` operand, walking `ConstantDynamic` ARGUMENTS to any
/// depth (never a bootstrap method handle: one naming the factory or a constructor cannot link, so it never mints).
final class TransactionResultMintMatcher {
    static final String OWNER = Type.getInternalName(KVCommand.TransactionResult.class);
    private static final String FACTORY = "transactionResult";
    private static final String CONSTRUCTOR = "<init>";

    private TransactionResultMintMatcher() {}

    /// The class's internal name mapped to its site count; empty when the class mints nothing.
    static Map<String, Integer> count(byte[] classBytes) {
        var reader = new ClassReader(classBytes);
        var sites = new int[1];

        reader.accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
                return new SiteCounter(sites);
            }
        }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);

        var result = new TreeMap<String, Integer>();

        if (sites[0] > 0) {
            result.put(reader.getClassName(), sites[0]);
        }

        return result;
    }

    /// Adds `part` into `total`, summing counts of the same class.
    static void merge(Map<String, Integer> total, Map<String, Integer> part) {
        part.forEach((name, sites) -> total.merge(name, sites, Integer::sum));
    }

    private static final class SiteCounter extends MethodVisitor {
        private final int[] sites;

        SiteCounter(int[] sites) {
            super(Opcodes.ASM9);
            this.sites = sites;
        }

        @Override
        public void visitMethodInsn(int opcode, String owner, String name, String descriptor, boolean isInterface) {
            var constructed = opcode == Opcodes.INVOKESPECIAL && CONSTRUCTOR.equals(name);
            var produced = opcode == Opcodes.INVOKESTATIC && FACTORY.equals(name);

            if (OWNER.equals(owner) && (constructed || produced)) {
                sites[0]++;
            }
        }

        @Override
        public void visitInvokeDynamicInsn(String name, String descriptor, Handle bootstrapMethodHandle, Object... bootstrapMethodArguments) {
            for (var argument : bootstrapMethodArguments) {
                visitOperand(argument);
            }
        }

        @Override
        public void visitLdcInsn(Object value) {
            visitOperand(value);
        }

        private void visitOperand(Object operand) {
            if (operand instanceof Handle handle && mints(handle)) {
                sites[0]++;
            } else if (operand instanceof ConstantDynamic dynamic) {
                for (var i = 0; i < dynamic.getBootstrapMethodArgumentCount(); i++) {
                    visitOperand(dynamic.getBootstrapMethodArgument(i));
                }
            }
        }

        private static boolean mints(Handle handle) {
            var constructs = handle.getTag() == Opcodes.H_NEWINVOKESPECIAL && CONSTRUCTOR.equals(handle.getName());
            var produces = handle.getTag() == Opcodes.H_INVOKESTATIC && FACTORY.equals(handle.getName());

            return OWNER.equals(handle.getOwner()) && (constructs || produces);
        }
    }
}
