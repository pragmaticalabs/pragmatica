package org.pragmatica.jbct.maven;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.lang.reflect.InvocationTargetException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import org.apache.maven.artifact.Artifact;
import org.apache.maven.artifact.DefaultArtifact;
import org.apache.maven.artifact.handler.DefaultArtifactHandler;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.project.MavenProject;
import org.codehaus.plexus.archiver.jar.JarArchiver;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.pragmatica.jbct.slice.SliceManifest;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// #767: a slice bundle that is not closed must fail the BUILD, not ship.
///
/// The closure fix (see PackageSlicesReferenceClosureTest) makes today's bundles correct; this gate
/// makes shipping a non-closed bundle impossible. The rule under test: every reference from a bundled
/// class to a name under the PROJECT ROOT (longest common package prefix of the module output, or the
/// exact output packages when that prefix is shorter than two segments) must be accounted for by the
/// bundle or by a classpath jar. The module's own output directory does NOT account for anything: a
/// class present there but absent from the bundle is the defect itself.
///
/// Every test enters through the same seams packaging uses (`addBundleClasses`, `bundleExternalLibs`).
class PackageSlicesClosureGateTest {
    private static final String SLICE_DIR = "org/example/app/booking/purchase/buyticket";
    private static final String SHARED_DIR = "org/example/app/shared";
    private static final String MANIFEST_TEXT = """
        slice.name=BuyTicket
        slice.package=org.example.app.booking.purchase.buyticket
        slice.artifactId=app-buy-ticket
        impl.classes=org.example.app.booking.purchase.buyticket.BuyTicket,org.example.app.booking.purchase.buyticket.BuyTicketFactory
        """;

    @TempDir
    Path tempDir;

    @Test
    void addBundleClasses_projectRootReferenceResolvingNowhere_failsTheBuildNamingBothSides() throws Exception {
        var classesDir = tempDir.resolve("classes");

        writeClass(classesDir, SLICE_DIR + "/BuyTicket.class", SHARED_DIR + "/Ghost");
        writeClass(classesDir, SLICE_DIR + "/BuyTicketFactory.class");
        writeClass(classesDir, SHARED_DIR + "/Money.class");

        var failure = assertThrows(MojoExecutionException.class, () -> bundle(classesDir, List.of()));

        assertTrue(failure.getMessage().contains(SHARED_DIR + "/Ghost"),
                   "the unresolved name must be reported, got: " + failure.getMessage());
        assertTrue(failure.getMessage().contains(SLICE_DIR + "/BuyTicket"),
                   "the referencing bundle class must be reported, got: " + failure.getMessage());
    }

    @Test
    void addBundleClasses_missingNestedClassOfAPresentOuterClass_failsTheBuild() throws Exception {
        var classesDir = tempDir.resolve("classes");

        writeClass(classesDir, SLICE_DIR + "/BuyTicket.class", SHARED_DIR + "/Money$Line");
        writeClass(classesDir, SLICE_DIR + "/BuyTicketFactory.class");
        writeClass(classesDir, SHARED_DIR + "/Money.class");

        var failure = assertThrows(MojoExecutionException.class, () -> bundle(classesDir, List.of()));

        assertTrue(failure.getMessage().contains(SHARED_DIR + "/Money$Line"),
                   "the unresolved nested name must be reported, got: " + failure.getMessage());
    }

    @Test
    void addBundleClasses_referenceAccountedForByAClasspathJar_passes() throws Exception {
        var classesDir = tempDir.resolve("classes");

        writeClass(classesDir, SLICE_DIR + "/BuyTicket.class", SHARED_DIR + "/Money");
        writeClass(classesDir, SLICE_DIR + "/BuyTicketFactory.class");

        var shared = jar("shared.jar", SHARED_DIR + "/Money.class");

        assertDoesNotThrow(() -> bundle(classesDir, List.of(artifact("shared", shared))),
                           "a project-root name found in a declared dependency jar is accounted for");
    }

    @Test
    void addBundleClasses_referencesOutsideTheProjectRoot_areNotGated() throws Exception {
        var classesDir = tempDir.resolve("classes");

        // MIME type, JDK name, a third-party name that is on no classpath in this fixture
        writeClass(classesDir, SLICE_DIR + "/BuyTicket.class", "application/json", "java/lang/String", "com/thirdparty/Lib");
        writeClass(classesDir, SLICE_DIR + "/BuyTicketFactory.class");

        assertDoesNotThrow(() -> bundle(classesDir, List.of()),
                           "names outside the project root are classpath-complete by compilation and are not gated");
    }

