package org.pragmatica.aether.pg.parser;

import java.io.IOException;
import java.net.JarURLConnection;
import java.net.URI;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.Enumeration;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

/// #4345: the grammar is read in a static initializer that can run inside javac, where other loaders over the same
/// jar come and go. Reading it must not go through the JVM-shared `jar:` cache.
class PostgresGrammarJarCacheTest {
    private static final String CLASS_NAME = "org.pragmatica.aether.pg.parser.PostgresGrammar";
    private static final String CLASS_ENTRY = "org/pragmatica/aether/pg/parser/PostgresGrammar.class";
    private static final String GRAMMAR_ENTRY = "org/pragmatica/aether/pg/parser/postgres.peg";

    @TempDir
    Path dir;

    @Test
    void close_afterTheGrammarWasRead_leavesTheSharedJarUsable() throws Exception {
        var jar = parserJar();
        var entry = URI.create("jar:" + jar + "!/" + GRAMMAR_ENTRY).toURL();
        var shared = ((JarURLConnection) entry.openConnection()).getJarFile();

        try (var loader = new URLClassLoader(new URL[]{jar}, new HidingParser())) {
            var parser = Class.forName(CLASS_NAME, true, loader);

            assertThat(parser.getClassLoader()).isSameAs(loader);
            assertThat(parser.getField("GRAMMAR").get(null)).isEqualTo(PostgresGrammar.GRAMMAR);
        }

        assertThat(shared.getEntry(GRAMMAR_ENTRY)).isNotNull();
    }

    private URL parserJar() throws IOException {
        var jar = Files.createTempFile(dir, "parser", ".jar");

        try (var out = new JarOutputStream(Files.newOutputStream(jar))) {
            add(out, CLASS_ENTRY);
            add(out, GRAMMAR_ENTRY);
        }

        return jar.toUri().toURL();
    }

    private static void add(JarOutputStream out, String name) throws IOException {
        out.putNextEntry(new JarEntry(name));

        try (var in = PostgresGrammarJarCacheTest.class.getClassLoader().getResourceAsStream(name)) {
            in.transferTo(out);
        }

        out.closeEntry();
    }

    /// The test class loader without the class and resource under test, so the jar loader must supply both.
    private static final class HidingParser extends ClassLoader {
        private HidingParser() {
            super(PostgresGrammarJarCacheTest.class.getClassLoader());
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (name.equals(CLASS_NAME)) {
                throw new ClassNotFoundException(name);
            }

            return super.loadClass(name, resolve);
        }

        @Override
        public URL getResource(String name) {
            return name.equals(GRAMMAR_ENTRY)
                   ? null
                   : super.getResource(name);
        }

        @Override
        public Enumeration<URL> getResources(String name) throws IOException {
            return name.equals(GRAMMAR_ENTRY)
                   ? Collections.emptyEnumeration()
                   : super.getResources(name);
        }
    }
}
