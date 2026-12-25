package org.pragmatica.jbct.maven;

import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.CodeModel;
import java.lang.classfile.MethodModel;
import java.lang.classfile.ClassElement;
import java.lang.classfile.MethodElement;
import java.lang.classfile.CodeElement;
import java.lang.classfile.ClassBuilder;
import java.lang.classfile.MethodBuilder;
import java.lang.classfile.CodeBuilder;
import java.lang.classfile.instruction.ConstantInstruction;
import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.StandardCopyOption;
import java.util.Properties;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.TreeMap;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.pragmatica.jbct.slice.SliceManifest;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.jbct.platform.PlatformTypes;

import org.apache.maven.archiver.MavenArchiveConfiguration;
import org.apache.maven.archiver.MavenArchiver;
import org.apache.maven.artifact.Artifact;
import org.apache.maven.plugin.AbstractMojo;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugins.annotations.LifecyclePhase;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;
import org.apache.maven.plugins.annotations.ResolutionScope;
import org.apache.maven.project.MavenProject;
import org.codehaus.plexus.archiver.jar.JarArchiver;

import static org.pragmatica.lang.Option.option;
import static org.pragmatica.lang.Result.success;


/// Packages slices into separate JAR artifacts.
/// Reads slice manifests from META-INF/slice/*.manifest and creates:
/// - {module}-{slice}-api.jar - API interface only
/// - {module}-{slice}.jar - Implementation + factory + request/response types
///   + declared message/event types (fat JAR)
///
///
/// The impl JAR includes:
///
///   - META-INF/dependencies/{FactoryClass} - runtime dependency file
///   - META-INF/MANIFEST.MF with Slice-Artifact and Slice-Class entries
///   - Bundled external libs (compile scope, non-slice, non-infra, non-provided)
///   - Slice subpackages, plus every class of this module referenced — transitively — from the
///     bytecode already in the bundle (reference closure)
///
@Mojo(name = "package-slices", defaultPhase = LifecyclePhase.PACKAGE, requiresDependencyResolution = ResolutionScope.COMPILE)
public class PackageSlicesMojo extends AbstractMojo {
    private static final String SLICE_MANIFEST_DIR = "META-INF/slice/";
    private static final String CLASS_SUFFIX = ".class";

    private static final Set<String> PRIMITIVE_TYPES = Set.of("boolean",
                                                              "byte",
                                                              "char",
                                                              "short",
                                                              "int",
                                                              "long",
                                                              "float",
                                                              "double");

    /// Candidate internal names as they appear in a class file's UTF-8 constants: slash-separated
    /// Java identifiers (`org/example/Order`, `org/example/Order$Line`). Deliberately over-matches —
    /// see [#addReferencedClasses].
    private static final Pattern INTERNAL_NAME = Pattern.compile("[A-Za-z_$][A-Za-z0-9_$]*(?:/[A-Za-z_$][A-Za-z0-9_$]*)+");

    /// `project.build.outputTimestamp`: when set, every jar entry carries this time and entries are ordered, so the same
    /// sources build byte-identical jars (a rebuilt jar of an unchanged commit is then an idempotent re-push, #1778).
    @Parameter(defaultValue = "${project.build.outputTimestamp}")
    private String outputTimestamp;

    @Parameter(defaultValue = "${project}", readonly = true, required = true)
    private MavenProject project;

    @Parameter(defaultValue = "${reactorProjects}", readonly = true, required = true)
    private List<MavenProject> reactorProjects;

    @Parameter(defaultValue = "${project.build.outputDirectory}", readonly = true)
    private File classesDirectory;

    @Parameter(defaultValue = "${project.build.directory}", readonly = true)
    private File outputDirectory;

    @Parameter(property = "jbct.skip", defaultValue = "false")
    private boolean skip;

    @Override
    public void execute() throws MojoExecutionException {
        if (skip) {
            getLog().info("Skipping slice packaging");

            return;
        }

        GeneratedCodeGate.requireCurrent(project, reactorProjects);

        var manifestDir = new File(classesDirectory, "META-INF/slice");

        if (!manifestDir.exists() || !manifestDir.isDirectory()) {
            getLog().info("No slice manifests found in " + manifestDir);

            return;
        }

        var manifestFiles = manifestDir.listFiles((dir, name) -> name.endsWith(".manifest"));

        if (manifestFiles == null || manifestFiles.length == 0) {
            getLog().info("No .manifest files found");

            return;
        }

        getLog().info("Found " + manifestFiles.length + " slice manifest(s)");
        for (var manifestFile : manifestFiles) {
            processManifest(manifestFile.toPath());
        }
    }

    private void processManifest(Path manifestPath) throws MojoExecutionException {
        var result = SliceManifest.load(manifestPath);

        if (result.isFailure()) {
            throw new MojoExecutionException("Failed to load manifest: " + manifestPath);
        }

        var manifest = result.unwrap();

        getLog().info("Processing slice: " + manifest.sliceName());
        // Classify dependencies
        var classification = classifyDependencies(manifest);

        if (!classification.unreadable().isEmpty()) {
            failBuild(String.join("; ", classification.unreadable()));
        }

        if (!classification.unpackaged().isEmpty()) {
            failBuild(refusalMessage(manifest, classification.unpackaged()));
        }
        // Create Impl JAR (fat JAR with dependencies file and manifest entries)
        createImplJar(manifest, classification);
        // Generate POM for impl artifact
        generatePom(manifest);
    }

