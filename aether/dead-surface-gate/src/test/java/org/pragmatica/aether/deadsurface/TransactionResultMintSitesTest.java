// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.deadsurface;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Consumer;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.ConstantDynamic;
import org.objectweb.asm.Handle;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.pragmatica.aether.deadsurface.mintfixture.NewFixture;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// #3885 Fmint (memo checks H and K): the multiset of `KVCommand.TransactionResult` mint sites in the compiled main classes of the
/// default reactor equals the allow-list, counted by a matcher ([TransactionResultMintMatcher]) whose control holds every form that
/// compiles to a mint. Each input is pinned by something other than the scan's own output: the roots by the module tree, the matcher
/// branches by a counting fixture each, the expected map by the memo's hand table (post-M1), typed below, never from a printout.
///
/// Mutants: M17 adds `new KVCommand.TransactionResult(id, true)` to `WriteEvidence`; M17b adds a
/// `KVCommand.TransactionResult::transactionResult` reference in an aether-stream class. Each must turn
/// [#corpus_mintSites_equalTheAllowList] red, and M17b shows the corpus reaches aether.
class TransactionResultMintSitesTest {
    private static final String KVSTORE_PACKAGE = "org/pragmatica/cluster/state/kvstore/";
    private static final String FIXTURE_PACKAGE = "org/pragmatica/aether/deadsurface/mintfixture/";
    private static final String RESULT_DESCRIPTOR = "(Ljava/lang/String;Lorg/pragmatica/lang/Option;)L" + TransactionResultMintMatcher.OWNER + ";";
    private static final Handle FACTORY_HANDLE = new Handle(Opcodes.H_INVOKESTATIC,
                                                            TransactionResultMintMatcher.OWNER,
                                                            "transactionResult",
                                                            RESULT_DESCRIPTOR,
                                                            false);
    private static final Handle CONSTRUCTOR_HANDLE = new Handle(Opcodes.H_NEWINVOKESPECIAL,
                                                                TransactionResultMintMatcher.OWNER,
                                                                "<init>",
                                                                "(Ljava/lang/String;Z)V",
                                                                false);
    private static final Handle BOOTSTRAP = new Handle(Opcodes.H_INVOKESTATIC,
                                                       "java/lang/invoke/ConstantBootstraps",
                                                       "invoke",
                                                       "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/Class;Ljava/lang/invoke/MethodHandle;[Ljava/lang/Object;)Ljava/lang/Object;",
                                                       false);

    // --- the control: one fixture per matcher branch, exact ----------------------------------------------------------------

    /// The fixture map is typed from the memo's list: the eleven fixture classes, `ReadOnlyFixture` absent (counting what must not
    /// be there) and `NestedRecordFixture` absent (its nested record carries the site). Mutation: drop any matcher branch and its
    /// fixture row goes red.
    @Test
    void control_everyMatcherBranch_countsItsFixtureExactly() throws Exception {
        var counted = new TreeMap<String, Integer>();

        forEachClassFile(fixtureDirectory(), bytes -> TransactionResultMintMatcher.merge(counted, TransactionResultMintMatcher.count(bytes)));
        generatedFixtures().forEach(bytes -> TransactionResultMintMatcher.merge(counted, TransactionResultMintMatcher.count(bytes)));

        assertEquals(expectedFixtureMap(), counted);
    }

    private static Map<String, Integer> expectedFixtureMap() {
        var expected = new TreeMap<String, Integer>();

        expected.put(FIXTURE_PACKAGE + "NewFixture", 1);
        expected.put(FIXTURE_PACKAGE + "QualifiedNewFixture", 1);
        expected.put(FIXTURE_PACKAGE + "CtorRefFixture", 2);
        expected.put(FIXTURE_PACKAGE + "FactoryFixture", 1);
        expected.put(FIXTURE_PACKAGE + "FactoryRefFixture", 1);
        expected.put(FIXTURE_PACKAGE + "LambdaFixture", 1);
        expected.put(FIXTURE_PACKAGE + "NestedRecordFixture$Inner", 1);
        expected.put(FIXTURE_PACKAGE + "LdcHandleFixture", 1);
        expected.put(FIXTURE_PACKAGE + "LdcCondyFixture", 1);
        expected.put(FIXTURE_PACKAGE + "IndyNestedCondyFixture", 1);
        return expected;
    }

    private static Path fixtureDirectory() throws Exception {
        return Path.of(NewFixture.class.getResource("NewFixture.class").toURI()).getParent();
    }

    /// The three forms no Java source compiles to, built with ASM and passed to the matcher as bytes, never loaded.
    private static List<byte[]> generatedFixtures() {
        var nestedInner = new ConstantDynamic("inner", "Ljava/lang/Object;", BOOTSTRAP, FACTORY_HANDLE);
        var nestedOuter = new ConstantDynamic("outer", "Ljava/lang/Object;", BOOTSTRAP, nestedInner);

        return List.of(fixtureClass("LdcHandleFixture", mv -> mv.visitLdcInsn(CONSTRUCTOR_HANDLE)),
                       fixtureClass("LdcCondyFixture", mv -> mv.visitLdcInsn(new ConstantDynamic("c", "Ljava/lang/Object;", BOOTSTRAP, FACTORY_HANDLE))),
                       fixtureClass("IndyNestedCondyFixture",
                                    mv -> mv.visitInvokeDynamicInsn("run", "()Ljava/lang/Object;", BOOTSTRAP, nestedOuter)));
    }

