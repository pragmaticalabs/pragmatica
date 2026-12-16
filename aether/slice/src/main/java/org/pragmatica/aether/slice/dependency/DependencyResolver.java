// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.dependency;

import java.util.List;

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.artifact.Version;
import org.pragmatica.aether.slice.ProvisioningContext;
import org.pragmatica.aether.slice.ResourceProviderFacade;
import org.pragmatica.aether.slice.SharedLibraryClassLoader;
import org.pragmatica.aether.slice.Slice;
import org.pragmatica.aether.slice.SliceInvokerFacade;
import org.pragmatica.aether.slice.ConfigChangeFeed;
import org.pragmatica.aether.slice.ConfigWatch;
import org.pragmatica.aether.slice.SliceLoadingContext;
import org.pragmatica.aether.slice.SliceLoadingFailure;
import org.pragmatica.aether.slice.SliceManifest;
import org.pragmatica.aether.slice.SliceManifest.SliceManifestInfo;
import org.pragmatica.aether.slice.repository.Location;
import org.pragmatica.aether.slice.repository.Repository;
import org.pragmatica.config.ConfigurationProvider;
import org.pragmatica.serialization.SliceCodec;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Functions.Fn2;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.utils.Causes;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.pragmatica.lang.utils.Causes.cause;


@SuppressWarnings({"JBCT-SEQ-01", "JBCT-LAM-01", "JBCT-LAM-02", "JBCT-NEST-01", "JBCT-UTIL-02", "JBCT-ZONE-02", "JBCT-ZONE-03"})
public interface DependencyResolver {
    Logger log = LoggerFactory.getLogger(DependencyResolver.class);

    record ResolvedSlice(Slice slice, SliceLoadingContext loadingContext) {}

    /// Variant that additionally scopes resource serialization to the deployed slice's codec.
    ///
    /// `nodeCodec` is the parent the slice's own codec is layered on. Supplying it arms the
    /// late-bound slice codec that every resource provisioned by this slice receives, so a slice
    /// can publish and consume its OWN record types (#526); omitting it keeps resources on the
    /// node-wide codec.
    ///
    /// `resourceOverlayBuilder` is applied to the same classloader, at the same moment, and yields
    /// the slice-scoped resource provider consulted ahead of the node one — the seam that makes a
    /// user-defined resource TYPE reachable at all (#773). This module never builds that overlay; it
    /// is handed one, exactly as it is handed `compositeBuilder`, which is what keeps the resource
    /// SPI out of this module's dependencies.
    ///
    /// It is REQUIRED, deliberately. An overload that let it default to absent would hand a caller
    /// the #773 defect for writing less code, which is the same silence the ticket is about moved
    /// one level out. A caller that wants no overlay says so with
    /// [SliceLoadingContext#noResourceOverlay].
    ///
    /// Loads exactly the artifact asked for (#3926): its factory runs and it alone is registered. Its
    /// `[slices]` dependencies are not instantiated or registered here — only their jars are put on
    /// its class loader, for their API types; each dependency is loaded when its own load is requested.
    ///
    /// `compositeBuilder` takes the ARTIFACT as well as the classloader because the slice's
    /// [SliceLoadingContext], built by [#loadingContextFor], closes over its own artifact (#889 review
    /// S2): the composite serves that slice's config, its refusals name that slice, and its deferred
    /// codec is bound exactly once, by that slice.
    static Promise<ResolvedSlice> resolveWithContext(Artifact artifact,
                                                     Repository repository,
                                                     SliceRegistry registry,
                                                     SharedLibraryClassLoader sharedLibraryLoader,
                                                     SliceInvokerFacade invokerFacade,
                                                     ResourceProviderFacade resourceFacade,
                                                     Option<Fn2<Option<ConfigurationProvider>, Artifact, ClassLoader>> compositeBuilder,
                                                     Option<SliceCodec> nodeCodec,
                                                     Fn1<Option<ResourceProviderFacade>, ClassLoader> resourceOverlayBuilder) {
        return resolveWithContext(artifact,
                                  repository,
                                  registry,
                                  sharedLibraryLoader,
                                  invokerFacade,
                                  resourceFacade,
                                  compositeBuilder,
                                  nodeCodec,
                                  resourceOverlayBuilder,
                                  Option.none());
    }

