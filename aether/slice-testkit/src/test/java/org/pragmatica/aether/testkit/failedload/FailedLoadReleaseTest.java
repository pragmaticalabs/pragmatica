// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.testkit.failedload;

import java.io.IOException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.resource.ResourceFactory;
import org.pragmatica.aether.resource.SliceScopedResourceProvider;
import org.pragmatica.aether.resource.SpiResourceProvider;
import org.pragmatica.aether.slice.MethodHandle;
import org.pragmatica.aether.slice.ProvisioningContext;
import org.pragmatica.aether.slice.ResourceProviderFacade;
import org.pragmatica.aether.slice.SharedLibraryClassLoader;
import org.pragmatica.aether.slice.SliceActionConfig;
import org.pragmatica.aether.slice.SliceInvokerFacade;
import org.pragmatica.aether.slice.SliceManifest;
import org.pragmatica.aether.slice.SliceStore;
import org.pragmatica.aether.slice.dependency.SliceRegistry;
import org.pragmatica.aether.slice.repository.Location;
import org.pragmatica.aether.slice.repository.Repository;
import org.pragmatica.aether.testkit.trackedresource.TrackedConfig;
import org.pragmatica.aether.testkit.trackedresource.TrackedResource;
import org.pragmatica.config.IntrinsicConfigProvider;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.type.TypeToken;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.serialization.SliceCodec;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// A load that fails after the slice opened resources leaves none of them open (#2975): neither one the slice's OWN
/// provider opened, nor the slice's hold on a pool it shares with other slices of the node.
///
/// A real slice jar, `SliceStore`, `SpiResourceProvider` and `SliceScopedResourceProvider`, wired as the node wires them.
/// Not a running cluster.
class FailedLoadReleaseTest {
    private static final TimeSpan TIMEOUT = timeSpan(10).seconds();
    private static final long CLOSE_WINDOW_MILLIS = 5_000;
    private static final long QUIET_WINDOW_MILLIS = 500;
    private static final String COORDS = "org.example:failed-load:1.0.0";
    private static final String OTHER_SLICE = "org.example:other:1.0.0";
    private static final String SHARED_POOL = "shared-pool";
    private static final String SLICE_RESOURCES_TOML = """
            [own.resource]
            name = "own"

            [tracked.resource]
            name = "shared-pool"
            """;

    @TempDir
    Path tempDir;

    private final SharedTrackedFactory sharedFactory = SharedTrackedFactory.sharedTrackedFactory();
    private final SpiResourceProvider nodeProvider = SpiResourceProvider.spiResourceProvider(List.of(sharedFactory),
                                                                                             (_, _) -> Result.success(new TrackedConfig(SHARED_POOL)));
    private final RecordingFacade facade = new RecordingFacade(nodeProvider.facade(), new CopyOnWriteArrayList<>());
    private final SliceRegistry registry = SliceRegistry.sliceRegistry();
    private final SharedLibraryClassLoader sharedLoader = new SharedLibraryClassLoader(getClass().getClassLoader());
    private URL jar;

    @BeforeEach
    void setUp() throws IOException {
        FailedLoadProbe.reset(true);
        jar = packageSliceJar(tempDir);
    }

    @AfterEach
    void closeLoader() throws Exception {
        sharedLoader.close();
    }

    @Test
    void aLoadFailingAfterTheSlicesOwnProviderOpenedAResource_closesIt() throws InterruptedException {
        assertLoadFails(store());

        assertThat(FailedLoadProbe.openedCount()).as("precondition: the slice's own provider opened its resource").isEqualTo(1);
        assertThat(within(CLOSE_WINDOW_MILLIS, () -> FailedLoadProbe.closedCount() > 0)).as("the slice's own resource is closed").isTrue();
        assertThat(FailedLoadProbe.closedCount()).isEqualTo(1);
    }

    @Test
    void aFailedLoad_givesUpItsHoldOnASharedPoolOnce_andThePoolClosesOnceWithItsLastHolder() throws InterruptedException {
        nodeProvider.provide(TrackedResource.class, "tracked.resource", otherSlice()).await(TIMEOUT).unwrap();

        assertLoadFails(store());

        assertThat(within(CLOSE_WINDOW_MILLIS, () -> !facade.released().isEmpty())).as("the node's provider is released too").isTrue();
        assertThat(within(QUIET_WINDOW_MILLIS, () -> facade.released().size() > 1)).as("a second release could take the hold of a retried load").isFalse();
        assertThat(facade.released()).containsExactly(COORDS);
        assertThat(sharedFactory.pools()).as("precondition: both slices held one pool").hasSize(1);
        assertThat(sharedFactory.pools().getFirst().closes().get()).as("the other slice still holds the pool").isZero();

        nodeProvider.releaseAll(OTHER_SLICE).await(TIMEOUT).unwrap();

        assertThat(sharedFactory.pools().getFirst().closes().get()).as("no hold of the failed load is left").isEqualTo(1);
    }