    private DependencyClassification classifyDependencies(SliceManifest manifest) {
        var sharedDeps = new ArrayList<ArtifactInfo>();
        var infraDeps = new ArrayList<ArtifactInfo>();
        var sliceDeps = new ArrayList<ArtifactInfo>();
        var externalDeps = new ArrayList<Artifact>();
        var providedInterfaces = new HashSet<String>();
        var unreadable = new ArrayList<String>();
        // Collect direct dependency keys for filtering transitives
        var directDependencyKeys = collectDirectDependencyKeys();

        for (var artifact : project.getArtifacts()) {
            var artifactId = artifact.getArtifactId();
            var scope = artifact.getScope();
            // Skip Aether runtime libs and pragmatica-lite - always provided by platform
            if (isAetherRuntime(artifact)) {
                continue;
            }
            // Skip transitives of provided dependencies (only include direct deps in dependencies file)
            var key = artifact.getGroupId() + ":" + artifact.getArtifactId();
            var isDirectDependency = directDependencyKeys.contains(key);
            // Only a direct dependency can be a slice dependency, so only its jar is scanned, once.
            var sliceManifests = isDirectDependency
                                 ? scannedManifests(artifact, unreadable)
                                 : List.<Properties> of();

            if (artifactId.startsWith("infra-") && isDirectDependency) {
                // Infrastructure dependencies (direct only)
                infraDeps.add(toArtifactInfo(artifact));
            } else if (!sliceManifests.isEmpty()) {
                // Slice dependencies (direct only)
                // Read actual artifact names from manifest (not Maven artifact ID)
                sliceDeps.add(toSliceArtifactInfo(artifact, sliceManifests.getFirst()));
                sliceManifests.forEach(props -> option(props.getProperty("slice.interface")).onPresent(providedInterfaces::add));
            } else if ("provided".equals(scope) && isDirectDependency) {
                // Shared dependencies (provided scope, non-infra, direct only)
                sharedDeps.add(toArtifactInfo(artifact));
            } else if ("compile".equals(scope) || "runtime".equals(scope)) {
                // External libs - bundle into fat JAR (includes transitives)
                externalDeps.add(artifact);
            }
        }
        // Add same-module slice dependencies from manifest
        addLocalSliceDependencies(manifest, sliceDeps);

        return new DependencyClassification(sharedDeps,
                                            infraDeps,
                                            sliceDeps,
                                            externalDeps,
                                            unpackagedSliceDependencies(manifest, providedInterfaces),
                                            unreadable);
    }

    /// #1408: every slice dependency the manifest declares must reach the `[slices]` section, either as a
    /// sibling this module packages or as a direct Maven slice dependency providing its interface. The
    /// runtime reads only `[slices]`, so a dependency accounted for by neither was dropped silently and the
    /// consumer died at load with a NoClassDefFoundError naming the provider interface.
    private List<String> unpackagedSliceDependencies(SliceManifest manifest, Set<String> providedInterfaces) {
        return manifest.dependencies()
                       .stream()
                       .filter(dep -> !isLocalSliceCoordinate(dep.artifact()) && !providedInterfaces.contains(dep.interfaceQualifiedName()))
                       .map(dep -> dep.interfaceQualifiedName() + " (coordinate '" + dep.artifact() + "')")
                       .toList();
    }

    /// Maven's mojo API reports a build failure only as a thrown MojoExecutionException, so this is a
    /// framework-mandated exception boundary, the one place #1408's refusal leaves the Result world.
    @SuppressWarnings("JBCT-EX-01")
    private static void failBuild(String message) throws MojoExecutionException {
        throw new MojoExecutionException(message);
    }

    private String refusalMessage(SliceManifest manifest, List<String> unpackaged) {
        return "Slice " + manifest.sliceName()
             + " declares " + unpackaged.size()
             + " dependenc" + (unpackaged.size() == 1
                               ? "y"
                               : "ies")
             + " that would reach no [slices] entry: " + String.join(", ", unpackaged)
             + ". A sibling slice in this module is packaged only under '" + project.getGroupId()
             + ":" + project.getArtifactId()
             + "-<slice>'; compile with -Aslice.groupId=" + project.getGroupId()
             + " -Aslice.artifactId=" + project.getArtifactId()
             + " (jbct-init writes both), or declare the provider's slice artifact as a direct Maven dependency.";
    }

    /// `SliceManifest` reads an absent coordinate as "", never null.
    private boolean isLocalSliceCoordinate(String coordinate) {
        return coordinate.startsWith(project.getGroupId() + ":" + project.getArtifactId() + "-");
    }

    private void addLocalSliceDependencies(SliceManifest manifest, List<ArtifactInfo> sliceDeps) {
        // Check manifest dependencies for local slices (same module)
        for (var dep : manifest.dependencies()) {
            // Local slice dependencies have artifact coordinates but may be UNRESOLVED
            if (dep.artifact() == null || dep.artifact().isEmpty()) {
                continue;
            }
            // Check if this is a local slice (same groupId and base artifactId)
            var depArtifact = dep.artifact();

            if (isLocalSliceCoordinate(depArtifact)) {
                // Extract slice artifact ID and create version range
                var version = "^" + project.getVersion();

                sliceDeps.add(new ArtifactInfo(project.getGroupId(),
                                               depArtifact.substring(project.getGroupId().length() + 1),
                                               version));
                getLog().debug("Added local slice dependency: " + depArtifact + ":" + version);
            }
        }
    }

    private Set<String> collectDirectDependencyKeys() {
        var keys = new HashSet<String>();

        for (var dep : project.getDependencies()) {
            keys.add(dep.getGroupId() + ":" + dep.getArtifactId());
        }

        return keys;
    }

    private boolean isAetherRuntime(Artifact artifact) {
        var groupId = artifact.getGroupId();
        var artifactId = artifact.getArtifactId();
        // Skip runtime libraries AND compile-only tools (slice-processor)
        // Infrastructure (infra-*) and shared libs (core) should go in dependency file
        if ("org.pragmatica-lite.aether".equals(groupId)) {
            return artifactId.equals("slice-annotations") || artifactId.equals("slice-api");
        }
        // Skip slice-processor (compile-only tool)
        return "org.pragmatica-lite".equals(groupId) && artifactId.equals("slice-processor");
    }

    /// The slice manifests of a direct dependency; a jar that cannot be read is recorded in `unreadable`.
    private static List<Properties> scannedManifests(Artifact artifact, List<String> unreadable) {
        return sliceManifestsOf(artifact).onFailure(cause -> unreadable.add(cause.message()))
                               .or(List.of());
    }