    /// `configFeed`, when present, is handed to the slice's loading context together with its artifact, so
    /// `Watched`/`Live` declared by the slice subscribe under its own artifact (#774).
    static Promise<ResolvedSlice> resolveWithContext(Artifact artifact,
                                                     Repository repository,
                                                     SliceRegistry registry,
                                                     SharedLibraryClassLoader sharedLibraryLoader,
                                                     SliceInvokerFacade invokerFacade,
                                                     ResourceProviderFacade resourceFacade,
                                                     Option<Fn2<Option<ConfigurationProvider>, Artifact, ClassLoader>> compositeBuilder,
                                                     Option<SliceCodec> nodeCodec,
                                                     Fn1<Option<ResourceProviderFacade>, ClassLoader> resourceOverlayBuilder,
                                                     Option<ConfigChangeFeed> configFeed) {
        var loadingContext = loadingContextFor(artifact,
                                               invokerFacade,
                                               resourceFacade,
                                               compositeBuilder,
                                               nodeCodec,
                                               resourceOverlayBuilder,
                                               configFeed);

        return registry.lookup(artifact)
                       .map(slice -> resolvedSlice(artifact, slice, loadingContext))
                       .or(() -> resolveWithSharedLoaderAndContext(artifact,
                                                                   repository,
                                                                   registry,
                                                                   sharedLibraryLoader,
                                                                   loadingContext));
    }

    /// One loading context per loaded slice. The composite builder is closed over THIS artifact, so the
    /// context's `config()` serves `this-slice.toml ⊕ node` and names this slice when it refuses.
    private static SliceLoadingContext loadingContextFor(Artifact artifact,
                                                         SliceInvokerFacade invokerFacade,
                                                         ResourceProviderFacade resourceFacade,
                                                         Option<Fn2<Option<ConfigurationProvider>, Artifact, ClassLoader>> compositeBuilder,
                                                         Option<SliceCodec> nodeCodec,
                                                         Fn1<Option<ResourceProviderFacade>, ClassLoader> resourceOverlayBuilder,
                                                         Option<ConfigChangeFeed> configFeed) {
        var loadingContext = SliceLoadingContext.sliceLoadingContext(invokerFacade,
                                                                     resourceFacade,
                                                                     artifact.asString(),
                                                                     nodeCodec,
                                                                     configFeed.map(feed -> ConfigWatch.configWatch(feed,
                                                                                                                    artifact.asString())));

        compositeBuilder.onPresent(builder -> loadingContext.setCompositeBuilder(classLoader -> builder.apply(artifact,
                                                                                                              classLoader)));
        loadingContext.setResourceOverlayBuilder(resourceOverlayBuilder);

        return loadingContext;
    }

    /// Pair a freshly created slice with its loading context, binding the slice's codec on the way
    /// through. This is the earliest point the codec CAN be bound — `Slice.codec(parent)` needs the
    /// instance — and it is still well before `start()` and before the slice is invocable, so every
    /// resource that captured the late-bound codec during construction is ready by first use (#526).
    ///
    /// `Slice.codec(parent)` is slice code, and production code never lets a throw out: a slice whose `codec(parent)`
    /// throws is a FAILED load with a typed cause. This also matters for the already-registered branch, which runs
    /// inside the caller's `computeIfAbsent` and used to throw straight out of it, past any Promise.
    private static Promise<ResolvedSlice> resolvedSlice(Artifact artifact,
                                                        Slice slice,
                                                        SliceLoadingContext loadingContext) {
        return Promise.lift(t -> new SliceLoadingFailure.Fatal.CodecBindFailed(artifact.asString(),
                                                                               Causes.fromThrowable(t)),
                            () -> boundSlice(slice, loadingContext));
    }

