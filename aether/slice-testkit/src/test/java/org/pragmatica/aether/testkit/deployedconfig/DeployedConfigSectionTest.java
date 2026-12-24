// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.testkit.deployedconfig;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.slice.MethodHandle;
import org.pragmatica.aether.slice.ProvisioningContext;
import org.pragmatica.aether.slice.ResourceProviderFacade;
import org.pragmatica.aether.slice.SharedLibraryClassLoader;
import org.pragmatica.aether.slice.Slice;
import org.pragmatica.aether.slice.SliceActionConfig;
import org.pragmatica.aether.slice.SliceInvokerFacade;
import org.pragmatica.aether.slice.SliceLoadingContext;
import org.pragmatica.aether.slice.SliceManifest;
import org.pragmatica.aether.slice.SliceStore;
import org.pragmatica.aether.slice.dependency.SliceRegistry;
import org.pragmatica.aether.slice.repository.Location;
import org.pragmatica.aether.slice.repository.Repository;
import org.pragmatica.config.ConfigurationProvider;
import org.pragmatica.config.IntrinsicConfigProvider;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.type.TypeToken;
import org.pragmatica.lang.utils.Causes;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// A deployed slice declaring `@ResourceQualifier(type = ConfigurationSection.class)` must receive
/// its parsed config record, populated from the real configuration (#889).
///
/// This drives [SliceStore#loadSlice] — the actual deployment entry point, the one
/// `NodeDeploymentState` calls — against a real slice jar on disk: manifest, child-first
/// `SliceClassLoader`, `DependencyResolver`, the deferred slice-composite builder, and the
/// processor-generated `EndpointProbeFactory`. Nothing about the context is hand-built, which is
/// the whole point: a test that constructs its own `SliceCreationContext` through the
/// config-carrying overload bypasses precisely the code that was broken and would have passed
/// against the defect.
///
/// No ports and no cluster. The premise is falsifiable with a jar and a config provider.
class DeployedConfigSectionTest {
    private static final TimeSpan TIMEOUT = timeSpan(10).seconds();
    private static final String ARTIFACT_COORDS = "org.example:endpoint-probe:1.0.0";
    private static final String DEPENDENCY_COORDS = "org.example:endpoint-dependency:1.0.0";
    private static final String PACKAGE_PATH = "org/pragmatica/aether/testkit/deployedconfig";
    private static final String FACTORY_CLASS = "org.pragmatica.aether.testkit.deployedconfig.EndpointProbeFactory";
    private static final String ENVELOPE_VERSION = "1007";
    private static final String CONFIG_SECTION = "deployed.endpoint";

    /// The slice's OWN configuration layer, shipped inside the jar as `META-INF/resources.toml`
    /// the way `PackageSlicesMojo` ships it. Every key the record needs lives here, so the node
    /// composite below is purely an override layer and each field can be attributed to exactly one
    /// source. Distinctive values on purpose — a facade that returned defaults, empties or zeroes
    /// could not produce the render below.
    ///
    ///   - `host` is a `${secrets:...}` placeholder, resolved by the store's secret resolver;
    ///   - `port` and `weight` are shadowed by the operator override in the node composite;
    ///   - `secure` and `tags` exist ONLY here, and `tags` is a native TOML array (review S4).
    private static final String SLICE_RESOURCES_TOML = """
            [deployed.endpoint]
            host = "${secrets:endpoint/host}"
            port = 8080
            secure = true
            tags = ["alpha", "beta"]
            weight = 3
            """;

    private static final String RESOLVED_HOST = "vault.internal";

    /// The operator's override layer: node.toml under the KV overlay, in production. Deliberately
    /// carries only the keys it shadows, so a value that reaches the slice from here is provably an
    /// override and a value that does not is provably the slice's own.
    private static final Map<String, String> OPERATOR_OVERRIDES = Map.of(CONFIG_SECTION + ".port", "8443",
                                                                          CONFIG_SECTION + ".weight", "7");

    private static final String EXPECTED_RENDER = RESOLVED_HOST + "|8443|true|alpha+beta|7";