    private static byte[] fixtureClass(String simpleName, Consumer<MethodVisitor> body) {
        var writer = new ClassWriter(0);

        writer.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, FIXTURE_PACKAGE + simpleName, null, "java/lang/Object", null);

        var method = writer.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "mint", "()V", null, null);

        method.visitCode();
        body.accept(method);
        method.visitInsn(Opcodes.POP);
        method.visitInsn(Opcodes.RETURN);
        method.visitMaxs(1, 0);
        method.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    // --- the corpus: roots from the module tree, the map from the memo's hand table -----------------------------------------

    /// The roots ARE a list computed from the module tree, not from the scan: every leaf module of the DOM reading of
    /// `aether/pom.xml` that has `src/main/java`, mapped to `target/classes`, plus the one cluster code source. Each root exists and
    /// yields at least one class file; an empty or missing root fails here, and no declared module lacks its production output.
    @Test
    void corpus_everyRoot_existsAndYieldsAClassFile() throws Exception {
        var roots = corpusRoots();
        var empty = new ArrayList<Path>();

        for (var root : roots) {
            var classFiles = new int[1];

            forEachClassFile(root, _ -> classFiles[0]++);

            if (classFiles[0] == 0) {
                empty.add(root);
            }
        }

        assertTrue(empty.isEmpty(), "roots that yield no class file: " + empty);
        assertTrue(ReactorRoots.missingProductionOutput().isEmpty(), "a declared module with sources and no target/classes: " + ReactorRoots.missingProductionOutput());
        assertTrue(roots.contains(clusterCodeSource()), "the cluster code source is a root: " + roots);
    }

    /// The post-M1 hand table (memo section 2.2 "After M1"): the record's own class holds two sites (the delegating constructor's
    /// `this(...)` and the factory's `new`); `KVStore` holds two factory calls (`handleLeaderTransaction`, `handleFencedWrite`); the
    /// generated wire decoder holds one. A mismatch is stop-and-explain, never a pin update.
    @Test
    void corpus_mintSites_equalTheAllowList() throws Exception {
        var counted = new TreeMap<String, Integer>();

        for (var root : corpusRoots()) {
            forEachClassFile(root, bytes -> TransactionResultMintMatcher.merge(counted, TransactionResultMintMatcher.count(bytes)));
        }

        assertEquals(Map.of(TransactionResultMintMatcher.OWNER, 2,
                            Type.getInternalName(KVStore.class), 2,
                            KVSTORE_PACKAGE + "KVCommand_TransactionResultCodec", 1),
                     counted);
    }

    private static List<Path> corpusRoots() throws Exception {
        var roots = new ArrayList<Path>();

        for (var module : leafModules()) {
            if (Files.isDirectory(module.resolve("src/main/java"))) {
                roots.add(module.resolve("target/classes"));
            }
        }

        roots.add(clusterCodeSource());
        return roots;
    }

    private static Path clusterCodeSource() throws Exception {
        return Path.of(KVCommand.TransactionResult.class.getProtectionDomain().getCodeSource().getLocation().toURI());
    }

    // --- seams to #3885 M1d -------------------------------------------------------------------------------------------------
    //
    // `BytecodeReachability.forEachClassFile` and `ReactorRootsTest.reachableLeafModules` are private before M1d, which makes them
    // package-private. Until then this class reaches them through reflection; M1d replaces the three helpers below with direct calls
    // and deletes the tripwire.

    /// Tripwire for today's visibility: both members are private. It goes red when M1d widens them; then call them directly and
    /// delete the reflection seams and this test.
    @Test
    void today_walkerAndLeafModules_arePrivate() throws Exception {
        assertTrue(Modifier.isPrivate(walker().getModifiers()), "M1d widened forEachClassFile: call it directly, delete the seams");
        assertTrue(Modifier.isPrivate(leafModulesMethod().getModifiers()), "M1d widened reachableLeafModules: call it directly, delete the seams");
    }

    private static void forEachClassFile(Path root, Consumer<byte[]> sink) throws Exception {
        var consumerType = Class.forName(BytecodeReachability.class.getName() + "$ClassBytesConsumer");
        var consumer = Proxy.newProxyInstance(consumerType.getClassLoader(),
                                              new Class<?>[]{consumerType},
                                              (_, _, arguments) -> {
                                                  sink.accept((byte[]) arguments[0]);
                                                  return null;
                                              });

        walker().invoke(null, root, consumer);
    }

    @SuppressWarnings("unchecked")
    private static Set<Path> leafModules() throws Exception {
        return (Set<Path>) leafModulesMethod().invoke(null, ReactorRoots.aetherRoot());
    }

    private static Method walker() throws Exception {
        var consumerType = Class.forName(BytecodeReachability.class.getName() + "$ClassBytesConsumer");
        var method = BytecodeReachability.class.getDeclaredMethod("forEachClassFile", Path.class, consumerType);

        method.setAccessible(true);
        return method;
    }

    private static Method leafModulesMethod() throws Exception {
        var method = ReactorRootsTest.class.getDeclaredMethod("reachableLeafModules", Path.class);

        method.setAccessible(true);
        return method;
    }
}