    private static ResolvedSlice boundSlice(Slice slice, SliceLoadingContext loadingContext) {
        loadingContext.bindSliceCodec(slice);

        return new ResolvedSlice(slice, loadingContext);
    }

    static Promise<ResolvedSlice> resolveWithContext(Artifact artifact,
                                                     Repository repository,
                                                     SliceRegistry registry,
                                                     SharedLibraryClassLoader sharedLibraryLoader,
                                                     SliceInvokerFacade invokerFacade) {
        return resolveWithContext(artifact,
                                  repository,
                                  registry,
                                  sharedLibraryLoader,
                                  invokerFacade,
                                  noOpResourceProvider(),
                                  Option.none(),
                                  Option.none(),
                                  SliceLoadingContext.noResourceOverlay());
    }

    private static ResourceProviderFacade noOpResourceProvider() {
        return new ResourceProviderFacade() {
            private static final Cause NOT_CONFIGURED = cause("Resource provisioning not configured. "
                                                             + "Use resolveWithContext(artifact, repo, registry, loader, invoker, resourceFacade) "
                                                             + "to enable resource provisioning.");

            @Override
            public <T> Promise<T> provide(Class<T> resourceType, String configSection) {
                return NOT_CONFIGURED.promise();
            }

            @Override
            public <T> Promise<T> provide(Class<T> resourceType, String configSection, ProvisioningContext context) {
                return NOT_CONFIGURED.promise();
            }

            /// Deliberate no-op, not an inherited one (#892): this provider refuses every
            /// provisioning, so there is provably nothing for a release to close.
            @Override
            public Promise<Unit> releaseAll(String sliceId) {
                return Promise.unitPromise();
            }
        };
    }

    private static Promise<ResolvedSlice> resolveWithSharedLoaderAndContext(Artifact artifact,
                                                                            Repository repository,
                                                                            SliceRegistry registry,
                                                                            SharedLibraryClassLoader sharedLibraryLoader,
                                                                            SliceLoadingContext loadingContext) {
        log.info("Resolving artifact {} with shared loader and context", artifact.asString());

        return repository.locate(artifact)
                         .onSuccess(location -> log.info("Located artifact {} at {}",
                                                         artifact.asString(),
                                                         location.url()))
                         .flatMap(location -> loadFromLocationWithSharedAndContext(artifact,
                                                                                   location,
                                                                                   repository,
                                                                                   registry,
                                                                                   sharedLibraryLoader,
                                                                                   loadingContext))
                         .onSuccess(_ -> log.info("Resolved artifact {} with context",
                                                  artifact.asString()))
                         .onFailure(cause -> log.error("Failed to resolve artifact {}: {}",
                                                       artifact.asString(),
                                                       cause.message()));
    }

    private static Promise<ResolvedSlice> loadFromLocationWithSharedAndContext(Artifact artifact,
                                                                               Location location,
                                                                               Repository repository,
                                                                               SliceRegistry registry,
                                                                               SharedLibraryClassLoader sharedLibraryLoader,
                                                                               SliceLoadingContext loadingContext) {
        return SliceManifest.read(location.url())
                            .flatMap(manifest -> SliceManifest.checkEnvelopeCompatibility(manifest.envelopeVersion()).map(_ -> manifest))
                            .onFailure(cause -> log.error("Invalid slice JAR {}: {}",
                                                          artifact,
                                                          cause.message()))
                            .async()
                            .flatMap(manifest -> validateAndLoadWithSharedAndContext(artifact,
                                                                                     location,
                                                                                     manifest,
                                                                                     repository,
                                                                                     registry,
                                                                                     sharedLibraryLoader,
                                                                                     loadingContext));
    }

