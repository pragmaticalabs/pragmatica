// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice;

import java.io.IOException;
import java.net.JarURLConnection;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.slice.dependency.DependencyResolver;
import org.pragmatica.aether.slice.dependency.SliceRegistry;
import org.pragmatica.aether.slice.repository.Location;
import org.pragmatica.aether.slice.repository.CompositeRepository;
import org.pragmatica.aether.slice.repository.Repository;
import org.pragmatica.serialization.SliceCodec;
import org.pragmatica.config.ConfigurationProvider;
import org.pragmatica.config.IntrinsicConfigProvider;
import org.pragmatica.config.LayeredConfigProvider;
import org.pragmatica.config.NamedConfigProvider;
import org.pragmatica.config.RuntimeSecretKeys;
import org.pragmatica.config.toml.PrintedKey;
import org.pragmatica.config.toml.TomlDocument;
import org.pragmatica.config.toml.TomlParser;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Causes;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.pragmatica.lang.Option.option;
import static org.pragmatica.lang.utils.Causes.cause;


@SuppressWarnings({"JBCT-SEQ-01", "JBCT-LAM-01", "JBCT-LAM-02", "JBCT-NEST-01", "JBCT-UTIL-02"})
public interface SliceStore {
    /// Store with resource provisioning disabled entirely — no node provider, and therefore no
    /// slice-scoped overlay either.
    ///
    /// Named for what it omits, deliberately. `SliceStore` is a public interface, so its statics are
    /// public and a caller in another module can reach this; if it were just another `sliceStore`
    /// arm, opting out of resource provisioning would be what you get for writing fewer arguments,
    /// and #773 is exactly the class of defect that hides in that silence. The name makes the
    /// omission legible at the call site and greppable across the tree.
    static SliceStore sliceStoreWithoutResourceProvisioning(SliceRegistry registry,
                                                            List<Repository> repositories,
                                                            SharedLibraryClassLoader sharedLibraryLoader,
                                                            SliceInvokerFacade invokerFacade,
                                                            SliceActionConfig config) {
        return sliceStore(registry,
                          repositories,
                          sharedLibraryLoader,
                          invokerFacade,
                          noOpResourceProvider(),
                          config,
                          Option.empty(),
                          Option.empty(),
                          Option.empty(),
                          SliceLoadingContext.noResourceOverlay());
    }

    /// @param nodeComposite          Layered node-level config (KV-overlay on top, node.toml
    ///                               beneath); `Option.none()` disables per-slice config.
    /// @param nodeCodec              Parent codec each slice's own codec is layered on, so a slice's
    ///                               resources serialize the application's own record types (#526).
    /// @param secretResolver         Resolves `${secrets:path}` in the slice-intrinsic
    ///                               `resources.toml` layer (#269), all-or-nothing per key set.
    /// @param resourceOverlayBuilder Given the slice's classloader, yields the provider that answers
    ///                               for `ResourceFactory` implementations shipped INSIDE the slice
    ///                               jar, delegating everything else to the node provider (#773).
    ///                               This module cannot build one — the resource SPI is not on its
    ///                               classpath — so it is injected here and passed through, exactly
    ///                               like the slice-composite builder.
    ///
    ///                               REQUIRED, and deliberately not an `Option`: a user-defined
    ///                               resource type being unreachable is invisible at runtime — the
    ///                               slice deploys and then fails at load — so the guarantee that
    ///                               somebody supplied this is worth a compile error. Pass
    ///                               [SliceLoadingContext#noResourceOverlay] to opt out in writing.
    static SliceStore sliceStore(SliceRegistry registry,
                                 List<Repository> repositories,
                                 SharedLibraryClassLoader sharedLibraryLoader,
                                 SliceInvokerFacade invokerFacade,
                                 ResourceProviderFacade resourceFacade,
                                 SliceActionConfig config,
                                 Option<ConfigurationProvider> nodeComposite,
                                 Option<SliceCodec> nodeCodec,
                                 Option<Fn1<Promise<String>, String>> secretResolver,
                                 Fn1<Option<ResourceProviderFacade>, ClassLoader> resourceOverlayBuilder) {
        return sliceStore(registry,
                          repositories,
                          sharedLibraryLoader,
                          invokerFacade,
                          resourceFacade,
                          config,
                          nodeComposite,
                          nodeCodec,
                          secretResolver,
                          resourceOverlayBuilder,
                          Option.none());
    }