    /// Every slice manifest in `artifact`'s jar, read in ONE scan (#1700 review: three copies of this scan
    /// existed, each swallowing an IOException at DEBUG). An artifact with no jar file has none. A jar that
    /// cannot be read is a [SliceJarUnreadable] failure, never "no manifests": that silence turned an
    /// unreadable provider into a refusal telling the user to add a dependency they already declare.
    private static Result<List<Properties>> sliceManifestsOf(Artifact artifact) {
        var file = artifact.getFile();

        if (file == null || !file.exists() || !file.getName().endsWith(".jar")) {
            return success(List.of());
        }

        var coordinate = artifact.getGroupId() + ":" + artifact.getArtifactId();
        // Result::allOf is overloaded (List, Stream, varargs), so the reference is ambiguous here.
        return Result.lift(thrown -> unreadable(coordinate,
                                                file.toString(),
                                                thrown),
                           () -> readSliceManifests(coordinate,
                                                    new JarFile(file)))
                     .flatMap(results -> Result.allOf(results));
    }

    /// JDK boundary: closing a `JarFile` throws IOException. Closes `jar` once its manifests are read; each
    /// manifest's own read failure names that entry.
    @SuppressWarnings("JBCT-EX-03")
    private static List<Result<Properties>> readSliceManifests(String coordinate, JarFile jar) {
        try (jar) {
            return jar.stream()
                      .filter(PackageSlicesMojo::isSliceManifestEntry)
                      .map(entry -> manifestIn(coordinate, jar, entry))
                      .toList();
        } catch (IOException closeFailure) {
            return List.of(unreadable(coordinate, jar.getName(), closeFailure).result());
        }
    }

    private static Result<Properties> manifestIn(String coordinate, JarFile jar, JarEntry entry) {
        return Result.lift(thrown -> unreadable(coordinate, entry.getName(), thrown), () -> propertiesIn(jar, entry));
    }

    private static boolean isSliceManifestEntry(JarEntry entry) {
        return entry.getName()
                    .startsWith(SLICE_MANIFEST_DIR) && entry.getName()
                                                            .endsWith(".manifest");
    }

    /// JDK boundary: `JarFile.getInputStream` and `Properties.load` throw IOException, lifted by [#manifestIn].
    @SuppressWarnings("JBCT-EX-01")
    private static Properties propertiesIn(JarFile jar, JarEntry entry) throws IOException {
        var props = new Properties();

        try (var stream = jar.getInputStream(entry)) {
            props.load(stream);
        }

        return props;
    }

    private static SliceJarUnreadable unreadable(String coordinate, String location, Throwable thrown) {
        return SliceJarUnreadable.sliceJarUnreadable(coordinate, location, thrown.getMessage());
    }

    /// A direct dependency's jar could not be read while looking for its slice manifests, so whether it
    /// provides a slice this one depends on cannot be decided. `jbct:package-slices` refuses rather than
    /// guess (#1408, #1700 review).
    record SliceJarUnreadable(String artifact, String location, String message) implements Cause {
        static SliceJarUnreadable sliceJarUnreadable(String artifact, String location, String detail) {
            return new SliceJarUnreadable(artifact,
                                          location,
                                          "Cannot read " + artifact
                                         + " (" + location
                                         + ") to find its slice manifests: " + detail
                                         + ". Whether it provides a slice dependency cannot be decided; re-resolve or rebuild that artifact.");
        }
    }

    private ArtifactInfo toArtifactInfo(Artifact artifact) {
        return new ArtifactInfo(artifact.getGroupId(), artifact.getArtifactId(), toSemverRange(artifact.getVersion()));
    }

    private ArtifactInfo toSliceArtifactInfo(Artifact artifact, Properties firstManifest) {
        // Read slice artifact from manifest (has correct naming: groupId:artifactId-sliceName)
        return extractSliceArtifactInfo(firstManifest, artifact.getVersion()).or(() -> toArtifactInfo(artifact));
    }

    private Option<ArtifactInfo> extractSliceArtifactInfo(Properties props, String version) {
        return Option.option(props.getProperty("slice.artifactId")).flatMap(sliceArtifactId -> Option.option(props.getProperty("base.artifact"))
                                                                                                     .filter(base -> base.contains(":"))
                                                                                                     .map(base -> new ArtifactInfo(base.split(":") [0],
                                                                                                                                   sliceArtifactId,
                                                                                                                                   toSemverRange(version))));
    }

    private String toSemverRange(String version) {
        // Convert exact version to semver range: 1.0.0 -> ^1.0.0
        if (version.startsWith("^") || version.startsWith("~")) {
            return version;
        }

        return "^" + version;
    }