    private static Promise<ResolvedSlice> validateAndLoadWithSharedAndContext(Artifact artifact,
                                                                              Location location,
                                                                              SliceManifestInfo manifest,
                                                                              Repository repository,
                                                                              SliceRegistry registry,
                                                                              SharedLibraryClassLoader sharedLibraryLoader,
                                                                              SliceLoadingContext loadingContext) {
        if (!manifest.artifact().equals(artifact)) {
            log.error("Artifact mismatch: requested {} but JAR declares {}", artifact, manifest.artifact());

            return artifactMismatch(artifact, manifest.artifact()).promise();
        }

        return DependencyFile.loadFromJar(manifest.sliceClassName(),
                                          location.url(),
                                          sharedLibraryLoader)
                             .async()
                             .flatMap(depFile -> processSharedAndLoadSliceWithContext(manifest,
                                                                                      location,
                                                                                      depFile,
                                                                                      repository,
                                                                                      registry,
                                                                                      sharedLibraryLoader,
                                                                                      loadingContext));
    }

    private static Promise<ResolvedSlice> processSharedAndLoadSliceWithContext(SliceManifestInfo manifest,
                                                                               Location location,
                                                                               DependencyFile depFile,
                                                                               Repository repository,
                                                                               SliceRegistry registry,
                                                                               SharedLibraryClassLoader sharedLibraryLoader,
                                                                               SliceLoadingContext loadingContext) {
        var requester = manifest.artifact().asString();

        return SharedDependencyLoader.processSharedDependencies(depFile.shared(),
                                                                sharedLibraryLoader,
                                                                repository,
                                                                location.url(),
                                                                requester)
                                     .flatMap(sharedResult -> SharedDependencyLoader.processInfraDependencies(depFile.infra(),
                                                                                                              sharedLibraryLoader,
                                                                                                              repository,
                                                                                                              requester)
                                                                                    .map(_ -> sharedResult))
                                     .flatMap(sharedResult -> addSliceDependencyJarsToClassLoader(depFile.slices(),
                                                                                                  sharedResult,
                                                                                                  repository))
                                     .flatMap(sharedResult -> loadSliceClassAndCreate(manifest,
                                                                                      sharedResult,
                                                                                      registry,
                                                                                      loadingContext));
    }

    private static Promise<ResolvedSlice> loadSliceClassAndCreate(SliceManifestInfo manifest,
                                                                  SharedDependencyLoader.SharedDependencyResult sharedResult,
                                                                  SliceRegistry registry,
                                                                  SliceLoadingContext loadingContext) {
        return loadClass(manifest.sliceClassName(), sharedResult.sliceClassLoader()).flatMap(sliceClass -> materializeThenCreate(manifest.artifact(),
                                                                                                                                 sliceClass,
                                                                                                                                 sharedResult.sliceClassLoader(),
                                                                                                                                 registry,
                                                                                                                                 loadingContext));
    }

    /// Materializes the slice's intrinsic config composite synchronously (happens-before the
    /// factory invoke reached via [#createAndRegisterSlice]) so the factory resolves
    /// `@ResourceQualifier` config against the slice-composite, not the global node-composite. This
    /// must NOT be an async `onSuccess` side-channel: that races the synchronous `flatMap`
    /// continuation and intermittently leaves the composite unset at invoke time.
    @Contract
    private static Promise<ResolvedSlice> materializeThenCreate(Artifact artifact,
                                                                Class<?> sliceClass,
                                                                ClassLoader classLoader,
                                                                SliceRegistry registry,
                                                                SliceLoadingContext loadingContext) {
        loadingContext.materializeComposite(classLoader);

        return createAndRegisterSlice(artifact, sliceClass, registry, loadingContext);
    }

