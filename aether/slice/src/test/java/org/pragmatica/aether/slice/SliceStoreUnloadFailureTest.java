// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice;

import java.io.IOException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.slice.SliceStore.sliceStore;
import org.pragmatica.aether.slice.dependency.SliceRegistry;
import org.pragmatica.aether.slice.repository.Location;
import org.pragmatica.aether.slice.repository.Repository;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Functions.Fn0;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.CoreError;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.type.TypeToken;
import org.pragmatica.lang.utils.Causes;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

/// #3933, invariant I2: once `unloadSlice` has taken the entry out of the store, the slice is unregistered and its class
/// loader closed whatever `stop()` or the config-watch release did (success, failure, timeout), and the first failure
/// reaches the caller. Driven in production order (`loadSlice`, `activateSlice`, `unloadSlice`) through a real store
/// loading a real jar; the entry is gone by the time the unload ends, so nothing else would ever retry the cleanup.
@Timeout(60)
class SliceStoreUnloadFailureTest {
    private static final Artifact SLICE = Artifact.artifact("org.example:stop-control:1.0.0").unwrap();
    private static final String SLICE_CLASS = "org.pragmatica.aether.slice.StopControlFactory";
    private static final String MARKER_RESOURCE = "META-INF/dependencies/" + SLICE_CLASS;
    private static final Cause STOP_FAILED = Causes.cause("stop failed");
    private static final Cause RELEASE_FAILED = Causes.cause("config release failed");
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
    private final AtomicReference<Cause> releaseOutcome = new AtomicReference<>();
    private sliceStore store;

    @BeforeEach
    void setUp() throws IOException {
        StopControl.stop = Promise::unitPromise;
        StopControl.stopCalls.set(0);
        releaseOutcome.set(null);

        var location = new Location(SLICE, jar());
        Repository repository = _ -> Promise.success(location);
        var base = SliceActionConfig.sliceActionConfig();
        var config = new SliceActionConfig(base.loadingTimeout(),
                                           base.activatingTimeout(),
                                           base.deactivatingTimeout(),
                                           base.unloadingTimeout(),
                                           TimeSpan.timeSpan(300).millis(),
                                           base.repositories(),
                                           base.frameworkJarsPath());

        store = (sliceStore) SliceStore.sliceStore(registry,
                                                   List.of(repository),
                                                   sharedLoader,
                                                   STUB_INVOKER,
                                                   noResources(),
                                                   config,
                                                   Option.empty(),
                                                   Option.empty(),
                                                   Option.empty(),
                                                   SliceLoadingContext.noResourceOverlay(),
                                                   Option.some(new ScriptedFeed(releaseOutcome)));
    }

    @AfterEach
    void closeLoader() throws Exception {
        StopControl.stop = Promise::unitPromise;
        sharedLoader.close();
    }

    @Test
    void successfulUnload_unregistersAndClosesTheLoader() {
        var loader = loadAndActivate();

        var unloaded = store.unloadSlice(SLICE).await();

        assertThat(unloaded.isSuccess()).as("control: a clean unload succeeds").isTrue();
        assertCleanedUp(loader);
    }

    @Test
    void failingStop_stillUnregistersAndClosesTheLoader_andReturnsTheStopFailure() {
        StopControl.stop = STOP_FAILED::promise;
        var loader = loadAndActivate();

        var unloaded = store.unloadSlice(SLICE).await();

        assertFailedWith(unloaded, STOP_FAILED);
        assertCleanedUp(loader);
    }

    @Test
    void stopThatNeverCompletes_stillUnregistersAndClosesTheLoader_andReturnsTheTimeout() {
        StopControl.stop = Promise::<Unit> promise;
        var loader = loadAndActivate();

        var unloaded = store.unloadSlice(SLICE).await();

        assertThat(unloaded.isFailure()).as("the unload of a slice whose stop never completes fails").isTrue();
        unloaded.onFailure(cause -> assertThat(cause).isInstanceOf(CoreError.Timeout.class));
        assertCleanedUp(loader);
    }

    @Test
    void failingConfigRelease_stillStopsUnregistersAndClosesTheLoader_andReturnsTheReleaseFailure() {
        releaseOutcome.set(RELEASE_FAILED);
        var loader = loadAndActivate();

        var unloaded = store.unloadSlice(SLICE).await();

        assertFailedWith(unloaded, RELEASE_FAILED);
        assertThat(StopControl.stopCalls.get()).as("a failed release must not skip stop()").isEqualTo(1);
        assertCleanedUp(loader);
    }