    @Test
    void deployedSlice_receivesParsedConfigRecord_withRealValues(@TempDir Path tempDir) throws Exception {
        var slice = loadDeployedSlice(tempDir, Option.some(nodeComposite()));

        assertThat(describe(slice)).describedAs("the deployed slice must observe the configured values, not a no-op facade's failures")
                                   .isEqualTo("probe=" + EXPECTED_RENDER);
    }

    /// The same load, attributed field by field to the layer that supplied it (review S3). One
    /// assertion per layer, so a regression in the composite's ORDER or in a single layer names
    /// itself instead of surfacing as a mismatched render string.
    @Test
    void deployedSlice_observesEachLayerOfTheComposite(@TempDir Path tempDir) throws Exception {
        var slice = loadDeployedSlice(tempDir, Option.some(nodeComposite()));
        var fields = describe(slice).substring("probe=".length())
                                    .split("\\|");

        assertThat(fields[0]).describedAs("host: a ${secrets:...} placeholder in the slice's own resources.toml, resolved at load")
                             .isEqualTo(RESOLVED_HOST);
        assertThat(fields[1]).describedAs("port: declared 8080 in resources.toml, the operator override must WIN")
                             .isEqualTo("8443");
        assertThat(fields[2]).describedAs("secure: lives only in the slice's own resources.toml")
                             .isEqualTo("true");
        assertThat(fields[3]).describedAs("tags: a native TOML array in the slice's own resources.toml, read as its elements")
                             .isEqualTo("alpha+beta");
        assertThat(fields[4]).describedAs("weight: declared 3 in resources.toml, the operator override must win for an optional too")
                             .isEqualTo("7");
    }

    /// The premise check, and the reason the assertion above means what it says.
    ///
    /// With no node-composite there is no slice-composite to serve and creation must FAIL. If this
    /// passed, the test above would be satisfied by something other than the config path — and the
    /// pre-#889 runtime is exactly this state on every deployment.
    ///
    /// It also pins the failure's SHAPE: absence refuses by name rather than degrading into the
    /// no-op's missing-key wording.
    @Test
    void deployedSlice_failsToCreate_whenNoConfigurationIsAvailable(@TempDir Path tempDir) throws Exception {
        var jar = packageSliceJar(tempDir, ARTIFACT_COORDS, SLICE_RESOURCES_TOML, List.of());
        var result = storeFor(SliceRegistry.sliceRegistry(), Map.of(ARTIFACT_COORDS, jar), Option.none()).loadSlice(artifact())
                                                                                                          .await(TIMEOUT);

        assertThat(result.isFailure()).describedAs("a config-section slice cannot be created when there is no configuration to read")
                                      .isTrue();
        result.onFailure(cause -> assertThat(cause.message()).describedAs("the refusal must name the missing SOURCE and the slice, not read as a missing key")
                                                              .contains("No configuration composite"));
    }

    /// Cross-loader sanity: the slice really was defined by the deployment's own child-first loader,
    /// so the value asserted above travelled the same path a deployed slice's would. Without this,
    /// a regression that quietly loaded the test's own classes would look identical.
    @Test
    void deployedSlice_isDefinedBySliceClassLoader_notTheTestClasspath(@TempDir Path tempDir) throws Exception {
        var slice = loadDeployedSlice(tempDir, Option.some(nodeComposite()));
        var probeInterface = probeInterfaceOf(slice);

        assertThat(probeInterface).describedAs("the deployed slice must use the slice loader's own copy of the interface")
                                  .isNotSameAs(EndpointProbe.class);
        assertThat(slice.getClass().getClassLoader()).isNotSameAs(getClass().getClassLoader());
    }