    private void createImplJar(SliceManifest manifest, DependencyClassification classification) throws MojoExecutionException {
        var jarName = manifest.implArtifactId() + "-" + project.getVersion() + ".jar";
        var jarFile = new File(outputDirectory, jarName);

        try {
            var archiver = new JarArchiver();

            archiver.setDestFile(jarFile);
            // Generate dependency file content
            var depsContent = generateDependencyFile(manifest, classification);
            // Build version map from dependency file for bytecode transformation
            var versionMap = buildVersionMap(depsContent);
            // Add impl classes (includes request/response types) with bytecode transformation
            var bundled = new HashSet<String>();

            addBundleClasses(archiver, manifest, versionMap, bundled);
            // Bundle external libs into fat JAR
            bundleExternalLibs(archiver, classification.externalDeps());
            // Add dependency file
            addDependencyFile(archiver, manifest, depsContent);
            // Add filtered service file for SliceRouterFactory
            addServiceFile(archiver, manifest);
            // Include Properties manifest in per-slice JAR for runtime access
            var manifestFile = new File(classesDirectory, "META-INF/slice/" + manifest.sliceName() + ".manifest");

            if (manifestFile.exists()) {
                archiver.addFile(manifestFile, "META-INF/slice/" + manifest.sliceName() + ".manifest");
            }
            // Include intrinsic resources.toml in per-slice JAR — slice-composite's bottom layer
            // (Batch 1 layered-config refactor). Without this the slice classloader returns null
            // and the slice's intrinsic config (@PgSql/@Http/@Heartbeat sections) is unreachable.
            var resourcesTomlFile = new File(classesDirectory, "resources.toml");

            if (resourcesTomlFile.exists()) {
                archiver.addFile(resourcesTomlFile, "META-INF/resources.toml");
            }

            var mavenArchiver = new MavenArchiver();

            mavenArchiver.setArchiver(archiver);
            mavenArchiver.setOutputFile(jarFile);
            mavenArchiver.configureReproducibleBuild(outputTimestamp);
            // Read envelope version from Properties manifest
            var envelopeVersion = "1";

            if (manifestFile.exists()) {
                var props = new Properties();

                try (var input = new FileInputStream(manifestFile)) {
                    props.load(input);
                    envelopeVersion = props.getProperty("envelope.version", "1");
                } catch (IOException e) {
                    getLog().debug("Could not read envelope version: " + e.getMessage());
                }
            }
            // Configure manifest entries
            var config = new MavenArchiveConfiguration();

            config.addManifestEntry("Envelope-Version", envelopeVersion);
            config.addManifestEntry("Slice-Artifact",
                                    project.getGroupId() + ":" + manifest.implArtifactId() + ":" + project.getVersion());
            config.addManifestEntry("Slice-Class",
                                    manifest.slicePackage() + "." + manifest.sliceName() + "Factory");
            mavenArchiver.createArchive(null, project, config);
            getLog().info("Created Impl JAR: " + jarFile.getName()
                         + " (fat JAR with " + classification.externalDeps().size()
                         + " bundled libs)");
        } catch (MojoExecutionException e) {
            // A refusal (#767 closure gate, undeliverable dependency) already says what is wrong; wrapping it would bury it.
            throw e;
        } catch (Exception e) {
            throw new MojoExecutionException("Failed to create Impl JAR", e);
        }
    }

    /// The complete class set of a slice bundle, in one place so a test and the real packaging run
    /// traverse the SAME path.
    ///
    /// This exists because of a verification gap, not for tidiness. The closure tests previously
    /// re-created this sequence themselves — declared classes, then subpackages, then the reference
    /// closure — and called each step directly. That proved the steps work, and proved nothing about
    /// whether packaging calls them: deleting the closure call from `createImplJar` left every test
    /// green while bundles shipped non-closed again. A mutation probe confirmed it — removing the call
    /// failed no test. Anything that must hold for a real bundle belongs here, and the test must enter
    /// through this method.
    private void addBundleClasses(JarArchiver archiver,
                                  SliceManifest manifest,
                                  Map<String, String> versionMap,
                                  Set<String> bundled) throws MojoExecutionException {
        for (var className : manifest.allImplClasses()) {
            addClassFiles(archiver, className, versionMap, bundled);
        }
        // Slice subpackages
        addSharedCode(archiver, manifest, bundled);
        // Close the bundle under bytecode reference
        addReferencedClasses(archiver, bundled);
        // Refuse to ship what the closure could not close (#767)
        verifyClosure(manifest, bundled);
    }

    private void addSharedCode(JarArchiver archiver, SliceManifest manifest, Set<String> bundled) {
        var slicePackage = manifest.slicePackage();

        if (slicePackage == null || slicePackage.isEmpty()) {
            return;
        }

        var classesPath = classesDirectory.toPath();
        // Find subpackages of slice package (e.g., org.example.order.utils)
        var sliceDir = classesPath.resolve(slicePackage.replace('.', '/'));

        if (Files.isDirectory(sliceDir)) {
            try (var stream = Files.walk(sliceDir)) {
                stream.filter(Files::isDirectory)
                      .filter(dir -> !dir.equals(sliceDir))
                      .forEach(dir -> addDirectoryClasses(archiver, dir, classesPath, bundled));
            } catch (IOException e) {
                getLog().debug("Could not scan slice subpackages: " + e.getMessage());
            }
        }
    }

    /// Close the bundle under bytecode reference: every class of THIS module reachable from bytecode
    /// already in the bundle ships with it, computed to a fixpoint so a chain of references is
    /// followed all the way down.
    ///
    /// This replaces a declaration-driven guess — manifest classes plus a *sibling* `shared` package
    /// found by dropping exactly one segment off the slice package. That guess resolved to a real
    /// directory only for a flat two-level layout; under a deeper package telescope
    /// (`system.subsystem.workflow.usecase`) it pointed at a directory that does not exist, and every
    /// type reached only from bytecode was silently omitted — non-closed bundles that either fail
    /// activation with `ClassNotFoundException` (missing type reachable from a factory signature) or
    /// survive activation and fail on first use with `NoClassDefFoundError`.
    ///
    /// Candidate names come from a raw scan of the class bytes and are INTERSECTED with the internal
    /// names that actually exist under `classesDirectory`. That intersection is what makes a parser
    /// unnecessary: the scan over-matches freely (string literals, fragments of unrelated constants),
    /// and a candidate that is not a real compiled class of this module simply finds no file and is
    /// dropped. Only this module's own output is pulled in — dependencies stay dependencies.
    private void addReferencedClasses(JarArchiver archiver, Set<String> bundled) throws MojoExecutionException {
        var classesPath = classesDirectory.toPath();
        var available = compiledClassNames(classesPath);
        var pending = new ArrayDeque<>(bundled);

        while (!pending.isEmpty()) {
            var current = pending.poll();

            for (var reference : scanReferences(classesPath.resolve(current + CLASS_SUFFIX))) {
                if (!available.contains(reference) || bundled.contains(reference)) {
                    continue;
                }
                // A referenced outer class is useless without its nested classes
                for (var name : withNestedClasses(reference, available)) {
                    if (bundled.add(name)) {
                        archiver.addFile(classesPath.resolve(name + CLASS_SUFFIX).toFile(),
                                         name + CLASS_SUFFIX);
                        pending.add(name);
                    }
                }
            }
        }
    }