    @Test
    void addBundleClasses_projectRootNameThatIsAPackageNotAClass_isNotGated() throws Exception {
        var classesDir = tempDir.resolve("classes");

        writeClass(classesDir, SLICE_DIR + "/BuyTicket.class", SHARED_DIR);
        writeClass(classesDir, SLICE_DIR + "/BuyTicketFactory.class");
        writeClass(classesDir, SHARED_DIR + "/Money.class");

        assertDoesNotThrow(() -> bundle(classesDir, List.of()),
                           "a package name written in a string constant is not a class reference");
    }

    @Test
    void addBundleClasses_declaredClassWithNoClassFile_failsTheBuild() throws Exception {
        var classesDir = tempDir.resolve("classes");

        // BuyTicketFactory is declared in the manifest and was never compiled into the output
        writeClass(classesDir, SLICE_DIR + "/BuyTicket.class");

        var failure = assertThrows(MojoExecutionException.class, () -> bundle(classesDir, List.of()));

        assertTrue(failure.getMessage().contains("BuyTicketFactory"),
                   "the declared class with no class file must be named, got: " + failure.getMessage());
    }

    /// The shape of a real slice: the factory's method-local adapter record is compiled as
    /// `BuyTicketFactory$1buyTicketSlice`, reached from the factory's bytecode and bundled with it. The manifest
    /// declares the top-level classes only; the local record is held to the gate by the reference rule.
    @Test
    void addBundleClasses_factoryWithMethodLocalRecord_passes() throws Exception {
        var classesDir = tempDir.resolve("classes");

        writeClass(classesDir, SLICE_DIR + "/BuyTicket.class");
        writeClass(classesDir, SLICE_DIR + "/BuyTicketFactory.class", SLICE_DIR + "/BuyTicketFactory$1buyTicketSlice");
        writeClass(classesDir, SLICE_DIR + "/BuyTicketFactory$1buyTicketSlice.class");

        var bundled = assertDoesNotThrow(() -> bundle(classesDir, List.of()),
                                         "a method-local record bundled with its factory and referenced from it is closed");

        assertTrue(bundled.contains(SLICE_DIR + "/BuyTicketFactory$1buyTicketSlice"),
                   "the local record must ship although the manifest does not declare it, got: " + bundled);
    }

    /// The gate resolves a declared class EXACTLY. javac numbers a local class `Outer$<n>name` and the number is
    /// not stable, so `Outer$name` matches no file; matching it loosely would let one local record of that name
    /// satisfy a declaration meant for another (two methods can each declare a local `name`).
    @Test
    void addBundleClasses_declaredNameOfTwoSameNamedLocalRecords_isNotMatchedLoosely() throws Exception {
        var classesDir = tempDir.resolve("classes");
        var manifest = MANIFEST_TEXT.replace("BuyTicketFactory\n", "BuyTicketFactory,org.example.app.booking.purchase.buyticket.BuyTicketFactory$connector\n");

        writeClass(classesDir, SLICE_DIR + "/BuyTicket.class");
        writeClass(classesDir, SLICE_DIR + "/BuyTicketFactory.class");
        writeClass(classesDir, SLICE_DIR + "/BuyTicketFactory$1connector.class");
        writeClass(classesDir, SLICE_DIR + "/BuyTicketFactory$2connector.class");

        var failure = assertThrows(MojoExecutionException.class, () -> bundle(manifest, classesDir, List.of()));

        assertTrue(failure.getMessage().contains("BuyTicketFactory$connector"),
                   "the source name matches no compiled class and must be named, got: " + failure.getMessage());
    }

    /// Request, response and message types of a slice commonly live in a shared module: the class is in a
    /// dependency jar, which is exactly where the build guarantees it.
    @Test
    void addBundleClasses_declaredClassInAClasspathJar_isAccountedFor() throws Exception {
        var classesDir = tempDir.resolve("classes");
        var manifest = MANIFEST_TEXT + "response.classes=org.example.app.shared.Money\n";

        writeClass(classesDir, SLICE_DIR + "/BuyTicket.class");
        writeClass(classesDir, SLICE_DIR + "/BuyTicketFactory.class");

        var shared = jar("shared.jar", SHARED_DIR + "/Money.class");

        assertDoesNotThrow(() -> bundle(manifest, classesDir, List.of(artifact("shared", shared))),
                           "a declared class found in a classpath jar is accounted for");
    }