    /// A slice declaring a `[slices]` dependency reads ITS OWN composite, and so does that dependency
    /// when it is loaded as its own artifact (review S2; #3926).
    ///
    /// The parent's load no longer instantiates or registers the dependency, so the property is
    /// stated through the two loads the node actually performs. Both slices declare the same key with
    /// different values and nothing in the node layer overrides it: each must observe its own.
    @Test
    void sliceAndItsDeclaredDependency_eachReadItsOwnConfig_whenLoadedAsOwnEntries(@TempDir Path tempDir) throws Exception {
        var registry = SliceRegistry.sliceRegistry();
        var jars = Map.of(ARTIFACT_COORDS, packageSliceJar(tempDir, ARTIFACT_COORDS, tomlWithHost("parent.internal"), List.of(DEPENDENCY_COORDS)),
                          DEPENDENCY_COORDS, packageSliceJar(tempDir, DEPENDENCY_COORDS, tomlWithHost("dependency.internal"), List.of()));
        var store = storeFor(registry, jars, Option.some(emptyNodeComposite()));
        var parent = store.loadSlice(artifact(ARTIFACT_COORDS))
                          .await(TIMEOUT)
                          .fold(cause -> fail("parent load failed: " + cause.message()),
                                SliceStore.LoadedSlice::slice);

        assertThat(registry.lookup(artifact(DEPENDENCY_COORDS)).isPresent()).describedAs("the parent's load does not instantiate or register its [slices] dependency")
                                                                            .isFalse();

        var dependency = store.loadSlice(artifact(DEPENDENCY_COORDS))
                              .await(TIMEOUT)
                              .fold(cause -> fail("dependency load failed: " + cause.message()),
                                    SliceStore.LoadedSlice::slice);

        assertThat(describe(dependency)).describedAs("the dependency must observe ITS OWN resources.toml, not the parent's")
                                        .isEqualTo("probe=dependency.internal|8080|true|alpha+beta|3");
        assertThat(describe(parent)).describedAs("the parent keeps its own")
                                    .isEqualTo("probe=parent.internal|8080|true|alpha+beta|3");
    }

    /// The failure side of the same seam: a key the dependency needs and does not have fails ITS load
    /// naming the dependency — not by reading the parent's value for it, and not by pointing the
    /// operator at the parent.
    @Test
    void sliceLoadedAsOwnEntry_refusalNamesItself_whenItsOwnKeyIsMissing(@TempDir Path tempDir) throws Exception {
        var registry = SliceRegistry.sliceRegistry();
        var jars = Map.of(ARTIFACT_COORDS, packageSliceJar(tempDir, ARTIFACT_COORDS, tomlWithHost("parent.internal"), List.of(DEPENDENCY_COORDS)),
                          DEPENDENCY_COORDS, packageSliceJar(tempDir, DEPENDENCY_COORDS, TOML_WITHOUT_SECURE, List.of()));
        var store = storeFor(registry, jars, Option.some(emptyNodeComposite()));

        assertThat(store.loadSlice(artifact(ARTIFACT_COORDS)).await(TIMEOUT).isSuccess()).describedAs("the parent declares `secure` and loads")
                                                                                          .isTrue();

        var result = store.loadSlice(artifact(DEPENDENCY_COORDS)).await(TIMEOUT);

        assertThat(result.isFailure()).describedAs("the dependency must not be able to read `secure` from the parent")
                                      .isTrue();
        result.onFailure(cause -> {
                   assertThat(cause.message()).contains(CONFIG_SECTION + ".secure");
                   assertThat(cause.message()).describedAs("the refusal must name the slice that asked, which is the dependency")
                                               .contains(DEPENDENCY_COORDS);
               });
    }

    private Slice loadDeployedSlice(Path tempDir, Option<ConfigurationProvider> nodeComposite) throws IOException {
        var jar = packageSliceJar(tempDir, ARTIFACT_COORDS, SLICE_RESOURCES_TOML, List.of());

        return storeFor(SliceRegistry.sliceRegistry(), Map.of(ARTIFACT_COORDS, jar), nodeComposite).loadSlice(artifact())
                                                                                                    .await(TIMEOUT)
                                                                                                    .fold(cause -> fail("slice load failed: " + cause.message()),
                                                                                                          SliceStore.LoadedSlice::slice);
    }

    /// A complete, self-contained slice layer with a distinguishable host, for the two-slice
    /// dependency tests. No secrets, so both slices resolve against the same store.
    private static String tomlWithHost(String host) {
        return """
                [deployed.endpoint]
                host = "%s"
                port = 8080
                secure = true
                tags = ["alpha", "beta"]
                weight = 3
                """.formatted(host);
    }