    @Test
    void failingReleaseAndFailingStop_returnTheFirstFailure_andStillCleanUp() {
        releaseOutcome.set(RELEASE_FAILED);
        StopControl.stop = STOP_FAILED::promise;
        var loader = loadAndActivate();

        var unloaded = store.unloadSlice(SLICE).await();

        assertFailedWith(unloaded, RELEASE_FAILED);
        assertThat(StopControl.stopCalls.get()).isEqualTo(1);
        assertCleanedUp(loader);
    }

    private SliceClassLoader loadAndActivate() {
        assertThat(store.loadSlice(SLICE).await().isSuccess()).as("precondition: the slice loads").isTrue();
        assertThat(store.activateSlice(SLICE).await().isSuccess()).as("precondition: the slice activates").isTrue();
        assertThat(registry.lookup(SLICE).isPresent()).as("precondition: the slice is registered").isTrue();

        var loader = store.entries().get(SLICE).await().unwrap().classLoader();

        assertThat(loader.getResource(MARKER_RESOURCE)).as("precondition: the loader is open").isNotNull();
        return loader;
    }

    private void assertCleanedUp(SliceClassLoader loader) {
        assertThat(registry.lookup(SLICE).isPresent()).as("the slice is unregistered").isFalse();
        assertThat(store.entries()).as("the store lists nothing").doesNotContainKey(SLICE);
        assertThat(loader.getResource(MARKER_RESOURCE)).as("the slice class loader is closed").isNull();
    }

    private static void assertFailedWith(Result<Unit> unloaded, Cause expected) {
        assertThat(unloaded.isFailure()).as("the unload reports the failure").isTrue();
        unloaded.onFailure(cause -> assertThat(cause.message()).isEqualTo(expected.message()));
    }

    private URL jar() throws IOException {
        var manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        manifest.getMainAttributes().putValue("Slice-Artifact", SLICE.asString());
        manifest.getMainAttributes().putValue("Slice-Class", SLICE_CLASS);
        var path = tempDir.resolve("stop-control.jar");

        try (var out = new JarOutputStream(Files.newOutputStream(path), manifest)) {
            out.putNextEntry(new JarEntry(MARKER_RESOURCE));
            out.write("".getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
            copyClass(out, "StopControlFactory");
            copyClass(out, "StopControlFactory$ControlledSlice");
        }
        return path.toUri().toURL();
    }

    /// The slice jar carries the factory and its slice, so the slice class loader defines the slice class itself.
    private static void copyClass(JarOutputStream out, String simpleName) throws IOException {
        var resource = "org/pragmatica/aether/slice/" + simpleName + ".class";

        try (var in = SliceStoreUnloadFailureTest.class.getClassLoader().getResourceAsStream(resource)) {
            out.putNextEntry(new JarEntry(resource));
            out.write(in.readAllBytes());
            out.closeEntry();
        }
    }

    private static ResourceProviderFacade noResources() {
        return new ResourceProviderFacade() {
            @Override
            public <T> Promise<T> provide(Class<T> resourceType, String configSection) {
                return Causes.cause("no resources in this test").promise();
            }

            @Override
            public <T> Promise<T> provide(Class<T> resourceType, String configSection, ProvisioningContext context) {
                return Causes.cause("no resources in this test").promise();
            }

            @Override
            public Promise<Unit> releaseAll(String sliceId) {
                return Promise.unitPromise();
            }
        };
    }

    /// A feed whose `releaseAll` fails with the scripted cause, or succeeds when none is scripted.
    private record ScriptedFeed(AtomicReference<Cause> outcome) implements ConfigChangeFeed {
        @Override
        public <T> Result<Watched.Subscription> subscribe(String owner, String section, Fn0<Result<T>> bind, Fn1<Promise<Unit>, T> callback) {
            return Result.success(Watched.Subscription.noop());
        }

        @Override
        public Unit publish(String key) {
            return Unit.unit();
        }

        @Override
        public Promise<Unit> releaseAll(String owner) {
            return Option.option(outcome.get()).fold(Promise::unitPromise, Cause::promise);
        }

        @Override
        public int subscriberCount(String owner) {
            return 0;
        }

        @Override
        public Promise<Unit> shutdown() {
            return Promise.unitPromise();
        }
    }
}