    /// Request and response types commonly come from the JDK (`java.time.Instant`, `java.math.BigDecimal`): the
    /// platform provides them at runtime, no module output or classpath jar holds them, and the gate must pass.
    @Test
    void addBundleClasses_declaredJdkClass_isAccountedFor() throws Exception {
        var classesDir = tempDir.resolve("classes");
        var manifest = MANIFEST_TEXT + "request.classes=java.time.Instant\nresponse.classes=java.math.BigDecimal\n";

        writeClass(classesDir, SLICE_DIR + "/BuyTicket.class");
        writeClass(classesDir, SLICE_DIR + "/BuyTicketFactory.class");

        assertDoesNotThrow(() -> bundle(manifest, classesDir, List.of()),
                           "a declared JDK class is provided by the platform, not by the bundle");
    }

    /// An array of a JDK class is a type whose element class is the JDK's.
    @Test
    void addBundleClasses_declaredArrayOfJdkClass_isAccountedFor() throws Exception {
        var classesDir = tempDir.resolve("classes");
        var manifest = MANIFEST_TEXT + "response.classes=java.math.BigDecimal[]\n";

        writeClass(classesDir, SLICE_DIR + "/BuyTicket.class");
        writeClass(classesDir, SLICE_DIR + "/BuyTicketFactory.class");

        assertDoesNotThrow(() -> bundle(manifest, classesDir, List.of()),
                           "the element class of a JDK array is provided by the platform");
    }

    /// The platform step admits EXPORTED packages only: a JDK-internal class is in the JDK image but the slice's
    /// loader would not resolve it, so the gate refuses it and names it.
    @Test
    void addBundleClasses_declaredUnexportedJdkInternalClass_failsTheBuild() throws Exception {
        var classesDir = tempDir.resolve("classes");
        var manifest = MANIFEST_TEXT + "request.classes=jdk.internal.misc.Unsafe\n";

        writeClass(classesDir, SLICE_DIR + "/BuyTicket.class");
        writeClass(classesDir, SLICE_DIR + "/BuyTicketFactory.class");

        var failure = assertThrows(MojoExecutionException.class, () -> bundle(manifest, classesDir, List.of()));

        assertTrue(failure.getMessage().contains("jdk.internal.misc.Unsafe"),
                   "the unexported platform class must be named, got: " + failure.getMessage());
    }

    /// A declared class in none of module output, classpath jars or the platform is refused, and named.
    @Test
    void addBundleClasses_declaredClassInNoView_failsTheBuild() throws Exception {
        var classesDir = tempDir.resolve("classes");
        var manifest = MANIFEST_TEXT + "response.classes=org.example.app.shared.Ghost\n";

        writeClass(classesDir, SLICE_DIR + "/BuyTicket.class");
        writeClass(classesDir, SLICE_DIR + "/BuyTicketFactory.class");

        var failure = assertThrows(MojoExecutionException.class, () -> bundle(manifest, classesDir, List.of()));

        assertTrue(failure.getMessage().contains("org.example.app.shared.Ghost"),
                   "a class in no view must be named, got: " + failure.getMessage());
    }

    /// `byte[]` is a declared payload type, not a class: its element type is primitive and has no file.
    @Test
    void addBundleClasses_declaredArrayOfPrimitive_isNotAClass() throws Exception {
        var classesDir = tempDir.resolve("classes");
        var manifest = MANIFEST_TEXT + "response.classes=byte[]\n";

        writeClass(classesDir, SLICE_DIR + "/BuyTicket.class");
        writeClass(classesDir, SLICE_DIR + "/BuyTicketFactory.class");

        assertDoesNotThrow(() -> bundle(manifest, classesDir, List.of()),
                           "a primitive array type is not a class file to look for");
    }

    /// Two unrelated roots: the longest common prefix is empty (fewer than two segments), so the gate
    /// falls back to the exact packages of the module output.
    @Test
    void addBundleClasses_moduleWithUnrelatedRoots_gatesExactOutputPackages() throws Exception {
        var classesDir = tempDir.resolve("classes");
        var manifest = """
            slice.name=Order
            slice.package=com.alpha.order
            slice.artifactId=alpha-order
            impl.classes=com.alpha.order.Order,com.alpha.order.OrderFactory
            """;

        writeClass(classesDir, "com/alpha/order/Order.class", "com/alpha/order/Ghost", "org/beta/other/Thing");
        writeClass(classesDir, "com/alpha/order/OrderFactory.class");
        writeClass(classesDir, "org/beta/util/Util.class");

        var failure = assertThrows(MojoExecutionException.class, () -> bundle(manifest, classesDir, List.of()));

        assertTrue(failure.getMessage().contains("com/alpha/order/Ghost"),
                   "a missing class in an output package must fail, got: " + failure.getMessage());
        assertFalse(failure.getMessage().contains("org/beta/other/Thing"),
                   "a name in a package the module output does not have is not gated, got: " + failure.getMessage());
    }