    /// @param configFeed the node's config change feed: slices that declare `Watched`/`Live` subscribe to it at
    ///                   load and are released from it when the slice is unloaded (#774). Absent on stores that
    ///                   deliver no configuration changes (tests, non-Aether runtimes): a `Watched` then binds
    ///                   once and never changes.
    static SliceStore sliceStore(SliceRegistry registry,
                                 List<Repository> repositories,
                                 SharedLibraryClassLoader sharedLibraryLoader,
                                 SliceInvokerFacade invokerFacade,
                                 ResourceProviderFacade resourceFacade,
                                 SliceActionConfig config,
                                 Option<ConfigurationProvider> nodeComposite,
                                 Option<SliceCodec> nodeCodec,
                                 Option<Fn1<Promise<String>, String>> secretResolver,
                                 Fn1<Option<ResourceProviderFacade>, ClassLoader> resourceOverlayBuilder,
                                 Option<ConfigChangeFeed> configFeed) {
        return new sliceStore(registry,
                              repositories,
                              sharedLibraryLoader,
                              invokerFacade,
                              resourceFacade,
                              config,
                              nodeComposite,
                              nodeCodec,
                              secretResolver,
                              resourceOverlayBuilder,
                              configFeed,
                              new ConcurrentHashMap<>());
    }

