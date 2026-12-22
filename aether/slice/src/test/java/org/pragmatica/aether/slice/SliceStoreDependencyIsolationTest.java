// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice;

import java.io.IOException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.slice.dependency.ProbingFactory;
import org.pragmatica.aether.slice.dependency.SliceRegistry;
import org.pragmatica.aether.slice.repository.Location;
import org.pragmatica.aether.slice.repository.Repository;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.type.TypeToken;
import org.pragmatica.lang.utils.Causes;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

/// #3926, invariant I1 through a REAL `SliceStore.loadSlice` over real slice jars: loading artifact A runs exactly A's
/// factory and registers exactly A. A `[slices]` dependency B is neither instantiated nor registered on the consumer's
/// node (nothing hands the instance to A, and B is deployed and loaded as its own artifact wherever the blueprint
/// places it), yet B's jar still reaches A's class loader, because A needs B's API types.
@Timeout(120)
class SliceStoreDependencyIsolationTest {
    private static final Artifact CONSUMER = artifact("org.example:consumer:1.0.0");
    private static final Artifact PROVIDER = artifact("org.example:provider:1.0.0");
    private static final String PROBING_CLASS = "org.pragmatica.aether.slice.dependency.ProbingFactory";
    private static final String LOADER_PROBE_CLASS = "org.pragmatica.aether.slice.dependency.LoaderProbeFactory";
    private static final SliceInvokerFacade STUB_INVOKER = new SliceInvokerFacade() {
        @Override
        public <R, T> Result<MethodHandle<R, T>> methodHandle(String artifact, String method, TypeToken<T> requestType, TypeToken<R> responseType) {
            return Causes.cause("Stub invoker").result();
        }
    };

    @TempDir
    Path tempDir;

    private final SharedLibraryClassLoader sharedLoader = new SharedLibraryClassLoader(getClass().getClassLoader());
    private final SliceRegistry registry = SliceRegistry.sliceRegistry();
    private final RecordingResources resources = new RecordingResources();
    private URL providerJar;
    private SliceStore store;

    @BeforeEach
    void setUp() throws IOException {
        ProbingFactory.created.clear();
        providerJar = jar(PROVIDER, "");
        var jars = Map.of(CONSUMER.asString(), jar(CONSUMER, "[slices]\n" + PROVIDER.asString() + "\n"),
                          PROVIDER.asString(), providerJar);

        store = storeOver(art -> Promise.success(new Location(art, jars.get(art.asString()))));
    }

    private SliceStore storeOver(Repository repository) {
        return SliceStore.sliceStore(registry,
                                     List.of(repository),
                                     sharedLoader,
                                     STUB_INVOKER,
                                     resources,
                                     SliceActionConfig.sliceActionConfig(),
                                     Option.empty(),
                                     Option.empty(),
                                     Option.empty(),
                                     SliceLoadingContext.noResourceOverlay(),
                                     Option.empty());
    }

    @AfterEach
    void closeLoader() throws Exception {
        sharedLoader.close();
    }

    @Test
    void loadSlice_runsOnlyTheRequestedFactory_andInstantiatesNoDependency() {
        var loaded = store.loadSlice(CONSUMER).await();

        assertThat(loaded.isSuccess()).as("the consumer loads").isTrue();
        assertThat(ProbingFactory.created).as("exactly the consumer's factory ran: the [slices] dependency was not instantiated")
                                          .containsExactly(CONSUMER.asString());
    }

    @Test
    void loadSlice_registersOnlyTheRequestedSlice() {
        store.loadSlice(CONSUMER).await();

        assertThat(registry.lookup(CONSUMER).isPresent()).as("the consumer is registered").isTrue();
        assertThat(registry.lookup(PROVIDER).isPresent()).as("the dependency is not registered on the consumer's node").isFalse();
        assertThat(registry.allArtifacts()).containsExactly(CONSUMER);
        assertThat(store.loaded()).as("the store holds one entry: the consumer's").hasSize(1);
    }

