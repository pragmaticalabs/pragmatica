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
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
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
    private static final long POISON_LIMIT_NANOS = TimeUnit.SECONDS.toNanos(60);

    @TempDir
    Path dir;

    @Test
    void grammar_sharedJarClosedUnderTheCache_isTheRealGrammar() throws Exception {
        var jar = parserJar();

        poisonSharedJarCache(jar);
        try (var loader = new URLClassLoader(new URL[]{jar}, new HidingParser())) {
            var parser = Class.forName(CLASS_NAME, true, loader);

            assertThat(parser.getClassLoader()).isSameAs(loader);
            assertThat(parser.getField("GRAMMAR").get(null)).isEqualTo(PostgresGrammar.GRAMMAR);
        }
    }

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

        return jar.toUri()
                  .toURL();
    }

    private static void add(JarOutputStream out, String name) throws IOException {
        out.putNextEntry(new JarEntry(name));
        try (var in = PostgresGrammarJarCacheTest.class.getClassLoader().getResourceAsStream(name)) {
            in.transferTo(out);
        }

        out.closeEntry();
    }

    /// The end state is deterministic (the closed instance stays cached until the JVM exits); reaching it takes a
    /// race, so it is retried until observed.
    private static void poisonSharedJarCache(URL jar) throws Exception {
        var deadline = System.nanoTime() + POISON_LIMIT_NANOS;

        while (!sharedJarIsClosed(jar)) {
            assertThat(System.nanoTime()).describedAs("the shared jar cache was never poisoned").isLessThan(deadline);
            readWhileAnotherLoaderCloses(jar);
        }
    }

    private static void readWhileAnotherLoaderCloses(URL jar) throws Exception {
        var stop = new AtomicBoolean();
        var otherModule = Thread.ofPlatform().start(() -> readAndCloseUntil(jar, stop));

        try {
            for (var i = 0; i < 100; i++) {
                sharedJarIsClosed(jar);
            }
        } finally {
            stop.set(true);
            otherModule.join();
        }
    }

    private static void readAndCloseUntil(URL jar, AtomicBoolean stop) {
        while (!stop.get()) {
            try (var loader = new URLClassLoader(new URL[]{jar}, ClassLoader.getPlatformClassLoader());
                 var in = loader.getResourceAsStream(GRAMMAR_ENTRY)) {
            // closing the stream and the loader is the whole point
            } catch (IOException | IllegalStateException | NullPointerException _) {
            // losing the race is expected here
            }
        }
    }

    private static boolean sharedJarIsClosed(URL jar) throws IOException {
        try {
            ((JarURLConnection) URI.create("jar:" + jar + "!/" + GRAMMAR_ENTRY).toURL().openConnection()).getJarFile();

            return false;
        } catch (IllegalStateException _) {
            return true;
        } catch (NullPointerException _) {
            // the JDK's other outcome of the same race: the jar left the cache in the middle of connect()
            return false;
        }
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