    /// Runs exactly this artifact's factory and registers exactly this artifact (#3926). `[slices]`
    /// dependencies are not instantiated here: their jars are already on the slice's class loader
    /// (for the API types), and each is loaded on its own when its own load is requested.
    private static Promise<ResolvedSlice> createAndRegisterSlice(Artifact artifact,
                                                                 Class<?> sliceClass,
                                                                 SliceRegistry registry,
                                                                 SliceLoadingContext loadingContext) {
        log.info("Creating and registering slice {} with context", artifact.asString());

        return SliceFactory.createSlice(sliceClass, loadingContext)
                           .onFailure(_ -> loadingContext.releaseConfigWatches())
                           .flatMap(slice -> registerSlice(artifact, slice, registry))
                           .flatMap(slice -> resolvedSlice(artifact, slice, loadingContext));
    }

    private static Promise<SharedDependencyLoader.SharedDependencyResult> addSliceDependencyJarsToClassLoader(List<ArtifactDependency> sliceDeps,
                                                                                                              SharedDependencyLoader.SharedDependencyResult sharedResult,
                                                                                                              Repository repository) {
        if (sliceDeps.isEmpty()) {
            return Promise.success(sharedResult);
        }

        log.debug("Adding {} slice dependency JARs to classloader before loading slice class", sliceDeps.size());

        return addSliceDependencyJarsSequentially(sliceDeps, sharedResult, repository);
    }

    private static Promise<SharedDependencyLoader.SharedDependencyResult> addSliceDependencyJarsSequentially(List<ArtifactDependency> sliceDeps,
                                                                                                             SharedDependencyLoader.SharedDependencyResult sharedResult,
                                                                                                             Repository repository) {
        if (sliceDeps.isEmpty()) {
            return Promise.success(sharedResult);
        }

        var dep = sliceDeps.getFirst();
        var remaining = sliceDeps.subList(1, sliceDeps.size());

        return locateAndAddSliceDependencyJar(dep, sharedResult, repository).flatMap(_ -> addSliceDependencyJarsSequentially(remaining,
                                                                                                                             sharedResult,
                                                                                                                             repository));
    }

    private static Promise<SharedDependencyLoader.SharedDependencyResult> locateAndAddSliceDependencyJar(ArtifactDependency dependency,
                                                                                                         SharedDependencyLoader.SharedDependencyResult sharedResult,
                                                                                                         Repository repository) {
        return toArtifact(dependency).async()
                         .flatMap(repository::locate)
                         .map(location -> {
                                  sharedResult.sliceClassLoader()
                                              .addSliceDependencyUrl(location.url());
                                  log.debug("Added slice dependency JAR {} to classloader",
                                            dependency.asString());

                                  return sharedResult;
                              });
    }

    private static Result<Artifact> toArtifact(ArtifactDependency dependency) {
        var versionStr = extractVersion(dependency.versionPattern()).withQualifier();

        return Artifact.artifact(dependency.groupId() + ":" + dependency.artifactId() + ":" + versionStr);
    }

    private static Version extractVersion(VersionPattern pattern) {
        return switch (pattern) {
            case VersionPattern.Exact(Version version) -> version;
            case VersionPattern.Range(Version from, _, _, _) -> from;
            case VersionPattern.Comparison(_, Version version) -> version;
            case VersionPattern.Tilde(Version version) -> version;
            case VersionPattern.Caret(Version version) -> version;
            case VersionPattern.unused _ -> Version.version("0.0.0").unwrap();
        };
    }

    private static Promise<Slice> registerSlice(Artifact artifact, Slice slice, SliceRegistry registry) {
        return registry.register(artifact, slice)
                       .map(_ -> slice)
                       .recover(_ -> registry.lookup(artifact)
                                             .or(slice))
                       .async();
    }

    private static Promise<Class<?>> loadClass(String className, ClassLoader classLoader) {
        return Promise.lift(t -> new SliceLoadingFailure.Fatal.ClassLoadFailed(className, Causes.fromThrowable(t)),
                            () -> classLoader.loadClass(className));
    }

    private static Cause artifactMismatch(Artifact requested, Artifact declared) {
        return new SliceLoadingFailure.Fatal.ArtifactMismatch(requested.asString(), declared.asString());
    }
}