    private static ResourceProviderFacade noOpResourceProvider() {
        return new ResourceProviderFacade() {
            private static final Cause NOT_CONFIGURED = cause("Resource provisioning not configured. "
                                                             + "Use AetherNodeConfig.withConfigProvider() to enable resource provisioning.");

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

    /// The slice-intrinsic config layer a slice's `META-INF/resources.toml` text contributes, parsed and
    /// flattened exactly as the loader does it at slice load, with `${secrets:...}` placeholders left
    /// unresolved — resolving them is the loader's own later, per-node step (#269).
    ///
    /// - No file: an empty layer, so the slice composite answers from the node composite alone.
    /// - A file that does not parse: `Option.none()`. The loader then attaches NO slice composite, and
    ///   resource provisioning falls back to the node-wide `ConfigService` — the node composite alone.
    ///
    /// Public, with [#layerSliceComposite] and [#readSliceResourcesToml], so the deploy-time
    /// config-section pre-flight evaluates a slice's sections over the layering this loader applies
    /// rather than over a copy of it (#1067).
    static Option<ConfigurationProvider> sliceIntrinsicLayer(Artifact artifact, Option<String> resourcesToml) {
        return resourcesToml.fold(() -> Option.some(IntrinsicConfigProvider.intrinsicConfigProvider(artifact.asString(),
                                                                                                    Map.of())),
                                  content -> sliceStore.parseToFlatMap(artifact, content)
                                                       .map(values -> IntrinsicConfigProvider.intrinsicConfigProvider(artifact.asString(),
                                                                                                                      values)));
    }

    /// The slice composite's layering. Override precedence: the node-composite (operator KV-overlay ⊕
    /// node.toml) WINS over the slice's intrinsic resources.toml. The slice ships LOCAL defaults that each
    /// deployment overrides with environment-specific values (see the resources.toml header and
    /// `sliceStore.logShadowedKeys` — "intrinsic shadowed by operator override"). Since
    /// LayeredConfigProvider is first-wins (index 0 = top priority), the composite must come FIRST;
    /// slice.toml is the fallback only for keys the deployment does not override. (Identical
    /// local/deployment values — e.g. docker's node aether.toml matching the slice — make the order moot,
    /// which is why this was latent until a divergent cloud deployment exercised it.) Presence is
    /// order-independent: a section is in the composite iff it is in either layer.
    ///
    /// The node composite enters the slice-visible provider only through [RuntimeSecretKeys#AETHER]: the secrets the
    /// runtime itself reads (jwt, cluster and API keys, cloud credentials, key material) are absent from it, the slice's
    /// own layer and the operator's app settings are not touched (#3800, ruling C-3800-2).
    static ConfigurationProvider layerSliceComposite(ConfigurationProvider intrinsic,
                                                     ConfigurationProvider nodeComposite) {
        var labelledIntrinsic = NamedConfigProvider.namedConfigProvider("slice.toml", intrinsic);

        return LayeredConfigProvider.layered(List.of(RuntimeSecretKeys.AETHER.hiddenFrom(nodeComposite),
                                                     labelledIntrinsic));
    }

    /// The text of `META-INF/resources.toml` shipped in the slice jar at `sliceJarUrl` — and in that jar
    /// ALONE: a classloader over the one url with the platform loader as parent, closed once the entry
    /// is read. The loader reads a slice's intrinsic layer through this at load, and the deploy-time
    /// pre-flight through the same function, so the two cannot disagree on which file is the slice's
    /// (#1067). The slice classloader is composed over the own jar, conflicting shared jars and every
    /// `[slices]` dependency jar, and a lookup THROUGH it answers from the first jar that ships the entry
    /// — which made a dependency's file this slice's layer whenever the own jar had none. A jar that
    /// cannot be opened or an entry that cannot be read reads as absent — an empty layer, never a dropped
    /// composite.
    static Option<String> readSliceResourcesToml(URL sliceJarUrl) {
        return sliceStore.readSliceResourcesTomlFromJar(sliceJarUrl);
    }

    /// The same read as [#readSliceResourcesToml(URL)], but a failure to read the entry is reported, not
    /// logged and dropped: `success(none)` is a zip that ships no `resources.toml`, `failure` is a file
    /// that is not a readable zip, or a jar whose entry exists but cannot be read. The deploy-time publish refuses on the failure; the loader keeps the
    /// lenient form, so a publish can only refuse more than the loader admits, never less.
    static Result<Option<String>> readSliceResourcesTomlChecked(URL sliceJarUrl) {
        return sliceStore.readSliceResourcesTomlCheckedFromJar(sliceJarUrl);
    }

    interface LoadedSlice {
        Artifact artifact();
        Slice slice();
    }

    List<LoadedSlice> loaded();
    Promise<LoadedSlice> loadSlice(Artifact artifact);
    Promise<LoadedSlice> activateSlice(Artifact artifact);
    Promise<LoadedSlice> deactivateSlice(Artifact artifact);

    Promise<Unit> unloadSlice(Artifact artifact);

    /// Return the slice-composite (`slice.toml ⊕ nodeComposite`) for a loaded slice.
    ///
    /// Returns `Option.none()` when:
    /// - The slice is not loaded
    /// - The slice's load Promise is unresolved or failed
    /// - The store was constructed without a `nodeComposite` (per-slice config disabled)
    ///
    /// Callers (e.g. `NodeDeploymentState`) should consult this during activation to
    /// resolve per-slice configuration (topics, schedules, streams, @ConfigUpdate
    /// sections) without falling back to the global `ConfigService.instance()` singleton.
    Option<ConfigurationProvider> sliceComposite(Artifact artifact);

    enum EntryState {
        LOADED,
        ACTIVE
    }

    record LoadedSliceEntry(Artifact artifact,
                            Slice sliceInstance,
                            SliceClassLoader classLoader,
                            SliceLoadingContext loadingContext,
                            Option<ConfigurationProvider> sliceConfig,
                            EntryState state) implements LoadedSlice {
        @Override
        public Slice slice() {
            return sliceInstance;
        }

        LoadedSliceEntry withState(EntryState newState) {
            return new LoadedSliceEntry(artifact, sliceInstance, classLoader, loadingContext, sliceConfig, newState);
        }

        LoadedSlice asLoadedSlice() {
            return this;
        }
    }

    record sliceStore(SliceRegistry registry,
                      List<Repository> repositories,
                      SharedLibraryClassLoader sharedLibraryLoader,
                      SliceInvokerFacade invokerFacade,
                      ResourceProviderFacade resourceFacade,
                      SliceActionConfig config,
                      Option<ConfigurationProvider> nodeComposite,
                      Option<SliceCodec> nodeCodec,
                      Option<Fn1<Promise<String>, String>> secretResolver,
                      Fn1<Option<ResourceProviderFacade>, ClassLoader> resourceOverlayBuilder,
                      Option<ConfigChangeFeed> configFeed,
                      ConcurrentHashMap<Artifact, Promise<LoadedSliceEntry>> entries) implements SliceStore {
        private static final Logger log = LoggerFactory.getLogger(sliceStore.class);
        private static final String SLICE_RESOURCES_TOML = "META-INF/resources.toml";

        private static final Fn1<Cause, String> RESOURCES_TOML_UNREADABLE = Causes.forOneValue("Could not read META-INF/resources.toml from the slice jar: %s");

        private static final Fn1<Cause, String> SLICE_JAR_NOT_A_ZIP = Causes.forOneValue("Slice jar cannot be opened as a zip archive: %s");

        @Override
        public Promise<LoadedSlice> loadSlice(Artifact artifact) {
            // Failed-load eviction is attached HERE, after computeIfAbsent returns — attaching it
            // inside the mapping function would fire synchronously-failed callbacks reentrantly
            // on the same key (the reason the old code needed a CompletableFuture.runAsync hop).
            var loading = entries.computeIfAbsent(artifact, this::startLoading);

            return loading.fold(result -> evictIfFailed(artifact, loading, result))
                          .map(entry -> (LoadedSlice) entry);
        }

        /// #2571: the eviction is a DEPENDENT step, so a caller sees the failure only after the failed entry has left
        /// the map. As an independent `onFailure` action it ran asynchronously, and the caller's own continuation
        /// could run first: a retry right after the failure found the failed promise still cached.
        /// It removes only the failed load it belongs to: every waiter of a shared load evicts, and by then an earlier
        /// waiter's retry may already have put a NEW load under the same key.
        private Promise<LoadedSliceEntry> evictIfFailed(Artifact artifact,
                                                        Promise<LoadedSliceEntry> loading,
                                                        Result<LoadedSliceEntry> result) {
            result.onFailure(_ -> entries.remove(artifact, loading));

            return result.async();
        }

        private Promise<LoadedSliceEntry> startLoading(Artifact artifact) {
            log.debug("Loading slice {}", artifact);
            var alreadyRegistered = registry.lookup(artifact).isPresent();
            var ownProvider = new AtomicReference<Option<ResourceProviderFacade>>(Option.none());

            return loadFromLocation(artifact, loader -> rememberOwnProvider(ownProvider, loader)).onFailure(_ -> unwindFailedLoad(artifact,
                                                                                                                                  alreadyRegistered,
                                                                                                                                  ownProvider.get()));
        }

        /// The provider of the slice's own resource types is built during the load and is otherwise reachable only from
        /// the loading context, which a failed load never hands back. `ownProvider` belongs to ONE load.
        private Option<ResourceProviderFacade> rememberOwnProvider(AtomicReference<Option<ResourceProviderFacade>> ownProvider,
                                                                   ClassLoader sliceClassLoader) {
            var built = resourceOverlayBuilder.apply(sliceClassLoader);

            ownProvider.set(built);

            return built;
        }

        /// A load can fail AFTER the slice was created, subscribed and registered (its codec cannot be bound, say): no
        /// entry is ever created, so no unload will ever come for it. Take back what THIS load did - unregister the
        /// slice, release its subscriptions and release the resources it provisioned, together; releasing a slice that
        /// stays registered is wrong, and so is unregistering one it did not register (an unload of the same artifact still
        /// in flight owns that instance).
        ///
        /// #2975: the resources are released through the same facade call a slice's generated `stop()` makes, under the
        /// slice's scope (`artifact.asString()`). Without it every failed load leaked what it had provisioned before the
        /// failure (pools, connectors, subscribers), and with node-shared pools (#2973) such a leak would pin a shared
        /// pool for the life of the node.
        ///
        /// `ownProvider` is the slice's own provider, when it has one. It delegates to the node's, so its `releaseAll`
        /// releases both sides and is called INSTEAD of the node's: a second release of the same scope could take what a
        /// retried load has provisioned in the meantime.
        Promise<Unit> unwindFailedLoad(Artifact artifact,
                                       boolean alreadyRegistered,
                                       Option<ResourceProviderFacade> ownProvider) {
            if (alreadyRegistered) {
                return Promise.unitPromise();
            }

            return Promise.success(unregisterQuietly(artifact))
                          .flatMap(_ -> releaseConfigWatches(artifact))
                          .flatMap(_ -> ownProvider.or(resourceFacade)
                                                   .releaseAll(artifact.asString()));
        }

        /// A failure that happened before registration leaves nothing to unregister; the release must happen regardless.
        private Unit unregisterQuietly(Artifact artifact) {
            registry.unregister(artifact)
                    .onFailure(cause -> log.debug("Nothing to unregister for {}: {}",
                                                  artifact,
                                                  cause.message()));

            return Unit.unit();
        }

        private Promise<LoadedSliceEntry> loadFromLocation(Artifact artifact,
                                                           Fn1<Option<ResourceProviderFacade>, ClassLoader> ownProviderBuilder) {
            return DependencyResolver.resolveWithContext(artifact,
                                                         compositeRepository(),
                                                         registry,
                                                         sharedLibraryLoader,
                                                         invokerFacade,
                                                         resourceFacade,
                                                         Option.some(this::buildSliceCompositeFromClassLoader),
                                                         nodeCodec,
                                                         ownProviderBuilder,
                                                         configFeed)
                                     .map(resolved -> {
                                              var sliceClassLoader = resolved.slice()
                                                                             .getClass()
                                                                             .getClassLoader();

                                              if (sliceClassLoader instanceof SliceClassLoader scl) {
                                                  return createEntry(artifact,
                                                                     resolved.slice(),
                                                                     scl,
                                                                     resolved.loadingContext());
                                              }

                                              log.warn("Slice {} loaded with unexpected classloader type: {}. Resource access may be limited.",
                                                       artifact,
                                                       sliceClassLoader.getClass().getName());

                                              return createEntry(artifact,
                                                                 resolved.slice(),
                                                                 new SliceClassLoader(new URL[0], sharedLibraryLoader),
                                                                 resolved.loadingContext());
                                          })
                                     .onFailure(cause -> log.error("Failed to load slice {}: {}",
                                                                   artifact,
                                                                   cause.message()));
        }

        /// Build the slice-composite (`slice.toml ⊕ nodeComposite`) from the slice classloader.
        ///
        /// Reads `META-INF/resources.toml` via the slice classloader, parses it into a flat
        /// key/value map, wraps it in an `IntrinsicConfigProvider`, and layers it over the
        /// node-composite. Returns `Option.none()` when the store was constructed without a
        /// node-composite (per-slice config disabled).
        ///
        /// Emits one INFO log per intrinsic key whose value is shadowed by an existing KV
        /// override at slice-load time (operator override preceded slice deploy) — see
        /// [#logShadowedKeys].
        ///
        /// Package-private (not private) so SliceStoreTest can pin the absence branches directly:
        /// a malformed `resources.toml` drops the WHOLE composite, node keys included, and the
        /// refusal a slice then receives from `ctx.config()` has to be true for that branch too
        /// (#889 review S1).
        Option<ConfigurationProvider> buildSliceCompositeFromClassLoader(Artifact artifact, ClassLoader classLoader) {
            return nodeComposite.flatMap(composite -> loadSliceIntrinsicProviderFromClassLoader(artifact, classLoader).map(intrinsic -> assembleSliceComposite(artifact,
                                                                                                                                                               intrinsic,
                                                                                                                                                               composite)));
        }

        // Package-private (not private) so SliceStoreTest can pin the override precedence
        // directly — this ordering is load-bearing and was previously inverted. The ordering itself
        // lives in SliceStore.layerSliceComposite, which the deploy-time pre-flight shares (#1067).
        static ConfigurationProvider assembleSliceComposite(Artifact artifact,
                                                            ConfigurationProvider intrinsic,
                                                            ConfigurationProvider composite) {
            logShadowedKeys(artifact, intrinsic, composite);

            return SliceStore.layerSliceComposite(intrinsic, composite);
        }

        /// Emit one INFO log entry per intrinsic key whose value is shadowed by an existing
        /// operator override in the node-composite (typically the KV-overlay layer). Triggered
        /// at slice-load time only; subsequent reads are silent.
        ///
        /// Key names only, never values (R5): post-#269 the intrinsic layer can carry a RESOLVED
        /// secret where before it only ever carried a literal placeholder — a value logged here
        /// would leak it. [#shadowedKeys] does the comparison and hands back key names only, so a
        /// value can never reach this call structurally, not merely by care.
        private static void logShadowedKeys(Artifact artifact,
                                            ConfigurationProvider intrinsic,
                                            ConfigurationProvider composite) {
            for (var key : shadowedKeys(intrinsic, composite)) {
                log.info("slice {} intrinsic key {} shadowed by operator override",
                         artifact.asString(),
                         PrintedKey.printedKey(key));
            }
        }

        /// The shadowed-key comparison, split out from [#logShadowedKeys] so the redaction (key
        /// names only, never the intrinsic/override values) is pinned directly by SliceStoreTest —
        /// this codebase's log backend (log4j2) doesn't support capturing appender output in unit
        /// tests, so the testable surface is this return value, not the log line itself.
        static List<String> shadowedKeys(ConfigurationProvider intrinsic, ConfigurationProvider composite) {
            var shadowed = new ArrayList<String>();

            for (var key : intrinsic.keys()) {
                var intrinsicValue = intrinsic.getString(key);
                var overrideValue = composite.getString(key);

                if (intrinsicValue.isPresent() && overrideValue.isPresent() && !intrinsicValue.unwrap()
                                                                                              .equals(overrideValue.unwrap())) {
                    shadowed.add(key);
                }
            }

            return shadowed;
        }

        private Option<ConfigurationProvider> loadSliceIntrinsicProviderFromClassLoader(Artifact artifact,
                                                                                        ClassLoader classLoader) {
            var tomlContent = readSliceResourcesTomlFromClassLoader(classLoader);

            if (tomlContent.isEmpty()) {
                log.debug("Slice {} has no {}; intrinsic config provider omitted", artifact, SLICE_RESOURCES_TOML);

                return SliceStore.sliceIntrinsicLayer(artifact, tomlContent);
            }

            return SliceStore.sliceIntrinsicLayer(artifact, tomlContent)
                             .onPresent(intrinsic -> log.info("Slice {} intrinsic config loaded from {}: {} keys",
                                                              artifact,
                                                              SLICE_RESOURCES_TOML,
                                                              intrinsic.keys().size()))
                             .flatMap(intrinsic -> resolveIntrinsicSecrets(artifact, intrinsic, secretResolver));
        }

        /// Resolve `${secrets:...}` placeholders in the slice-intrinsic layer, when a secret
        /// resolver is configured (#269). All-or-nothing per
        /// `ConfigurationProvider.withSecretResolution`: one failed key drops the WHOLE intrinsic
        /// layer — same convention as node.toml's own secret resolution in
        /// `SliceRuntimeAssembly.createResourceProviderFacade`, and as this file's own pre-existing
        /// malformed-TOML-parse-failure path (see [#parseToFlatMap]) just above it. A dropped layer
        /// means every resource a slice declares ONLY in its own resources.toml (not overridden by
        /// node.toml/KV) fails at provision time as not-configured; see
        /// [#intrinsicSecretsDroppedMessage] for the operator-facing consequence line.
        ///
        /// Package-private (not private), static, and takes the resolver as an explicit parameter
        /// rather than reading `this.secretResolver` so SliceStoreTest can pin the
        /// success/failure/no-resolver paths directly, without constructing a full sliceStore.
        static Option<ConfigurationProvider> resolveIntrinsicSecrets(Artifact artifact,
                                                                     ConfigurationProvider intrinsic,
                                                                     Option<Fn1<Promise<String>, String>> secretResolver) {
            return secretResolver.fold(() -> Option.some(intrinsic),
                                       resolver -> ConfigurationProvider.withSecretResolution(intrinsic, resolver).fold(cause -> {
                                                                                                                            log.error(intrinsicSecretsDroppedMessage(artifact,
                                                                                                                                                                     cause));

                                                                                                                            return Option.<ConfigurationProvider> none();
                                                                                                                        },
                                                                                                                        Option::some));
        }

        /// The consequence-naming line for a dropped slice-intrinsic layer: names the slice, the
        /// failed key/secret path (via `cause.message()` — already safe, `SecretResolutionFailed`
        /// never carries the resolved value since resolution itself failed), and states plainly
        /// what breaks downstream so a later "not configured" provisioning error can be traced
        /// back here.
        ///
        /// Package-private (not private) and returns the built String instead of logging directly
        /// so SliceStoreTest can pin the exact wording without log-scraping — this codebase's log
        /// backend (log4j2) doesn't support capturing appender output in unit tests.
        static String intrinsicSecretsDroppedMessage(Artifact artifact, Cause cause) {
            return "Slice " + artifact.asString()
                 + " intrinsic config secret resolution failed (" + cause.message()
                 + "): dropping the ENTIRE slice-shipped config layer — resources declared only in "
                 + "this slice's resources.toml will fail as not-configured at provision time";
        }

        /// A [SliceClassLoader] is asked for its OWN jar and that jar is read alone (see
        /// [SliceStore#readSliceResourcesToml(URL)]); one without a jar has no intrinsic file. Any other
        /// loader — the in-memory stubs `SliceStoreTest` hands in — is asked directly, since it has no
        /// own-jar notion to separate.
        private static Option<String> readSliceResourcesTomlFromClassLoader(ClassLoader classLoader) {
            if (classLoader instanceof SliceClassLoader sliceClassLoader) {
                return sliceClassLoader.sliceJarUrl()
                                       .flatMap(sliceStore::readSliceResourcesTomlFromJar);
            }

            return readSliceResourcesTomlThrough(classLoader);
        }

        private static Option<String> readSliceResourcesTomlFromJar(URL sliceJarUrl) {
            return lenientRead(readSliceResourcesTomlCheckedFromJar(sliceJarUrl));
        }

        /// A file that is not a zip fails here, typed apart from "a zip without `resources.toml`": the
        /// classloader answers `null` for both, so the archive is opened first.
        private static Result<Option<String>> readSliceResourcesTomlCheckedFromJar(URL sliceJarUrl) {
            return requireZip(sliceJarUrl).flatMap(_ -> readSliceResourcesTomlCheckedThroughJarLoader(sliceJarUrl));
        }

        private static Result<Option<String>> readSliceResourcesTomlCheckedThroughJarLoader(URL sliceJarUrl) {
            var jarClassLoader = new UncachedResourceClassLoader(new URL[]{sliceJarUrl},
                                                                 ClassLoader.getPlatformClassLoader());
            var resourcesToml = readSliceResourcesTomlCheckedThrough(jarClassLoader);

            closeJarClassLoader(sliceJarUrl, jarClassLoader);

            return resourcesToml;
        }

        /// Adapter boundary: opening the archive throws only `IOException` (not a zip, missing, unreadable).
        /// The `jar:` URL is built with the `URL` constructor, which reports a malformed spec as
        /// `MalformedURLException` (an `IOException`), so it lands in the same failure; `URI.create` would
        /// throw `IllegalArgumentException` for a raw (unencoded) space that the file URL itself tolerates.
        @SuppressWarnings("JBCT-EX-01")
        private static Result<Unit> requireZip(URL sliceJarUrl) {
            try {
                var connection = (JarURLConnection) new URL("jar:" + sliceJarUrl + "!/").openConnection();

                connection.setUseCaches(false);
                try (var _ = connection.getJarFile()) {
                    return Result.unitResult();
                }
            } catch (IOException e) {
                return SLICE_JAR_NOT_A_ZIP.apply(e.toString()).result();
            }
        }

        /// FER: the entry has already been read in full, so a failing close changes nothing the reader
        /// returns. Guarantee earned: the intrinsic layer is unaffected; what is given up is at most one
        /// jar handle held until the classloader is collected. Mechanism: logged, then the failure is
        /// dropped.
        private static Unit closeJarClassLoader(URL sliceJarUrl, URLClassLoader jarClassLoader) {
            return Result.lift(Causes::fromThrowable, jarClassLoader::close)
                         .onFailure(cause -> log.warn("Could not close the classloader over slice jar {} after reading {}: {}",
                                                      sliceJarUrl,
                                                      SLICE_RESOURCES_TOML,
                                                      cause.message()))
                         .or(Unit.unit());
        }

        private static Option<String> readSliceResourcesTomlThrough(ClassLoader classLoader) {
            return lenientRead(readSliceResourcesTomlCheckedThrough(classLoader));
        }

        /// FER: the lenient reader degrades a failed read to "no file" and logs it. Guarantee earned: the
        /// slice loads without its intrinsic layer, as before the checked reader existed; what is given up
        /// is that layer's keys. Mechanism: the failure is logged here, then dropped; the deploy-time
        /// publish reads through the checked form and refuses instead.
        private static Option<String> lenientRead(Result<Option<String>> checked) {
            return checked.onFailure(cause -> log.warn("Failed to read {} from slice classloader: {}",
                                                       SLICE_RESOURCES_TOML,
                                                       cause.message()))
                          .or(Option.none());
        }

        /// Adapter boundary: the read throws only `IOException`; anything else is a defect and propagates.
        /// The cause carries the exception's one-line description, never its stack trace, because the
        /// lenient reader logs `message()` for what is an expected condition.
        @SuppressWarnings("JBCT-EX-01")
        private static Result<Option<String>> readSliceResourcesTomlCheckedThrough(ClassLoader classLoader) {
            try (var in = classLoader.getResourceAsStream(SLICE_RESOURCES_TOML)) {
                return Result.success(in == null
                                      ? Option.<String> none()
                                      : Option.some(new String(in.readAllBytes(), StandardCharsets.UTF_8)));
            } catch (IOException e) {
                return RESOURCES_TOML_UNREADABLE.apply(e.toString()).result();
            }
        }

        private LoadedSliceEntry createEntry(Artifact artifact,
                                             Slice slice,
                                             SliceClassLoader classLoader,
                                             SliceLoadingContext loadingContext) {
            var sliceConfig = loadingContext.sliceComposite()
                                            .orElse(() -> buildSliceCompositeFromClassLoader(artifact, classLoader));
            var entry = new LoadedSliceEntry(artifact,
                                             slice,
                                             classLoader,
                                             loadingContext,
                                             sliceConfig,
                                             EntryState.LOADED);

            log.debug("Slice {} loaded", artifact);

            return entry;
        }

        private static Option<Map<String, String>> parseToFlatMap(Artifact artifact, String content) {
            return TomlParser.parse(content)
                             .map(sliceStore::flattenSections)
                             .onFailure(cause -> log.warn("Failed to parse {} for slice {}: {}",
                                                          SLICE_RESOURCES_TOML,
                                                          artifact,
                                                          cause.message()))
                             .option();
        }

        private static Map<String, String> flattenSections(TomlDocument doc) {
            var flat = new LinkedHashMap<String, String>();

            for (var sectionName : doc.sectionNames()) {
                if (sectionName.isEmpty()) {
                    continue;
                }

                var prefix = sectionName + ".";

                doc.getSection(sectionName).forEach((key, value) -> flat.put(prefix + key, value));
            }

            return flat;
        }

        @Override
        public Promise<LoadedSlice> activateSlice(Artifact artifact) {
            return option(entries.get(artifact)).toResult(SLICE_NOT_LOADED.apply(artifact.asString()))
                         .async()
                         .flatMap(entryPromise -> entryPromise.flatMap(entry -> activateEntry(artifact, entry)));
        }

        private Promise<LoadedSlice> activateEntry(Artifact artifact, LoadedSliceEntry entry) {
            if (entry.state() == EntryState.ACTIVE) {
                log.debug("Slice {} already active", artifact);

                return Promise.success(entry);
            }

            if (entry.state() != EntryState.LOADED) {
                return INVALID_STATE_TRANSITION.apply(entry.state() + " → ACTIVE").promise();
            }

            log.debug("Activating slice {}", artifact);

            return materializeHandles(artifact, entry).flatMap(_ -> entry.sliceInstance()
                                                                         .start()
                                                                         .timeout(config.startStopTimeout()))
                                     .map(_ -> transitionToActive(artifact, entry))
                                     .onFailure(cause -> log.error("Failed to activate slice {}: {}",
                                                                   artifact,
                                                                   cause.message()));
        }

        private Promise<Unit> materializeHandles(Artifact artifact, LoadedSliceEntry entry) {
            var loadingContext = entry.loadingContext();

            if (loadingContext == null) {
                log.debug("No loading context for slice {}, skipping materialization", artifact);

                return Promise.unitPromise();
            }

            log.debug("Materializing {} handles for slice {}", loadingContext.bufferedHandleCount(), artifact);

            return loadingContext.materializeAll()
                                 .onSuccess(_ -> loadingContext.markMaterialized())
                                 .async();
        }

        private LoadedSlice transitionToActive(Artifact artifact, LoadedSliceEntry entry) {
            var activeEntry = entry.withState(EntryState.ACTIVE);

            entries.put(artifact, Promise.success(activeEntry));
            log.debug("Slice {} activated", artifact);

            return activeEntry;
        }

        @Override
        public Promise<LoadedSlice> deactivateSlice(Artifact artifact) {
            return option(entries.get(artifact)).toResult(SLICE_NOT_LOADED.apply(artifact.asString()))
                         .async()
                         .flatMap(entryPromise -> entryPromise.flatMap(entry -> deactivateEntry(artifact, entry)));
        }

        private Promise<LoadedSlice> deactivateEntry(Artifact artifact, LoadedSliceEntry entry) {
            if (entry.state() == EntryState.LOADED) {
                log.debug("Slice {} already deactivated", artifact);

                return Promise.success(entry);
            }

            if (entry.state() != EntryState.ACTIVE) {
                return INVALID_STATE_TRANSITION.apply(entry.state() + " → LOADED").promise();
            }

            log.debug("Deactivating slice {}", artifact);

            return entry.sliceInstance()
                        .stop()
                        .timeout(config.startStopTimeout())
                        .map(_ -> transitionToLoaded(artifact, entry))
                        .onFailure(cause -> log.warn("Failed to deactivate slice {}: {}",
                                                     artifact,
                                                     cause.message()));
        }

        private LoadedSlice transitionToLoaded(Artifact artifact, LoadedSliceEntry entry) {
            var loadedEntry = entry.withState(EntryState.LOADED);

            entries.put(artifact, Promise.success(loadedEntry));
            log.debug("Slice {} deactivated", artifact);

            return loadedEntry;
        }

        @Override
        public Promise<Unit> unloadSlice(Artifact artifact) {
            return option(entries.remove(artifact)).map(entryPromise -> entryPromise.fold(result -> result.fold(cause -> skipFailedUnload(artifact,
                                                                                                                                          cause),
                                                                                                                entry -> unloadEntry(artifact,
                                                                                                                                     entry))))
                         .or(() -> {
                                 log.debug("Slice {} not loaded, nothing to unload", artifact);

                                 return Promise.unitPromise();
                             });
        }

        private Promise<Unit> skipFailedUnload(Artifact artifact, Cause cause) {
            log.debug("Slice {} was in failed state ({}), nothing to unload", artifact, cause.message());

            return Promise.unitPromise();
        }

        /// The entry is already out of the map, so nothing else will ever retry: the three steps run in order whatever
        /// the earlier ones did (release the config watches, stop, then unregister and close the class loader), and the
        /// first failure among the first two is what the caller gets. A failed or timed-out `stop()` therefore never
        /// leaves the slice registered or its class loader open.
        private Promise<Unit> unloadEntry(Artifact artifact, LoadedSliceEntry entry) {
            log.debug("Unloading slice {}", artifact);

            return releaseConfigWatches(artifact).fold(released -> stopThenFinish(artifact, entry, released))
                                       .onFailure(cause -> log.warn("Failed to unload slice {}: {}",
                                                                    artifact,
                                                                    cause.message()));
        }

        private Promise<Unit> stopThenFinish(Artifact artifact, LoadedSliceEntry entry, Result<Unit> released) {
            return stopForUnload(entry).fold(stopped -> finishUnload(artifact, entry, released.flatMap(_ -> stopped)));
        }

        /// Release BEFORE `stop()`: once this returns no delivery starts; a delivery in flight is awaited
        /// (bounded by the feed's callback timeout), so a callback never runs against a closed resource.
        private Promise<Unit> releaseConfigWatches(Artifact artifact) {
            return configFeed.map(feed -> feed.releaseAll(artifact.asString()))
                             .or(Promise::unitPromise);
        }

        private Promise<Unit> stopForUnload(LoadedSliceEntry entry) {
            return entry.state() == EntryState.ACTIVE
                   ? entry.sliceInstance()
                          .stop()
                          .timeout(config.startStopTimeout())
                   : Promise.unitPromise();
        }

        /// Cleanup cannot change the outcome: it is carried through, failed or not.
        private Promise<Unit> finishUnload(Artifact artifact, LoadedSliceEntry entry, Result<Unit> outcome) {
            return Result.success(cleanup(artifact, entry))
                         .flatMap(_ -> outcome)
                         .async();
        }

        private Unit cleanup(Artifact artifact, LoadedSliceEntry entry) {
            unregisterQuietly(artifact);
            closeClassLoader(entry.classLoader());
            entries.remove(artifact);
            log.debug("Slice {} unloaded", artifact);

            return Unit.unit();
        }

        @Override
        public List<LoadedSlice> loaded() {
            return entries.values()
                          .stream()
                          .filter(Promise::isResolved)
                          .flatMap(promise -> promise.await()
                                                     .fold(_ -> Stream.empty(),
                                                           entry -> Stream.of(entry.asLoadedSlice())))
                          .toList();
        }

        @Override
        public Option<ConfigurationProvider> sliceComposite(Artifact artifact) {
            return option(entries.get(artifact)).filter(Promise::isResolved)
                         .flatMap(promise -> promise.await()
                                                    .option())
                         .flatMap(LoadedSliceEntry::sliceConfig);
        }

        private Repository compositeRepository() {
            return CompositeRepository.compositeRepository(repositories);
        }

        private void closeClassLoader(SliceClassLoader classLoader) {
            try {
                classLoader.close();
            } catch (IOException e) {
                log.warn("Failed to close ClassLoader: {}", e.getMessage());
            }
        }

        private static final Fn1<Cause, String> SLICE_NOT_LOADED = Causes.forOneValue("Slice not loaded: %s");

        private static final Fn1<Cause, String> INVALID_STATE_TRANSITION = Causes.forOneValue("Invalid state transition: %s");
    }
}