    private static final String TOML_WITHOUT_SECURE = """
            [deployed.endpoint]
            host = "dependency.internal"
            port = 8080
            tags = ["alpha", "beta"]
            """;

    /// A node composite that is PRESENT (so a slice composite is built at all) but overrides
    /// nothing, so every value a slice observes is attributable to its own layer.
    private static ConfigurationProvider emptyNodeComposite() {
        return IntrinsicConfigProvider.intrinsicConfigProvider("node.toml", Map.of());
    }

    /// Invoke the slice's own method across the classloader boundary.
    ///
    /// The `Method` is taken from the SLICE LOADER's copy of the public interface rather than from
    /// the implementing record, which is a local class and therefore not publicly accessible. The
    /// return travels as a `String`, a JDK type both loaders share.
    private static String describe(Slice slice) throws Exception {
        var method = probeInterfaceOf(slice).getMethod("describe", String.class);
        var promise = (Promise<?>) method.invoke(slice, "probe");

        return promise.await(TIMEOUT)
                      .fold(cause -> fail("describe failed: " + cause.message()), String::valueOf);
    }

    private static Class<?> probeInterfaceOf(Slice slice) throws ClassNotFoundException {
        return slice.getClass()
                    .getClassLoader()
                    .loadClass(EndpointProbe.class.getName());
    }

    private static ConfigurationProvider nodeComposite() {
        return IntrinsicConfigProvider.intrinsicConfigProvider("node.toml", OPERATOR_OVERRIDES);
    }

    /// The one secret the fixture asks for. Any other path is a failure, so a placeholder the test
    /// did not plan for cannot resolve to something plausible by accident.
    private static Promise<String> resolveSecret(String path) {
        return "endpoint/host".equals(path)
               ? Promise.success(RESOLVED_HOST)
               : Causes.cause("no such secret in this fixture: " + path).promise();
    }

    private static Artifact artifact() {
        return artifact(ARTIFACT_COORDS);
    }

    private static Artifact artifact(String coords) {
        return Artifact.artifact(coords).unwrap();
    }

    /// Wire the store the way `AetherNode` does, minus the parts this slice does not use: a
    /// repository that serves the jars by coordinate, the registry (the caller's, so a dependency
    /// registered during a load can be looked up afterwards), the node-composite under test and
    /// the secret resolver for the slice's own layer. The resource facade refuses everything on
    /// purpose — [EndpointProbe] declares no resources, so a working one could only mask a failure.
    private static SliceStore storeFor(SliceRegistry registry, Map<String, Path> jars, Option<ConfigurationProvider> nodeComposite) {
        return SliceStore.sliceStore(registry,
                                     List.of(repositoryServing(jars)),
                                     new SharedLibraryClassLoader(DeployedConfigSectionTest.class.getClassLoader()),
                                     REFUSING_INVOKER,
                                     REFUSING_RESOURCES,
                                     SliceActionConfig.sliceActionConfig(),
                                     nodeComposite,
                                     Option.none(),
                                     Option.some(DeployedConfigSectionTest::resolveSecret),
                                     SliceLoadingContext.noResourceOverlay());
    }

    /// Serves exactly the jars the test packaged. An artifact nobody packaged is a failure, not a
    /// fallback to some other jar — a dependency resolved to the wrong jar would look like a pass.
    private static Repository repositoryServing(Map<String, Path> jars) {
        return artifact -> Option.option(jars.get(artifact.asString()))
                                 .toResult(Causes.cause("no jar packaged for " + artifact.asString()))
                                 .flatMap(jar -> Location.location(artifact, toUrl(jar)))
                                 .async();
    }

    private static java.net.URL toUrl(Path jar) {
        return Result.lift(Causes::fromThrowable, () -> jar.toUri().toURL())
                     .expect("temp jar path must be a valid URL");
    }

