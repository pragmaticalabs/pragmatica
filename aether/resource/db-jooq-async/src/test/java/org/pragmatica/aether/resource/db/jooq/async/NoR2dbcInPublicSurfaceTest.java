// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.resource.db.jooq.async;

import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.GenericArrayType;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.lang.reflect.TypeVariable;
import java.lang.reflect.WildcardType;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// #3927 (C-3927-1): this module's R2DBC adapter code is private to it. No R2DBC type and no adapter type may appear in a
/// public or protected signature of any class of the module outside the private `internal` package: the module is the
/// supported surface and publishes no R2DBC API.
///
/// Reflection over every class this module puts on the classpath (main and test output) under its own package. The test
/// classes themselves and the `internal` package are the only exclusions.
class NoR2dbcInPublicSurfaceTest {
    private static final String ROOT_PACKAGE = "org.pragmatica.aether.resource.db.jooq.async";
    private static final String INTERNAL_PACKAGE = ROOT_PACKAGE + ".internal";
    private static final List<String> BANNED_PREFIXES = List.of("io.r2dbc.",
                                                                INTERNAL_PACKAGE + ".",
                                                                "org.pragmatica.r2dbc.",
                                                                "org.pragmatica.jooq.r2dbc.",
                                                                "org.pragmatica.postgres.r2dbc.");

    @Test
    void publicAndProtectedSignatures_nameNoR2dbcOrAdapterType() throws Exception {
        var scanned = moduleClasses();

        assertThat(scanned).as("classes scanned under " + ROOT_PACKAGE).isNotEmpty();
        var violations = new ArrayList<String>();
        for (var type : scanned) {
            violations.addAll(violationsOf(type));
        }
        assertThat(violations).as("public/protected signatures naming an R2DBC or adapter type").isEmpty();
    }

    @Test
    void checker_flagsAPublicMethodReturningAnR2dbcConnection() {
        assertThat(violationsOf(Leaky.class)).anyMatch(v -> v.contains("connection()") && v.contains("io.r2dbc.spi.Connection"));
    }

    @Test
    void checker_flagsAProtectedParameterAndAPublicGenericField() {
        assertThat(violationsOf(LeakyParameters.class))
            .anyMatch(v -> v.contains("accept(") && v.contains("io.r2dbc.spi.ConnectionFactory"))
            .anyMatch(v -> v.contains("field") && v.contains("io.r2dbc.spi.Row"));
    }

    @Test
    void checker_ignoresPrivateAndPackagePrivateMembers() {
        assertThat(violationsOf(Quiet.class)).isEmpty();
    }

    // The planted-fixture classes live in this test's own scope: nested in a *Test class, so the module scan skips them.
    public static class Leaky {
        public io.r2dbc.spi.Connection connection() {
            return null;
        }
    }

    public static class LeakyParameters {
        public java.util.List<? extends io.r2dbc.spi.Row> field;

        protected void accept(io.r2dbc.spi.ConnectionFactory factory) {}
    }

    public static class Quiet {
        io.r2dbc.spi.Connection packagePrivate() {
            return null;
        }

        private io.r2dbc.spi.Connection hidden() {
            return null;
        }
    }

    private static List<Class<?>> moduleClasses() throws IOException, URISyntaxException, ClassNotFoundException {
        var loader = Thread.currentThread().getContextClassLoader();
        var result = new ArrayList<Class<?>>();
        Enumeration<URL> roots = loader.getResources(ROOT_PACKAGE.replace('.', '/'));

        while (roots.hasMoreElements()) {
            var root = Paths.get(roots.nextElement().toURI());
            try (Stream<Path> files = Files.walk(root)) {
                for (var file : (Iterable<Path>) files.filter(p -> p.toString().endsWith(".class"))::iterator) {
                    var name = ROOT_PACKAGE + "." + root.relativize(file).toString()
                                                              .replace('/', '.')
                                                              .replace('\\', '.')
                                                              .replaceAll("\\.class$", "");
                    if (inScope(name)) {
                        result.add(Class.forName(name, false, loader));
                    }
                }
            }
        }
        return result;
    }

    private static boolean inScope(String name) {
        var simple = name.substring(ROOT_PACKAGE.length() + 1);
        return ! (name.startsWith(INTERNAL_PACKAGE + ".") || simple.matches("(?s).*Test(\\$.*)?"));
    }

    private static List<String> violationsOf(Class<?> type) {
        var violations = new ArrayList<String>();
        if (! exposed(type.getModifiers())) {
            return violations;
        }
        check(type.getName() + " extends", type.getGenericSuperclass(), violations);
        for (var iface : type.getGenericInterfaces()) {
            check(type.getName() + " implements", iface, violations);
        }
        for (Field f : type.getDeclaredFields()) {
            if (exposed(f.getModifiers())) {
                check(type.getName() + "." + f.getName() + " field", f.getGenericType(), violations);
            }
        }
        for (Constructor<?> c : type.getDeclaredConstructors()) {
            if (exposed(c.getModifiers())) {
                var where = type.getName() + "." + c.getName() + "(...)";
                for (var p : c.getGenericParameterTypes()) {
                    check(where + " parameter", p, violations);
                }
            }
        }
        for (Method m : type.getDeclaredMethods()) {
            if (exposed(m.getModifiers())) {
                var where = type.getName() + "." + m.getName() + "(" + m.getParameterCount() + " params)";
                var named = type.getName() + "." + m.getName() + "()";
                check(where + " return", m.getGenericReturnType(), violations, named);
                for (var p : m.getGenericParameterTypes()) {
                    check(where + " parameter", p, violations, type.getName() + "." + m.getName() + "(");
                }
                for (var e : m.getGenericExceptionTypes()) {
                    check(where + " throws", e, violations, named);
                }
            }
        }
        return violations;
    }

    private static boolean exposed(int modifiers) {
        return Modifier.isPublic(modifiers) || Modifier.isProtected(modifiers);
    }

    private static void check(String where, Type type, List<String> violations) {
        check(where, type, violations, where);
    }

    private static void check(String where, Type type, List<String> violations, String label) {
        if (type == null) {
            return;
        }
        switch (type) {
            case Class<?> c -> {
                if (c.isArray()) {
                    check(where, c.getComponentType(), violations, label);
                } else if (banned(c.getName())) {
                    violations.add(label + " : " + where + " names " + c.getName());
                }
            }
            case ParameterizedType p -> {
                check(where, p.getRawType(), violations, label);
                for (var a : p.getActualTypeArguments()) {
                    check(where, a, violations, label);
                }
            }
            case WildcardType w -> {
                for (var b : w.getUpperBounds()) {
                    check(where, b, violations, label);
                }
                for (var b : w.getLowerBounds()) {
                    check(where, b, violations, label);
                }
            }
            case GenericArrayType g -> check(where, g.getGenericComponentType(), violations, label);
            case TypeVariable<?> v -> {
                for (var b : v.getBounds()) {
                    check(where, b, violations, label);
                }
            }
            default -> {}
        }
    }

    private static boolean banned(String className) {
        return BANNED_PREFIXES.stream().anyMatch(className::startsWith);
    }
}