    /// The build-time gate of #767: a bundle that is not closed under bytecode reference must fail the
    /// BUILD, not ship. The closure above makes today's bundles correct; this makes a regression of it,
    /// or any silent drop on the way to the archive, impossible to ship.
    ///
    /// Rule. Every reference from a bundled class to a PROJECT-ROOT name must be accounted for by the
    /// bundle or by a classpath jar; anything else is a class the slice needs and cannot get.
    /// - Project root: the longest common package prefix of the module output; when that is shorter than
    ///   two segments (a module spanning unrelated roots) the exact packages of the module output.
    /// - Accounted for: bundle contents, and classes in any readable jar of the resolved classpath (a
    ///   bundled library is in the bundle; a provided, shared, infra or slice jar is a declared dependency
    ///   or supplied by the node). The module's own output directory accounts for NOTHING: a class there
    ///   that is absent from the bundle is the defect itself.
    /// - Names outside the project root are not gated: the slice compiled against them, so the classpath
    ///   is complete for them, and the node's framework jars are not visible at build time.
    /// - A name that is a package of the output or of a classpath jar is a string constant, not a class.
    /// - A class DECLARED in the slice manifest must resolve, under that exact name, in the module output, a
    ///   classpath jar or an exported package of the JDK platform; see [#declaredClassResolves] and [#resolves].
    /// Limits: a class path assembled at run time is not seen; a project-root string constant that looks
    /// like a class path would be a false positive (none in the 27 bundles measured for #767).
    private void verifyClosure(SliceManifest manifest, Set<String> bundled) throws MojoExecutionException {
        var classesPath = classesDirectory.toPath();
        var available = compiledClassNames(classesPath);
        var accounted = classpathClassNames();
        var knownPackages = packagesOf(available);

        knownPackages.addAll(packagesOf(accounted));
        var inScope = projectScope(available);
        var problems = new ArrayList<String>();

        for (var className : manifest.allImplClasses()) {
            if (!declaredClassResolves(className, available, accounted)) {
                problems.add(className
                            + " (declared in the slice manifest, in none of the module output, the classpath jars and the JDK platform's exported packages)");
            }
        }

        var unresolved = new TreeMap<String, String>();

        for (var bundledClass : bundled.stream().sorted().toList()) {
            for (var reference : scanReferences(classesPath.resolve(bundledClass + CLASS_SUFFIX))) {
                if (inScope.test(reference) && !resolves(reference, bundled, accounted) && !knownPackages.contains(reference)) {
                    unresolved.putIfAbsent(reference, bundledClass);
                }
            }
        }

        unresolved.forEach((name, referrer) -> problems.add(name + " (referenced by " + referrer + ")"));
        if (!problems.isEmpty()) {
            failBuild("Slice " + manifest.sliceName()
                     + " is not closed under bytecode reference (#767): " + problems.size()
                     + " class(es) the bundle needs are in neither the bundle nor any classpath jar: " + String.join("; ",
                                                                                                                     problems.stream()
                                                                                                                             .limit(20)
                                                                                                                             .toList()) + (problems.size() > 20
                                                                                                                                           ? "; ..."
                                                                                                                                           : ""));
        }
    }

    /// Whether a class named in the slice manifest would resolve in the slice's runtime loader, under EXACTLY that
    /// name: through [#resolves], with the module output as the own view. The output counts because a request,
    /// response or message type may be compiled there (annotation-processor output included), and a classpath jar
    /// because those types commonly live in a shared module.
    ///
    /// An array type (`byte[]`) is a type, not a class: its element type is looked up, and a primitive element
    /// has no file. A method-local class is never matched by a source name: javac numbers it `Outer$<n>name`, the
    /// number is not stable and two methods can declare the same simple name, so a loose match could satisfy one
    /// class with another. The generator therefore does not declare local records; the factory's bytecode reaches
    /// them and the reference rule gates them.
    private static boolean declaredClassResolves(String declared, Set<String> available, Set<String> accounted) {
        var element = declared.replace("[]", "");

        return PRIMITIVE_TYPES.contains(element) || resolves(toInternalName(SliceManifest.classToPath(element)),
                                                             available,
                                                             accounted);
    }

    /// THE resolver of the closure gate (#767, C-4029-2): a class is accepted if and only if the slice's runtime
    /// loader would resolve it, looked up in this order: `own` (what the caller counts as the slice's own classes:
    /// the module output for a declared class, the bundle for a reference), the classpath jars, and the JDK
    /// platform's exported packages ([PlatformTypes], the same predicate the processor uses to leave platform
    /// classes out of the manifest). Never `jdk.internal` or another unexported package. Both closure loops call
    /// this method; neither keeps a list of its own.
    private static boolean resolves(String internalName, Set<String> own, Set<String> classpath) {
        return own.contains(internalName) || classpath.contains(internalName) || PlatformTypes.isPlatformClass(internalName);
    }

    /// Which names the gate considers project references; see [#verifyClosure].
    private static Predicate<String> projectScope(Set<String> available) {
        var packages = packagesOf(available);
        var root = commonPackagePrefix(packages);

        return root.contains("/")
               ? name -> name.startsWith(root + "/")
               : name -> packages.contains(packageOf(name));
    }

    /// Longest common package prefix, on whole segments; empty when the packages share none.
    private static String commonPackagePrefix(Set<String> packages) {
        var prefix = packages.stream().findFirst().map(p -> p.split("/")).orElse(new String[0]);
        var length = prefix.length;

        for (var pkg : packages) {
            length = Math.min(length, commonSegments(prefix, pkg.split("/")));
        }

        return String.join("/", Arrays.copyOf(prefix, length));
    }

    private static int commonSegments(String[] left, String[] right) {
        var common = 0;

        while (common < left.length && common < right.length && left[common].equals(right[common])) {
            common++;
        }

        return common;
    }

    private static Set<String> packagesOf(Set<String> classNames) {
        return classNames.stream()
                         .map(PackageSlicesMojo::packageOf)
                         .collect(Collectors.toCollection(HashSet::new));
    }