    /// Package the compiled fixture — including the processor-generated `EndpointProbeFactory` and
    /// every synthetic local-record class both it and [EndpointProbe] produce — plus the slice's
    /// own `META-INF/resources.toml` and, when it has `[slices]` dependencies, the dependency file
    /// under `META-INF/dependencies/`, into a slice jar shaped the way `PackageSlicesMojo` shapes
    /// a real one. The same classes serve every coordinate: a dependency is just another jar with
    /// its own manifest and its own config layer, loaded in its own child-first loader.
    ///
    /// The whole package directory is swept rather than a hand-listed set of classes: the local
    /// records compile to synthetic names (`EndpointProbeFactory$1endpointProbeSlice`) that a list
    /// would silently miss, and a missing class surfaces as a confusing load failure rather than as
    /// a packaging error.
    private static Path packageSliceJar(Path tempDir, String coords, String resourcesToml, List<String> sliceDependencies) throws IOException {
        var jar = tempDir.resolve(coords.split(":")[1] + ".jar");

        try (var out = new JarOutputStream(Files.newOutputStream(jar), sliceManifest(coords))) {
            for (var classFile : sliceClassFiles()) {
                writeEntry(out, PACKAGE_PATH + "/" + classFile.getFileName(), Files.readAllBytes(classFile));
            }

            writeEntry(out, "META-INF/resources.toml", resourcesToml.getBytes(StandardCharsets.UTF_8));

            if (!sliceDependencies.isEmpty()) {
                writeEntry(out, "META-INF/dependencies/" + FACTORY_CLASS, dependencyFile(sliceDependencies).getBytes(StandardCharsets.UTF_8));
            }
        }

        return jar;
    }

    /// The `[slices]` section exactly as `PackageSlicesMojo` emits it: one coordinate per line.
    private static String dependencyFile(List<String> sliceDependencies) {
        return "[slices]\n" + String.join("\n", sliceDependencies) + "\n";
    }

    private static Manifest sliceManifest(String coords) {
        var manifest = new Manifest();
        var attributes = manifest.getMainAttributes();

        attributes.put(Attributes.Name.MANIFEST_VERSION, "1.0");
        attributes.putValue(SliceManifest.SLICE_ARTIFACT_ATTR, coords);
        attributes.putValue(SliceManifest.SLICE_CLASS_ATTR, FACTORY_CLASS);
        attributes.putValue(SliceManifest.ENVELOPE_VERSION_ATTR, ENVELOPE_VERSION);

        return manifest;
    }

    /// Every compiled class of the fixture package EXCEPT this test's own — the test never runs
    /// inside the slice loader, and shipping it would only add a class nobody loads.
    private static List<Path> sliceClassFiles() throws IOException {
        try (var files = Files.list(packageDirectory())) {
            return files.filter(path -> path.getFileName().toString().endsWith(".class"))
                        .filter(path -> !path.getFileName().toString().startsWith(DeployedConfigSectionTest.class.getSimpleName()))
                        .sorted()
                        .toList();
        }
    }

    private static Path packageDirectory() {
        var url = DeployedConfigSectionTest.class.getClassLoader()
                                                  .getResource(PACKAGE_PATH);

        return Result.lift(Causes::fromThrowable, () -> Path.of(url.toURI()))
                     .expect("fixture package must be on the test classpath as a directory");
    }

    private static void writeEntry(JarOutputStream out, String name, byte[] content) throws IOException {
        out.putNextEntry(new JarEntry(name));
        out.write(content);
        out.closeEntry();
    }

    private static final SliceInvokerFacade REFUSING_INVOKER = new SliceInvokerFacade() {
        @Override
        public <R, T> Result<MethodHandle<R, T>> methodHandle(String artifact,
                                                              String method,
                                                              TypeToken<T> requestType,
                                                              TypeToken<R> responseType) {
            return Causes.cause("Slice invocation not configured for this fixture").result();
        }
    };

    private static final ResourceProviderFacade REFUSING_RESOURCES = new ResourceProviderFacade() {
        @Override
        public <T> Promise<T> provide(Class<T> resourceType, String configSection) {
            return Causes.cause("EndpointProbe must declare no resources").promise();
        }

        @Override
        public <T> Promise<T> provide(Class<T> resourceType, String configSection, ProvisioningContext context) {
            return Causes.cause("EndpointProbe must declare no resources").promise();
        }

        @Override
        public Promise<Unit> releaseAll(String sliceId) {
            return Promise.unitPromise();
        }
    };
}