    @Test
    void bundleExternalLibs_dependencyWithNoFile_failsTheBuild() throws Exception {
        var missing = artifact("lib", tempDir.resolve("absent.jar").toFile());

        assertThrows(MojoExecutionException.class, () -> bundleExternal(List.of(missing)));
    }

    @Test
    void bundleExternalLibs_unreadableJar_failsTheBuild() throws Exception {
        var corrupt = tempDir.resolve("corrupt.jar");

        Files.writeString(corrupt, "this is not a zip file");

        assertThrows(MojoExecutionException.class, () -> bundleExternal(List.of(artifact("lib", corrupt.toFile()))));
    }

    @Test
    void bundleExternalLibs_nonJarArtifact_isStillSkipped() throws Exception {
        var pom = tempDir.resolve("bom.pom");

        Files.writeString(pom, "<project/>");

        assertDoesNotThrow(() -> bundleExternal(List.of(artifact("bom", pom.toFile()))),
                           "a pom-type dependency has nothing to bundle and is not an error");
    }

    private Set<String> bundle(Path classesDir, List<Artifact> classpath) throws Exception {
        return bundle(MANIFEST_TEXT, classesDir, classpath);
    }

    private Set<String> bundle(String manifestText, Path classesDir, List<Artifact> classpath) throws Exception {
        var manifest = SliceManifest.load(new ByteArrayInputStream(manifestText.getBytes(StandardCharsets.UTF_8)))
                                    .unwrap();
        var mojo = new PackageSlicesMojo();
        var archiver = new JarArchiver();
        var bundled = new HashSet<String>();

        archiver.setDestFile(tempDir.resolve("out.jar").toFile());
        set(mojo, "classesDirectory", classesDir.toFile());
        set(mojo, "project", project(classpath));
        invoke(mojo,
               "addBundleClasses",
               new Class<?>[]{JarArchiver.class, SliceManifest.class, Map.class, Set.class},
               archiver,
               manifest,
               Map.of(),
               bundled);

        return bundled;
    }

    private void bundleExternal(List<Artifact> external) throws Exception {
        var mojo = new PackageSlicesMojo();
        var archiver = new JarArchiver();

        archiver.setDestFile(tempDir.resolve("external.jar").toFile());
        invoke(mojo, "bundleExternalLibs", new Class<?>[]{JarArchiver.class, List.class}, archiver, external);
    }

    private static void invoke(PackageSlicesMojo mojo, String name, Class<?>[] types, Object... args) throws Exception {
        var method = PackageSlicesMojo.class.getDeclaredMethod(name, types);

        method.setAccessible(true);
        try {
            method.invoke(mojo, args);
        } catch (InvocationTargetException e) {
            throw assertInstanceOf(Exception.class, e.getCause());
        }
    }

    private static void set(PackageSlicesMojo mojo, String name, Object value) throws Exception {
        var field = PackageSlicesMojo.class.getDeclaredField(name);

        field.setAccessible(true);
        field.set(mojo, value);
    }

    private static MavenProject project(List<Artifact> artifacts) {
        var project = new MavenProject();

        project.setGroupId("org.example");
        project.setArtifactId("app");
        project.setVersion("1.0.0");
        project.setArtifacts(Set.copyOf(artifacts));

        return project;
    }

    private static Artifact artifact(String artifactId, File file) {
        var artifact = new DefaultArtifact("org.example", artifactId, "1.0.0", "provided", "jar", null, new DefaultArtifactHandler("jar"));

        artifact.setFile(file);

        return artifact;
    }

    private File jar(String name, String... entries) throws Exception {
        var file = tempDir.resolve(name);

        try (var out = new JarOutputStream(Files.newOutputStream(file))) {
            for (var entry : entries) {
                out.putNextEntry(new JarEntry(entry));
                out.write(new byte[]{(byte) 0xCA, (byte) 0xFE, (byte) 0xBA, (byte) 0xBE});
                out.closeEntry();
            }
        }

        return file.toFile();
    }

    /// Class file content is never parsed by the closure scan: it reads internal names straight out of
    /// the bytes, which is where javac puts them too (UTF-8 constant pool entries).
    private static void writeClass(Path classesDir, String relativePath, String... references) throws Exception {
        var file = classesDir.resolve(relativePath);
        var magic = new byte[]{(byte) 0xCA, (byte) 0xFE, (byte) 0xBA, (byte) 0xBE, ' '};
        var names = String.join(" ", references).getBytes(StandardCharsets.UTF_8);
        var content = new byte[magic.length + names.length];

        System.arraycopy(magic, 0, content, 0, magic.length);
        System.arraycopy(names, 0, content, magic.length, names.length);
        Files.createDirectories(file.getParent());
        Files.write(file, content);
    }
}
