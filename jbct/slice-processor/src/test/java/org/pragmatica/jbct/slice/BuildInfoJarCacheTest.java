package org.pragmatica.jbct.slice;

import java.io.IOException;
import java.net.JarURLConnection;
import java.net.URI;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

/// #4345: parallel Maven modules load the processor through their own class loaders over one jar. A loader closing
/// while another one reads through the JVM-shared `jar:` cache can leave a CLOSED `JarFile` in that cache for good.
/// The build stamp must be read past that cache, from a real jar.
class BuildInfoJarCacheTest {
    private static final String CLASS_NAME = "org.pragmatica.jbct.slice.BuildInfo";
    private static final String CLASS_ENTRY = "org/pragmatica/jbct/slice/BuildInfo.class";
    private static final String STAMP_ENTRY = "slice-processor-build.properties";
    private static final long POISON_LIMIT_NANOS = TimeUnit.SECONDS.toNanos(60);

    @TempDir
    Path dir;

    @Test
    void version_sharedJarClosedUnderTheCache_isTheRealVersion() throws Exception {
        var jar = processorJar(classpathBytes(STAMP_ENTRY));
        poisonSharedJarCache(jar);

        try (var loader = loaderOver(jar)) {
            assertThat(staticField(loader, "VERSION")).isNotEqualTo(BuildInfo.UNKNOWN)
                                                      .isEqualTo(BuildInfo.VERSION);
        }
    }

    /// The other direction: reading the stamp must not hand the shared jar to the processor loader, which closes it.
    @Test
    void close_afterTheStampWasRead_leavesTheSharedJarUsable() throws Exception {
        var jar = processorJar(classpathBytes(STAMP_ENTRY));
        var shared = ((JarURLConnection) stampUrl(jar).openConnection()).getJarFile();

        try (var loader = loaderOver(jar)) {
            staticField(loader, "VERSION");
        }

        assertThat(shared.getEntry(STAMP_ENTRY)).isNotNull();
    }

    @Test
    void version_malformedStamp_isUnknownAndTheClassInitializes() throws Exception {
        var jar = processorJar("version=\\uZZZZ".getBytes(StandardCharsets.ISO_8859_1));

        try (var loader = loaderOver(jar)) {
            assertThat(staticField(loader, "VERSION")).isEqualTo(BuildInfo.UNKNOWN);
        }
    }

    private static Object staticField(ClassLoader loader, String name) throws ReflectiveOperationException {
        return Class.forName(CLASS_NAME, true, loader)
                    .getField(name)
                    .get(null);
    }

    private static URLClassLoader loaderOver(URL jar) {
        return new URLClassLoader(new URL[]{jar}, ClassLoader.getPlatformClassLoader());
    }

    private static URL stampUrl(URL jar) throws IOException {
        return URI.create("jar:" + jar + "!/" + STAMP_ENTRY).toURL();
    }

    private static byte[] classpathBytes(String resource) throws IOException {
        try (var in = BuildInfoJarCacheTest.class.getClassLoader().getResourceAsStream(resource)) {
            return in.readAllBytes();
        }
    }

    private URL processorJar(byte[] stamp) throws IOException {
        var jar = Files.createTempFile(dir, "processor", ".jar");

        try (var out = new JarOutputStream(Files.newOutputStream(jar))) {
            add(out, CLASS_ENTRY, classpathBytes(CLASS_ENTRY));
            add(out, STAMP_ENTRY, stamp);
        }

        return jar.toUri().toURL();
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
            assertThat(System.nanoTime()).describedAs("the shared jar cache was never poisoned")
                                         .isLessThan(deadline);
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
            try (var loader = loaderOver(jar); var in = loader.getResourceAsStream(STAMP_ENTRY)) {
                // closing the stream and the loader is the whole point
            } catch (IOException | IllegalStateException | NullPointerException _) {
                // losing the race is expected here
            }
        }
    }

    private static boolean sharedJarIsClosed(URL jar) throws IOException {
        try {
            ((JarURLConnection) stampUrl(jar).openConnection()).getJarFile();
            return false;
        } catch (IllegalStateException _) {
            return true;
        } catch (NullPointerException _) {
            // the JDK's other outcome of the same race: the jar left the cache in the middle of connect()
            return false;
        }
    }
}