    private static String packageOf(String internalName) {
        var slash = internalName.lastIndexOf('/');

        return slash < 0
               ? ""
               : internalName.substring(0, slash);
    }

    /// Internal names of every class in a readable jar of the resolved classpath. A jar that cannot be
    /// read fails the build: skipping it would turn a real dependency into a false "unresolved".
    private Set<String> classpathClassNames() throws MojoExecutionException {
        var names = new HashSet<String>();

        for (var artifact : project.getArtifacts()) {
            var file = artifact.getFile();

            if (file != null && file.isFile() && file.getName().endsWith(".jar")) {
                addJarClassNames(file, names);
            }
        }

        return names;
    }

    private static void addJarClassNames(File file, Set<String> names) throws MojoExecutionException {
        try (var jar = new JarFile(file)) {
            jar.stream()
               .map(JarEntry::getName)
               .filter(name -> name.endsWith(CLASS_SUFFIX))
               .map(PackageSlicesMojo::toInternalName)
               .forEach(names::add);
        } catch (IOException e) {
            throw new MojoExecutionException("Could not read classpath jar: " + file + " - " + e.getMessage(), e);
        }
    }

    /// Internal names of every class compiled into this module's output directory.
    private Set<String> compiledClassNames(Path classesPath) throws MojoExecutionException {
        if (!Files.isDirectory(classesPath)) {
            return Set.of();
        }

        try (var stream = Files.walk(classesPath)) {
            return stream.filter(Files::isRegularFile)
                         .map(path -> classesPath.relativize(path)
                                                 .toString()
                                                 .replace('\\', '/'))
                         .filter(name -> name.endsWith(CLASS_SUFFIX))
                         .map(PackageSlicesMojo::toInternalName)
                         .collect(Collectors.toSet());
        } catch (IOException e) {
            // An unreadable output directory must not read as "nothing to bundle" (#767): the closure would find nothing, silently.
            throw new MojoExecutionException("Could not scan compiled output: " + classesPath + " - " + e.getMessage(),
                                             e);
        }
    }

    /// Candidate internal names appearing anywhere in a class file's bytes. Decoded as ISO-8859-1 so
    /// every byte maps to exactly one char — the scan needs byte positions preserved, not correct text.
    private Set<String> scanReferences(Path classFile) throws MojoExecutionException {
        try {
            var content = new String(Files.readAllBytes(classFile), StandardCharsets.ISO_8859_1);
            var matcher = INTERNAL_NAME.matcher(content);
            var names = new HashSet<String>();

            while (matcher.find()) {
                var name = matcher.group();

                names.add(name);
                // A match can START EARLIER than the type name. Constant-pool entries are length-prefixed
                // with no separator, so bytes belonging to the PREVIOUS entry run into the first path
                // segment: an annotation descriptor reads as `ALorg/example/Foo`, not `org/example/Foo`
                // and not even `Lorg/example/Foo`. Neither a fixed one-character strip nor cutting at
                // '/' boundaries recovers it — the first cut at '/' drops `org` along with the noise.
                //
                // Offer every offset INSIDE the first segment instead. One of them is the real internal
                // name whenever the run-together prefix sits there, and the rest are dropped by the
                // intersection with actually-compiled names, exactly like every other candidate. Bounded
                // by the length of one package segment, so it stays cheap. Measured on this project:
                // 26 real classes recovered per class scanned, 146 spurious candidates discarded.
                var firstSlash = name.indexOf('/');

                for (var offset = 1; offset < firstSlash; offset++) {
                    names.add(name.substring(offset));
                }
            }

            return names;
        } catch (IOException e) {
            // A class whose references cannot be read would drop its whole subtree from the closure (#767).
            throw new MojoExecutionException("Could not scan class references: " + classFile + " - " + e.getMessage(), e);
        }
    }

    private static List<String> withNestedClasses(String internalName, Set<String> available) {
        var prefix = internalName + "$";

        return Stream.concat(Stream.of(internalName),
                             available.stream().filter(name -> name.startsWith(prefix)))
                     .toList();
    }

    private static String toInternalName(String relativePath) {
        return relativePath.substring(0,
                                      relativePath.length() - CLASS_SUFFIX.length());
    }

    private void addDirectoryClasses(JarArchiver archiver, Path dir, Path classesPath, Set<String> bundled) {
        if (!Files.isDirectory(dir)) {
            return;
        }

        try (var stream = Files.list(dir)) {
            stream.filter(p -> p.toString()
                                .endsWith(CLASS_SUFFIX))
                  .forEach(classFile -> {
                               var relativePath = classesPath.relativize(classFile)
                                                             .toString()
                                                             .replace('\\', '/');

                               if (bundled.add(toInternalName(relativePath))) {
                                   archiver.addFile(classFile.toFile(),
                                                    relativePath);
                               }
                           });
        } catch (IOException e) {
            getLog().debug("Could not read directory: " + dir + " - " + e.getMessage());
        }
    }

    private void bundleExternalLibs(JarArchiver archiver, List<Artifact> externalDeps) throws MojoExecutionException {
        for (var artifact : externalDeps) {
            var file = artifact.getFile();

            if (file == null || !file.exists()) {
                throw new MojoExecutionException("Dependency " + artifact.getId()
                                                + " has no file to bundle; the bundle would not be closed (#767)");
            }

            if (!file.getName().endsWith(".jar")) {
                // pom-type dependencies carry no classes
                continue;
            }

            try (var jar = new JarFile(file)) {
                Enumeration<JarEntry> entries = jar.entries();

                while (entries.hasMoreElements()) {
                    var entry = entries.nextElement();
                    var entryName = entry.getName();
                    // Skip META-INF files to avoid conflicts (except services)
                    if (entryName.startsWith("META-INF/") && !entryName.startsWith("META-INF/services/")) {
                        continue;
                    }
                    // Skip directories
                    if (entry.isDirectory()) {
                        continue;
                    }
                    // Skip module-info
                    if (entryName.equals("module-info.class")) {
                        continue;
                    }
                    // Extract and add to archiver
                    try (var input = jar.getInputStream(entry)) {
                        var tempFile = Files.createTempFile("jbct-", ".tmp");

                        tempFile.toFile().deleteOnExit();
                        Files.copy(input, tempFile, StandardCopyOption.REPLACE_EXISTING);
                        archiver.addFile(tempFile.toFile(), entryName);
                    }
                }
            } catch (IOException e) {
                // A half-bundled library is a non-closed bundle that builds green (#767).
                throw new MojoExecutionException("Could not bundle library: " + file.getName() + " - " + e.getMessage(),
                                                 e);
            }
        }
    }