    @Test
    void aFailedLoadOfAnAlreadyRegisteredSlice_leavesTheRegisteredSliceItsResources() throws InterruptedException {
        FailedLoadProbe.reset(false);
        store().loadSlice(artifact()).await(TIMEOUT).unwrap();
        FailedLoadProbe.codecThrowsFromNowOn();

        assertLoadFails(store());

        assertThat(within(QUIET_WINDOW_MILLIS, this::registeredSliceTouched)).as("the registered slice lost a resource or its registration").isFalse();
        assertThat(FailedLoadProbe.openedCount()).as("precondition: the registered slice holds its own resource").isEqualTo(1);
    }

    private boolean registeredSliceTouched() {
        return FailedLoadProbe.closedCount() > 0 || !facade.released().isEmpty() || registry.lookup(artifact()).isEmpty();
    }

    private static void assertLoadFails(SliceStore store) {
        assertThat(store.loadSlice(artifact()).await(TIMEOUT).isFailure()).as("precondition: the load fails").isTrue();
    }

    /// The unwind is an event of the failed load, so it may complete just after the caller sees the failure.
    private static boolean within(long millis, BooleanSupplier condition) throws InterruptedException {
        var deadline = System.nanoTime() + millis * 1_000_000;

        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }

        return condition.getAsBoolean();
    }

    private static Artifact artifact() {
        return Artifact.artifact(COORDS).unwrap();
    }

    private static ProvisioningContext otherSlice() {
        return ProvisioningContext.provisioningContext().withExtension(String.class, OTHER_SLICE);
    }

    private SliceStore store() {
        return SliceStore.sliceStore(registry,
                                     List.of(repository()),
                                     sharedLoader,
                                     RefusingInvoker.INSTANCE,
                                     facade,
                                     SliceActionConfig.sliceActionConfig(),
                                     Option.some(IntrinsicConfigProvider.intrinsicConfigProvider("node.toml", Map.of())),
                                     Option.some(SliceCodec.sliceCodec(List.of())),
                                     Option.none(),
                                     sliceLoader -> SliceScopedResourceProvider.sliceScopedResourceProvider(sliceLoader, facade));
    }

    private Repository repository() {
        return requested -> Location.location(requested, jar).async();
    }

    private static URL packageSliceJar(Path directory) throws IOException {
        var path = directory.resolve("failed-load.jar");

        try (var out = new JarOutputStream(Files.newOutputStream(path), manifest())) {
            for (var type : List.of(ResourceHoldingFactory.class, OwnResource.class, OwnResourceFactory.class)) {
                writeEntry(out, classEntry(type.getName()), classBytes(type.getName()));
            }

            var sliceClass = ResourceHoldingFactory.class.getName() + "$ResourceHoldingSlice";

            writeEntry(out, classEntry(sliceClass), classBytes(sliceClass));
            writeEntry(out, "META-INF/services/" + ResourceFactory.class.getName(), utf8(OwnResourceFactory.class.getName()));
            writeEntry(out, "META-INF/resources.toml", utf8(SLICE_RESOURCES_TOML));
        }

        return path.toUri().toURL();
    }

    private static Manifest manifest() {
        var manifest = new Manifest();
        var attributes = manifest.getMainAttributes();

        attributes.put(Attributes.Name.MANIFEST_VERSION, "1.0");
        attributes.putValue(SliceManifest.SLICE_ARTIFACT_ATTR, COORDS);
        attributes.putValue(SliceManifest.SLICE_CLASS_ATTR, ResourceHoldingFactory.class.getName());

        return manifest;
    }

    private static String classEntry(String className) {
        return className.replace('.', '/') + ".class";
    }

    private static byte[] classBytes(String className) throws IOException {
        try (var stream = FailedLoadReleaseTest.class.getClassLoader().getResourceAsStream(classEntry(className))) {
            return stream.readAllBytes();
        }
    }

    private static byte[] utf8(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static void writeEntry(JarOutputStream out, String name, byte[] content) throws IOException {
        out.putNextEntry(new JarEntry(name));
        out.write(content);
        out.closeEntry();
    }

    /// The node's facade, recording every scope it is asked to release.
    private record RecordingFacade(ResourceProviderFacade node, List<String> released) implements ResourceProviderFacade {
        @Override
        public <T> Promise<T> provide(Class<T> resourceType, String configSection) {
            return node.provide(resourceType, configSection);
        }

        @Override
        public <T> Promise<T> provide(Class<T> resourceType, String configSection, ProvisioningContext context) {
            return node.provide(resourceType, configSection, context);
        }

        @Override
        public Promise<Unit> releaseAll(String sliceId) {
            released.add(sliceId);

            return node.releaseAll(sliceId);
        }
    }

    private enum RefusingInvoker implements SliceInvokerFacade {
        INSTANCE;

        @Override
        public <R, T> Result<MethodHandle<R, T>> methodHandle(String sliceArtifact,
                                                              String methodName,
                                                              TypeToken<T> requestType,
                                                              TypeToken<R> responseType) {
            return Causes.cause("slice-to-slice invocation is not used by this fixture").result();
        }
    }
}