    @Test
    void loadSlice_provisionsNoResourceUnderTheDependencysScope() {
        store.loadSlice(CONSUMER).await();

        assertThat(resources.scopes).as("resources were provisioned only under the consumer's scope")
                                    .containsExactly(CONSUMER.asString());
    }

    @Test
    void loadSlice_keepsTheDependencyJarOnTheConsumersClassLoader() throws Exception {
        var probeConsumer = artifact("org.example:probe-consumer:1.0.0");
        var jars = Map.of(probeConsumer.asString(), jarWithClassBytes(probeConsumer, LOADER_PROBE_CLASS, "[slices]\n" + PROVIDER.asString() + "\n"),
                          PROVIDER.asString(), providerJar);
        var probeStore = storeOver(art -> Promise.success(new Location(art, jars.get(art.asString()))));

        probeStore.loadSlice(probeConsumer)
                  .await()
                  .onFailure(cause -> Assertions.fail("the consumer must load: " + cause.message()))
                  .onSuccess(loaded -> assertThat(loaded.slice().getClass().getClassLoader()).isInstanceOfSatisfying(SliceClassLoader.class,
                                                                                                                      this::assertCarriesDependencyJar));
    }

    private void assertCarriesDependencyJar(SliceClassLoader loader) {
        assertThat(Arrays.stream(loader.getURLs()).map(URL::toExternalForm).toList())
            .as("the dependency's jar stays on the consumer's loader: the consumer needs the dependency's API types")
            .contains(providerJar.toExternalForm());
    }

    // ---------------------------------------------------------------- scaffolding

    private static Artifact artifact(String coordinates) {
        return Artifact.artifact(coordinates).unwrap();
    }

    private URL jar(Artifact sliceArtifact, String dependencies) throws IOException {
        return jarWithClassBytes(sliceArtifact, PROBING_CLASS, dependencies, false);
    }

    private URL jarWithClassBytes(Artifact sliceArtifact, String sliceClass, String dependencies) throws IOException {
        return jarWithClassBytes(sliceArtifact, sliceClass, dependencies, true);
    }

    private URL jarWithClassBytes(Artifact sliceArtifact, String sliceClass, String dependencies, boolean embedClass) throws IOException {
        var manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        manifest.getMainAttributes().putValue("Slice-Artifact", sliceArtifact.asString());
        manifest.getMainAttributes().putValue("Slice-Class", sliceClass);
        var path = tempDir.resolve(sliceArtifact.asString().replace(":", "-") + ".jar");

        try (var out = new JarOutputStream(Files.newOutputStream(path), manifest)) {
            out.putNextEntry(new JarEntry("META-INF/dependencies/" + sliceClass));
            out.write(dependencies.getBytes(StandardCharsets.UTF_8));
            out.closeEntry();

            if (embedClass) {
                embed(out, sliceClass);
            }
        }

        return path.toUri().toURL();
    }

    private static void embed(JarOutputStream out, String className) throws IOException {
        var entry = className.replace('.', '/') + ".class";

        try (var in = SliceStoreDependencyIsolationTest.class.getClassLoader().getResourceAsStream(entry)) {
            out.putNextEntry(new JarEntry(entry));
            out.write(in.readAllBytes());
            out.closeEntry();
        }
    }

    /// Records the slice scope of every provisioning, as the node's provider receives it from the slice-aware wrapper.
    private static final class RecordingResources implements ResourceProviderFacade {
        private final List<String> scopes = new CopyOnWriteArrayList<>();

        @Override
        public <T> Promise<T> provide(Class<T> resourceType, String configSection) {
            return Causes.cause("unscoped provisioning is not expected: a slice provisions through the context overload").promise();
        }

        @Override
        public <T> Promise<T> provide(Class<T> resourceType, String configSection, ProvisioningContext context) {
            context.extension(String.class).onSuccess(scopes::add);

            return Promise.success(resourceType.cast("probe"));
        }

        @Override
        public Promise<Unit> releaseAll(String sliceId) {
            return Promise.unitPromise();
        }
    }
}