    private String generateDependencyFile(SliceManifest manifest, DependencyClassification classification) {
        var sb = new StringBuilder();

        if (!classification.sharedDeps().isEmpty()) {
            sb.append("[shared]\n");
            for (var dep : classification.sharedDeps()) {
                sb.append(dep.groupId())
                  .append(":")
                  .append(dep.artifactId())
                  .append(":")
                  .append(dep.version())
                  .append("\n");
            }

            sb.append("\n");
        }

        if (!classification.infraDeps().isEmpty()) {
            sb.append("[infra]\n");
            for (var dep : classification.infraDeps()) {
                sb.append(dep.groupId())
                  .append(":")
                  .append(dep.artifactId())
                  .append(":")
                  .append(dep.version())
                  .append("\n");
            }

            sb.append("\n");
        }

        if (!classification.sliceDeps().isEmpty()) {
            sb.append("[slices]\n");
            for (var dep : classification.sliceDeps()) {
                sb.append(dep.groupId())
                  .append(":")
                  .append(dep.artifactId())
                  .append(":")
                  .append(dep.version())
                  .append("\n");
            }

            sb.append("\n");
        }

        return sb.toString();
    }

    private void addDependencyFile(JarArchiver archiver, SliceManifest manifest, String content) throws IOException {
        var factoryClassName = manifest.slicePackage() + "." + manifest.sliceName() + "Factory";
        var tempFile = Files.createTempFile("deps-", ".txt");

        tempFile.toFile().deleteOnExit();
        Files.writeString(tempFile, content);
        archiver.addFile(tempFile.toFile(), "META-INF/dependencies/" + factoryClassName);
    }

    private void addServiceFile(JarArchiver archiver, SliceManifest manifest) throws MojoExecutionException {
        var serviceFile = new File(classesDirectory,
                                   "META-INF/services/org.pragmatica.aether.http.adapter.SliceRouterFactory");

        if (!serviceFile.exists()) {
            return;
        }

        try {
            var routesClass = manifest.slicePackage() + "." + manifest.sliceName() + "Routes";
            var lines = Files.readAllLines(serviceFile.toPath());
            var filteredLines = lines.stream().filter(line -> line.trim()
                                                                  .equals(routesClass)).toList();

            if (!filteredLines.isEmpty()) {
                var tempService = Files.createTempFile("service-", ".txt");

                tempService.toFile().deleteOnExit();
                Files.writeString(tempService, String.join("\n", filteredLines));
                archiver.addFile(tempService.toFile(),
                                 "META-INF/services/org.pragmatica.aether.http.adapter.SliceRouterFactory");
                getLog().debug("Added service file entry for: " + routesClass);
            }
        } catch (IOException e) {
            throw new MojoExecutionException("Failed to add service file", e);
        }
    }

    /// Builds artifact → version mapping from dependency file.
    /// Maps "groupId:artifactId" → "1.0.0" (strips semver range prefix)
    private Map<String, String> buildVersionMap(String depsContent) {
        var map = new HashMap<String, String>();

        if (depsContent == null || depsContent.isEmpty()) {
            return map;
        }

        var lines = depsContent.split("\n");
        boolean inSlicesSection = false;

        for (var line : lines) {
            var trimmed = line.trim();

            if (trimmed.equals("[slices]")) {
                inSlicesSection = true;
                continue;
            }

            if (trimmed.startsWith("[")) {
                inSlicesSection = false;
            }

            if (inSlicesSection && !trimmed.isEmpty() && !trimmed.startsWith("#")) {
                // Parse: org.example:artifact-name:^1.0.0
                var parts = trimmed.split(":");

                if (parts.length == 3) {
                    var artifact = parts[0] + ":" + parts[1];
                    var version = stripSemverPrefix(parts[2]);

                    map.put(artifact, version);
                }
            }
        }

        return map;
    }

    /// Strip semver range prefix (^, ~) to get actual version.
    /// ^1.0.0 → 1.0.0, ~2.1.0 → 2.1.0, 1.0.0 → 1.0.0
    private String stripSemverPrefix(String version) {
        if (version.startsWith("^") || version.startsWith("~")) {
            return version.substring(1);
        }

        return version;
    }

    /// Transforms factory .class file to replace UNRESOLVED version strings in constant pool.
    /// Uses JEP 484 Class-File API for bytecode manipulation.
    private byte[] transformFactoryBytecode(File classFile, Map<String, String> versionMap) throws IOException {
        var originalBytes = Files.readAllBytes(classFile.toPath());

        if (versionMap.isEmpty()) {
            return originalBytes;
        }

        var cf = ClassFile.of();
        var classModel = cf.parse(originalBytes);

        return cf.transformClass(classModel, (builder, element) -> transformClassElement(builder, element, versionMap));
    }

    private void transformClassElement(ClassBuilder builder, ClassElement element, Map<String, String> versionMap) {
        if (element instanceof MethodModel methodModel) {
            builder.transformMethod(methodModel,
                                    (methodBuilder, methodElement) -> transformMethodElement(methodBuilder,
                                                                                             methodElement,
                                                                                             versionMap));
        } else {
            builder.with(element);
        }
    }

    private void transformMethodElement(MethodBuilder builder, MethodElement element, Map<String, String> versionMap) {
        if (element instanceof CodeModel codeModel) {
            builder.transformCode(codeModel,
                                  (codeBuilder, codeElement) -> transformCodeElement(codeBuilder,
                                                                                     codeElement,
                                                                                     versionMap));
        } else {
            builder.with(element);
        }
    }

