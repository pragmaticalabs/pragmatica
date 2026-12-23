package org.pragmatica.terra.maven;

import java.io.IOException;
import java.net.JarURLConnection;
import java.net.URI;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;


/// #4345: parallel Maven modules load the plugin through their own class loaders over one jar. A loader closing
/// while another one reads through the JVM-shared `jar:` cache can leave a CLOSED `JarFile` in that cache for good.
/// The launcher templates must be read past that cache, from a real jar.
class DistributionJarCacheTest {
    private static final String CLASS_NAME = "org.pragmatica.terra.maven.Distribution";
    private static final String LAUNCHER_ENTRY = "launchers/terra";
    private static final String LAUNCHER_WINDOWS_ENTRY = "launchers/terra.cmd";
    private static final long POISON_LIMIT_NANOS = TimeUnit.SECONDS.toNanos(60);

    @TempDir
    Path dir;

    @Test
    void writeLaunchers_sharedJarClosedUnderTheCache_copiesTheTemplates() throws Exception {
        var jar = pluginJar(true);
        var out = dir.resolve("out");

        poisonSharedJarCache(jar);
        try (var loader = new JarFirstLoader(jar)) {
            assertThatCode(() -> writeLaunchers(loader, out)).doesNotThrowAnyException();
        }

        assertThat(out.resolve("bin/terra")).hasBinaryContent(classpathBytes(LAUNCHER_ENTRY));
        assertThat(out.resolve("bin/terra.cmd")).hasBinaryContent(classpathBytes(LAUNCHER_WINDOWS_ENTRY));
    }

    @Test
    void writeLaunchers_templateAbsent_failsNamingTheMissingTemplate() throws Exception {
        var jar = pluginJar(false);

        try (var loader = new JarFirstLoader(jar)) {
            assertThatCode(() -> writeLaunchers(loader,
                                                dir.resolve("out"))).rootCause()
                          .isInstanceOf(NullPointerException.class)
                          .hasMessage("Missing launcher template");
        }
    }

    private static void writeLaunchers(ClassLoader loader, Path directory) throws ReflectiveOperationException {
        var method = Class.forName(CLASS_NAME, true, loader).getDeclaredMethod("writeLaunchers", Path.class);

        method.setAccessible(true);
        method.invoke(null, directory);
    }

    /// Takes `Distribution` and the launcher templates from the jar only; everything else from the test class path.
    private static final class JarFirstLoader extends URLClassLoader {
        JarFirstLoader(URL jar) {
            super(new URL[]{jar}, DistributionJarCacheTest.class.getClassLoader());
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (!name.startsWith(CLASS_NAME)) {
                return super.loadClass(name, resolve);
            }

            synchronized (getClassLoadingLock(name)) {
                var loaded = findLoadedClass(name);

                return loaded != null
                       ? loaded
                       : findClass(name);
            }
        }

        @Override
        public URL getResource(String name) {
            return name.startsWith("launchers/")
                   ? findResource(name)
                   : super.getResource(name);
        }
    }

    private static byte[] classpathBytes(String resource) throws IOException {
        try (var in = DistributionJarCacheTest.class.getClassLoader().getResourceAsStream(resource)) {
            return in.readAllBytes();
        }
    }

    private URL pluginJar(boolean withLaunchers) throws Exception {
        var jar = Files.createTempFile(dir, "plugin", ".jar");
        var classes = Path.of(Distribution.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        var packageDirectory = Distribution.class.getPackageName().replace('.', '/');

        try (var out = new JarOutputStream(Files.newOutputStream(jar));
             var files = Files.newDirectoryStream(classes.resolve(packageDirectory), "Distribution*.class")) {
            for (var file : files) {
                add(out, packageDirectory + "/" + file.getFileName(), Files.readAllBytes(file));
            }

            if (withLaunchers) {
                add(out, LAUNCHER_ENTRY, classpathBytes(LAUNCHER_ENTRY));
                add(out, LAUNCHER_WINDOWS_ENTRY, classpathBytes(LAUNCHER_WINDOWS_ENTRY));
            }
        }

        return jar.toUri()
                  .toURL();
    }

    private static void add(JarOutputStream out, String name, byte[] content) throws IOException {
        out.putNextEntry(new JarEntry(name));
        out.write(content);
        out.closeEntry();
    }

    /// The end state is deterministic (the closed instance stays cached until the JVM exits); reaching it takes a
    /// race, so it is retried until observed. It usually takes milliseconds.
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
                 var in = loader.getResourceAsStream(LAUNCHER_ENTRY)) {
            // closing the stream and the loader is the whole point
            } catch (IOException | IllegalStateException | NullPointerException _) {
            // losing the race is expected here
            }
        }
    }

    private static boolean sharedJarIsClosed(URL jar) throws IOException {
        try {
            ((JarURLConnection) URI.create("jar:" + jar + "!/" + LAUNCHER_ENTRY).toURL().openConnection()).getJarFile();

            return false;
        } catch (IllegalStateException _) {
            return true;
        } catch (NullPointerException _) {
            // the JDK's other outcome of the same race: the jar left the cache in the middle of connect()
            return false;
        }
    }
}