    private void transformCodeElement(CodeBuilder builder, CodeElement element, Map<String, String> versionMap) {
        if (element instanceof ConstantInstruction.LoadConstantInstruction ldc && ldc.constantValue() instanceof String str) {
            replaceUnresolvedConstant(builder, element, str, versionMap);
        } else {
            builder.with(element);
        }
    }

    private void replaceUnresolvedConstant(CodeBuilder builder,
                                           CodeElement element,
                                           String str,
                                           Map<String, String> versionMap) {
        if (str.contains(":UNRESOLVED")) {
            var lastColonIdx = str.lastIndexOf(":UNRESOLVED");

            if (lastColonIdx > 0) {
                var artifact = str.substring(0, lastColonIdx);
                var version = versionMap.get(artifact);

                if (version != null) {
                    builder.loadConstant(artifact + ":" + version);
                    getLog().debug("Transformed: " + str + " → " + artifact + ":" + version);

                    return;
                }
            }
        }

        builder.with(element);
    }

    private void addClassFiles(JarArchiver archiver,
                               String className,
                               Map<String, String> versionMap,
                               Set<String> bundled) throws MojoExecutionException {
        var classesPath = classesDirectory.toPath();
        var paths = SliceManifest.classToPathsWithInner(className, classesPath);

        try {
            for (var relativePath : paths) {
                var classFile = new File(classesDirectory, relativePath);

                if (classFile.exists() && bundled.add(toInternalName(relativePath))) {
                    // Transform factory classes with UNRESOLVED versions
                    if (className.endsWith("Factory") && !versionMap.isEmpty() && relativePath.equals(className.replace('.',
                                                                                                                        '/') + CLASS_SUFFIX)) {
                        var transformedBytes = transformFactoryBytecode(classFile, versionMap);
                        // Write transformed bytecode to temp file for archiving
                        var tempClass = Files.createTempFile("factory-", ".class");

                        tempClass.toFile().deleteOnExit();
                        Files.write(tempClass, transformedBytes);
                        archiver.addFile(tempClass.toFile(), relativePath);
                        getLog().info("Transformed bytecode: " + className);
                    } else {
                        // Add non-factory classes and inner classes as-is
                        archiver.addFile(classFile, relativePath);
                    }
                }
            }
        } catch (IOException e) {
            throw new MojoExecutionException("Failed to transform factory bytecode", e);
        }
    }

    private void generatePom(SliceManifest manifest) throws MojoExecutionException {
        var artifactId = manifest.implArtifactId();
        var pomFile = new File(outputDirectory, artifactId + "-" + project.getVersion() + ".pom");

        try (var writer = new FileWriter(pomFile)) {
            writer.write(generatePomContent(manifest));
            getLog().debug("Generated POM: " + pomFile.getName());
        } catch (IOException e) {
            throw new MojoExecutionException("Failed to generate POM", e);
        }
    }

    private String generatePomContent(SliceManifest manifest) {
        var artifactId = manifest.implArtifactId();
        var sb = new StringBuilder();

        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n");
        sb.append("<project xmlns=\"http://maven.apache.org/POM/4.0.0\"\n");
        sb.append("         xmlns:xsi=\"http://www.w3.org/2001/XMLSchema-instance\"\n");
        sb.append("         xsi:schemaLocation=\"http://maven.apache.org/POM/4.0.0 http://maven.apache.org/xsd/maven-4.0.0.xsd\">\n");
        sb.append("    <modelVersion>4.0.0</modelVersion>\n");
        sb.append("\n");
        sb.append("    <groupId>").append(project.getGroupId()).append("</groupId>\n");
        sb.append("    <artifactId>").append(artifactId).append("</artifactId>\n");
        sb.append("    <version>").append(project.getVersion()).append("</version>\n");
        sb.append("    <packaging>jar</packaging>\n");
        sb.append("\n");
        sb.append("    <name>").append(manifest.sliceName()).append("</name>\n");
        sb.append("    <description>Generated slice artifact</description>\n");
        sb.append("\n");
        sb.append("    <dependencies>\n");
        // Slice depends on pragmatica-lite core
        sb.append("        <dependency>\n");
        sb.append("            <groupId>org.pragmatica-lite</groupId>\n");
        sb.append("            <artifactId>core</artifactId>\n");
        // version-literal: vestigial generated-pom dep coordinates; runtime resolves core/slice-api from the platform classpath — derive-or-drop tracked for rc3
        sb.append("            <version>0.11.2</version>\n");
        sb.append("        </dependency>\n");
        // And slice-api for runtime
        sb.append("        <dependency>\n");
        sb.append("            <groupId>org.pragmatica.aether</groupId>\n");
        sb.append("            <artifactId>slice-api</artifactId>\n");
        // version-literal: vestigial generated-pom dep coordinates; runtime resolves core/slice-api from the platform classpath — derive-or-drop tracked for rc3
        sb.append("            <version>0.1.0</version>\n");
        sb.append("        </dependency>\n");
        sb.append("    </dependencies>\n");
        sb.append("</project>\n");

        return sb.toString();
    }

    private record ArtifactInfo(String groupId, String artifactId, String version) {}

    /// `unpackaged` lists every declared slice dependency that would reach no `[slices]` entry (#1408);
    /// `unreadable` names every direct dependency whose jar could not be scanned for slice manifests.
    private record DependencyClassification(List<ArtifactInfo> sharedDeps,
                                            List<ArtifactInfo> infraDeps,
                                            List<ArtifactInfo> sliceDeps,
                                            List<Artifact> externalDeps,
                                            List<String> unpackaged,
                                            List<String> unreadable) {
        DependencyClassification {
            sharedDeps = List.copyOf(sharedDeps);
            infraDeps = List.copyOf(infraDeps);
            sliceDeps = List.copyOf(sliceDeps);
            externalDeps = List.copyOf(externalDeps);
            unpackaged = List.copyOf(unpackaged);
            unreadable = List.copyOf(unreadable);
        }
    }
}
