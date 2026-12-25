// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.resource;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

import org.pragmatica.aether.resource.json.JsonSectionConfig;
import org.pragmatica.config.ConfigError;
import org.pragmatica.aether.resource.db.DatabaseConnectorConfig;
import org.pragmatica.aether.resource.db.MisplacedPoolScope;
import org.pragmatica.aether.resource.db.RemovedDatasourceKeys;
import org.pragmatica.config.ConfigService;
import org.pragmatica.config.ConfigurationProvider;
import org.pragmatica.config.KeyHidingConfigProvider;
import org.pragmatica.config.ProviderBasedConfigService;
import org.pragmatica.aether.slice.ProvisioningContext;
import org.pragmatica.aether.slice.ResourceCapacityExhausted;
import org.pragmatica.aether.slice.SliceLoadingFailure;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Functions.Fn0;
import org.pragmatica.lang.Functions.Fn2;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.TerminalOperation;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.utility.warning.OperatorWarningSink;

import static org.pragmatica.lang.Option.option;


public final class SpiResourceProvider implements ResourceProvider {
    private final Map<Class<?>, List<ResourceFactory<?, ?>>> factories;

    /// Scope standing for a caller the provider cannot attribute to a slice — the context-free
    /// `provide(type, section)` overload, which carries no slice id (the wrapper chain in
    /// `SliceLoadingContext` only injects one on the context overload).
    ///
    /// Every unattributed caller shares this one scope, which is the genuinely SHARED cache the
    /// plain overload has always been. It also pins: `releaseAll(sliceId)` can never equal it, so
    /// an unattributed holder's resource is never closed out from under it (#268 R2). Turning an
    /// unattributable release into a bounded leak is the safe direction; the alternative is
    /// use-after-close on a live connection pool.
    private static final String UNATTRIBUTED_SCOPE = "<unattributed>";

    /// The ONLY lifecycle state. One entry per `(type, section, scope)`, inserted by
    /// `computeIfAbsent` and removed only by `remove(key, value)` — the failed-provision eviction
    /// and `releaseAll` — so every entry has exactly one remover and the remover is the one that
    /// closes. A second map (a consumer set per key) used to sit beside this one and the pair was
    /// updated non-atomically: a release could observe the set drained and close what a
    /// concurrent provision was about to hand out, or the provision could insert here AFTER the
    /// release had dropped the set, leaving an entry no later release could reach (review of
    /// #900, SF-2: 187 of 3000 racing rounds). With the scope in the key the set was always
    /// `{scope}` and counted nothing, so it is gone rather than made atomic.
    private final Map<CacheKey, Promise<Provisioned<?>>> promiseCache;
    private final Map<Class<?>, Object> runtimeExtensions;
    private final Fn2<Result<?>, String, Class<?>> configLoader;
    /// The [NodeShareable] factories that passed the registration check (D3.3), by identity. A marker that declares
    /// `provision(C, ProvisioningContext)` or `sectionBinder()` is demoted: it stays a per-slice factory.
    private final Set<ResourceFactory<?, ?>> shareable;
    private final List<Class<?>> demoted;
    /// The node's shared pools (#2973). A separate map from `promiseCache` by design: an entry here is keyed by the pool's
    /// share key, holds its holders in the same value, and every transition is one per-key `compute` (see [SharedPools]).
    private final SharedPools sharedPools;
    private final PoolDemandGuard guard;
    /// What each holder of a shared pool asks for ([HealthRequirement]). A line counts only while its scope holds the pool
    /// by the slot the line names, so one left behind by an earlier holding counts for nothing; `releaseScope` removes it.
    private final Map<SharedHolding, HoldingLine> sharedHoldings = new ConcurrentHashMap<>();

    /// The providers of slice class loaders ([SliceScopedResourceProvider]). Weak: a loaded slice holds its overlay, and
    /// an entry here must not keep the class loader of an unloaded one.
    private final Set<SpiResourceProvider> overlays = Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));

    private SpiResourceProvider(Fn2<Result<?>, String, Class<?>> configLoader) {
        this(configLoader, discoverFactories());
    }

    /// Provider over an ALREADY-DISCOVERED factory set, rather than over a `ServiceLoader` scan of
    /// the thread-context classloader.
    ///
    /// The scanning constructor above can only ever see what the node's own classloader can see, and
    /// it runs once at node boot. A resource type defined later by a `SliceClassLoader` is therefore
    /// unreachable through it (#773). This entry point lets a caller that DOES hold the slice's
    /// loader hand over the factories it found there; the resulting map is frozen exactly like the
    /// node's, and the node's own instance is not touched.
    private SpiResourceProvider(Fn2<Result<?>, String, Class<?>> configLoader, List<ResourceFactory<?, ?>> discovered) {
        this.configLoader = configLoader;
        this.promiseCache = new ConcurrentHashMap<>();
        this.runtimeExtensions = new ConcurrentHashMap<>();
        this.factories = indexByResourceType(discovered);
        this.demoted = demotedMarkers(discovered);
        this.shareable = shareableFactories(discovered);
        this.sharedPools = SharedPools.sharedPools(this::closeThroughOwningFactory);
        this.guard = PoolDemandGuard.poolDemandGuard(this::operatorWarningSink);
    }

    /// The marked factories that keep the marker's claim as far as it can be checked: neither forbidden method is
    /// declared on the class or a superclass.
    private Set<ResourceFactory<?, ?>> shareableFactories(List<ResourceFactory<?, ?>> discovered) {
        Set<ResourceFactory<?, ?>> marked = Collections.newSetFromMap(new IdentityHashMap<>());

        discovered.stream()
                  .filter(factory -> factory instanceof NodeShareable<?, ?>)
                  .filter(factory -> !demoted.contains(factory.getClass()))
                  .forEach(marked::add);

        return Collections.unmodifiableSet(marked);
    }

    /// D3.3: a [NodeShareable] that declares `provision(C, ProvisioningContext)` or `sectionBinder()` could read slice
    /// context, so it is demoted to a per-slice factory, with one WARN naming the class. This holds for third-party code
    /// the repository never compiles.
    private static List<Class<?>> demotedMarkers(List<ResourceFactory<?, ?>> discovered) {
        var demoted = discovered.stream()
                                .filter(factory -> factory instanceof NodeShareable<?, ?>)
                                .map(Object::getClass)
                                .filter(SpiResourceProvider::declaresContextAccess)
                                .distinct()
                                .<Class<?>> map(type -> type)
                                .toList();

        demoted.forEach(SpiResourceProvider::warnDemoted);

        return demoted;
    }

    private static boolean declaresContextAccess(Class<?> type) {
        return Option.option(type)
                     .filter(current -> current != Object.class)
                     .map(current -> Arrays.stream(current.getDeclaredMethods()).anyMatch(SpiResourceProvider::isContextAccess) || declaresContextAccess(current.getSuperclass()))
                     .or(false);
    }

    private static boolean isContextAccess(Method method) {
        return isContextProvision(method) || isSectionBinder(method);
    }

    private static boolean isContextProvision(Method method) {
        return method.getName()
                     .equals("provision")
               && method.getParameterCount() == 2
               && method.getParameterTypes() [1] == ProvisioningContext.class;
    }

    private static boolean isSectionBinder(Method method) {
        return method.getName()
                     .equals("sectionBinder") && method.getParameterCount() == 0;
    }

    private static Unit warnDemoted(Class<?> type) {
        System.getLogger(SpiResourceProvider.class.getName()).log(System.Logger.Level.WARNING,
                                                                  type.getName()
                                                                 + " is marked NodeShareable but declares provision(C, ProvisioningContext) or"
                                                                 + " sectionBinder(), so its output may depend on the slice: it is treated as a per-slice factory");

        return Unit.unit();
    }

    /// The shared pools currently in the map, for tests.
    int sharedPoolCount() {
        return sharedPools.size();
    }

    /// The marked factories demoted at registration, for tests.
    List<Class<?>> demotedFactories() {
        return demoted;
    }

    private OperatorWarningSink operatorWarningSink() {
        return option(runtimeExtensions.get(OperatorWarningSink.class)).map(OperatorWarningSink.class::cast)
                     .or(OperatorWarningSink::logOnly);
    }

    private static List<ResourceFactory<?, ?>> discoverFactories() {
        var discovered = new ArrayList<ResourceFactory<?, ?>>();

        ServiceLoader.load(ResourceFactory.class).stream().map(ServiceLoader.Provider::get).forEach(discovered::add);

        return List.copyOf(discovered);
    }

    private static Map<Class<?>, List<ResourceFactory<?, ?>>> indexByResourceType(List<ResourceFactory<?, ?>> discovered) {
        Map<Class<?>, List<ResourceFactory<?, ?>>> factoryMap = new ConcurrentHashMap<>();

        discovered.forEach(factory -> factoryMap.computeIfAbsent(factory.resourceType(),
                                                                 _ -> new ArrayList<>())
                                                .add(factory));
        factoryMap.replaceAll((_, list) -> sortByPriorityDescending(list));

        return Map.copyOf(factoryMap);
    }

    private static List<ResourceFactory<?, ?>> sortByPriorityDescending(List<ResourceFactory<?, ?>> list) {
        list.sort(Comparator.<ResourceFactory<?, ?>> comparingInt(ResourceFactory::priority).reversed());

        return List.copyOf(list);
    }

    public static SpiResourceProvider spiResourceProvider() {
        return new SpiResourceProvider(RemovedDatasourceKeys::loadFromConfigService);
    }

    public static SpiResourceProvider spiResourceProvider(Fn2<Result<?>, String, Class<?>> configLoader) {
        return new SpiResourceProvider(configLoader);
    }

    public static SpiResourceProvider spiResourceProvider(Function<String, Result<?>> configLoader) {
        return new SpiResourceProvider((section, configClass) -> configLoader.apply(section));
    }

    /// Provider scoped to a set of factories the caller discovered itself — see the matching
    /// constructor. Used to give a slice its own overlay over the node-wide provider (#773).
    public static SpiResourceProvider spiResourceProvider(List<ResourceFactory<?, ?>> factories,
                                                          Fn2<Result<?>, String, Class<?>> configLoader) {
        return new SpiResourceProvider(configLoader, factories);
    }

    @SuppressWarnings("JBCT-RET-01")
    public <T> void registerExtension(Class<T> type, T instance) {
        runtimeExtensions.put(type, instance);
    }

    @Override
    public <T> Promise<T> provide(Class<T> resourceType, String configSection) {
        return provideShared(resourceType, configSection, Option.none());
    }

    @Override
    public <T> Promise<T> provide(Class<T> resourceType, String configSection, ProvisioningContext context) {
        return provideShared(resourceType, configSection, Option.some(context));
    }

    /// The single lifecycle path both overloads take (#268).
    ///
    /// They used to implement incompatible models: the context overload registered a consumer but
    /// never cached, and the plain overload cached but never registered — so `releaseAll` drained a
    /// map nothing had been inserted into, and every context-provisioned resource leaked. Both now
    /// memoize AND register, which is what makes close mean anything.
    ///
    /// THE KEY CARRIES A SCOPE, and that is load-bearing rather than incidental. The context
    /// overload is codec-scoped — `SliceLoadingContext.CodecAwareResourceProvider` injects the
    /// DEPLOYED SLICE's codec as `Serializer`/`Deserializer` on every context call, because that
    /// codec is the only one that knows the application's own record types (#526). A cache key
    /// without a slice dimension would hand slice B the resource slice A built with A's codec,
    /// making B's application-typed stream events and DHT cache entries unencodable. Scoping the
    /// key is what keeps #526 fixed. `PublisherFactory` is a second, independent reason: it derives
    /// a topic's namespace from the provisioning slice's `Artifact`, so a shared entry would let
    /// whichever slice provisioned first decide the address for every other.
    ///
    /// Per-slice instances are NOT a behaviour change — the context overload was uncached, and
    /// generated code provisions once per slice inside its static create path, so each slice
    /// already got its own. What is new is that the instance is now memoized within the slice and
    /// released when that slice unloads. Genuinely shared pools are a deliberate design change with
    /// their own ticket, #2973, and they do not come from this cache key: they take the bound path
    /// below, keyed by what the pool connects with, never by a section or a slice.
    ///
    /// WHAT A RACE WITH `releaseAll` OF THE SAME SCOPE GUARANTEES, and by what mechanism: the
    /// entry is inserted and removed through `ConcurrentHashMap`'s per-key atomics only, so the
    /// provision is linearized against the release. Either `computeIfAbsent` observed the entry
    /// before the release removed it — the caller receives that entry's resource and the release
    /// closes it once provisioned, which is the slice unloading while it provisions (unload wins,
    /// the same as a sequential provide-then-release) — or it ran after the removal and created
    /// a fresh entry that the NEXT `releaseAll` of the scope finds. No entry is ever left in the
    /// map unreachable by its scope's release, and no entry is closed by more than one remover.
    /// What is NOT guaranteed: that a caller racing its own scope's release holds an open
    /// resource afterwards — nothing short of a lease held for the duration of use could promise
    /// that, and the slice-loading FSM sequences create before stop so the race is not reached in
    /// production. A provision that FAILS evicts its own entry (see below), so the failure is not
    /// memoized.
    ///
    /// NODE-SHARED POOLS (#2973) take a second path, gated before any extra work: only a context call attributed to a
    /// slice, for a resource type at least one of whose factories is a (non-demoted) [NodeShareable]. Every other call
    /// takes the path below unchanged, so its timing and failure shape are today's. See [#provideBound].
    private <T> Promise<T> provideShared(Class<T> resourceType,
                                         String configSection,
                                         Option<ProvisioningContext> contextOpt) {
        var scope = provisioningScope(contextOpt);

        return contextOpt.filter(_ -> !UNATTRIBUTED_SCOPE.equals(scope))
                         .flatMap(context -> shareableList(resourceType).map(list -> provideBound(list,
                                                                                                  resourceType,
                                                                                                  configSection,
                                                                                                  context,
                                                                                                  scope)))
                         .or(() -> provideCached(resourceType, configSection, contextOpt, scope));
    }

    @SuppressWarnings("unchecked")
    private <T> Option<List<ResourceFactory<T, ?>>> shareableList(Class<T> resourceType) {
        return option(factories.get(resourceType)).filter(list -> list.stream()
                                                                      .anyMatch(shareable::contains))
                     .map(list -> (List<ResourceFactory<T, ?>>)(List<?>) list);
    }

    @SuppressWarnings("unchecked")
    private <T> Promise<T> provideCached(Class<T> resourceType,
                                         String configSection,
                                         Option<ProvisioningContext> contextOpt,
                                         String scope) {
        var key = new CacheKey(resourceType, configSection, scope);
        var cached = promiseCache.computeIfAbsent(key, _ -> createProvisioned(resourceType, configSection, contextOpt));
        // The eviction is a DEPENDENT TRANSFORM (`withFailure`), not an `onFailure` event, and it
        // is registered AHEAD of the caller's `map`. Dependents run on the resolving thread in
        // registration order, before any event reaches the executor, so by the time a caller's
        // continuation can observe the failure the entry is already gone and a retry issued from
        // that continuation provisions afresh. As an event it ran AFTER the caller's continuation,
        // which handed a retry the memoized failure (review of #900, SF-1).
        //
        // Attached OUTSIDE computeIfAbsent on purpose: an already-failed promise applies this
        // synchronously, and mutating a ConcurrentHashMap from inside its own mapping function is
        // forbidden. `remove(key, cached)` is conditional, so re-attaching per call is idempotent
        // and can never evict a newer entry.
        return (Promise<T>) cached.withFailure(_ -> promiseCache.remove(key, cached))
                                  .map(Provisioned::resource);
    }

    /// The node-shared path (#2973 D1.1): the section is bound ONCE, through the slice's own composite, and the factory
    /// whose `supports()` matches decides. A marked factory's share key, when present, names the node pool this slice
    /// joins; an absent key (`pool_scope = "slice"`) or an unmarked factory keeps a per-slice entry under today's cache
    /// key, provisioned with THIS bound config, never a second bind.
    ///
    /// Changed linearization point, and the only thing that now prevents a leak: here the holder is added after the
    /// asynchronous bind, so a `releaseAll(scope)` issued between `provide` and the bind misses the holder, and the late
    /// holder pins the pool until a release or node stop. Production relies on the slice-loading FSM sequencing create
    /// before stop (see above). An enabled tripwire test pins the current behaviour.
    @SuppressWarnings("unchecked")
    private <T, C> Promise<T> provideBound(List<ResourceFactory<T, ?>> factoryList,
                                           Class<T> resourceType,
                                           String configSection,
                                           ProvisioningContext context,
                                           String scope) {
        var enriched = Option.some(enrichWithRuntimeExtensions(context));
        var first = (ResourceFactory<T, C>) factoryList.getFirst();

        return loadConfig(configSection, first, enriched).flatMap(config -> routeBound(factoryList,
                                                                                       config,
                                                                                       resourceType,
                                                                                       configSection,
                                                                                       enriched,
                                                                                       scope));
    }

    @SuppressWarnings("unchecked")
    private <T, C> Promise<T> routeBound(List<ResourceFactory<T, ?>> factoryList,
                                         C config,
                                         Class<T> resourceType,
                                         String configSection,
                                         Option<ProvisioningContext> context,
                                         String scope) {
        return factoryList.stream()
                          .map(factory -> (ResourceFactory<T, C>) factory)
                          .filter(factory -> factory.supports(config))
                          .findFirst()
                          .map(factory -> provideWith(factory, config, resourceType, configSection, context, scope))
                          .orElseGet(() -> new SliceLoadingFailure.Fatal.ResourceFactoryNotFound(resourceType.getName()).promise());
    }

    private <T, C> Promise<T> provideWith(ResourceFactory<T, C> factory,
                                          C config,
                                          Class<T> resourceType,
                                          String configSection,
                                          Option<ProvisioningContext> context,
                                          String scope) {
        return healthRequirement(configSection, context).async()
                                .flatMap(requirement -> provideRequired(factory,
                                                                        config,
                                                                        resourceType,
                                                                        configSection,
                                                                        context,
                                                                        scope,
                                                                        requirement));
    }

    private <T, C> Promise<T> provideRequired(ResourceFactory<T, C> factory,
                                              C config,
                                              Class<T> resourceType,
                                              String configSection,
                                              Option<ProvisioningContext> context,
                                              String scope,
                                              HealthRequirement requirement) {
        return asShareable(factory).flatMap(shared -> shared.shareKey(config)
                                                            .map(key -> provideSharedPool(SharedHolding.sharedHolding(key,
                                                                                                                      configSection,
                                                                                                                      scope),
                                                                                          shared,
                                                                                          () -> provisionBound(factory,
                                                                                                               config,
                                                                                                               resourceType,
                                                                                                               configSection,
                                                                                                               context),
                                                                                          configSection
                                                                                         + "@" + shared.demand(config)
                                                                                                       .endpoint(),
                                                                                          requirement)))
                          .or(() -> provideSlicePool(factory,
                                                     config,
                                                     resourceType,
                                                     configSection,
                                                     context,
                                                     scope,
                                                     requirement));
    }

    private <T> Promise<T> provideSharedPool(SharedHolding holding,
                                             NodeShareable<T, ?> shareable,
                                             Fn0<Promise<Provisioned<?>>> provision,
                                             String label,
                                             HealthRequirement requirement) {
        var acquired = sharedPools.acquire(holding.poolKey(), holding.scope(), shareable, provision, label);
        var written = writeLine(holding, requirement);

        return acquired.flatMap(view -> refuseUncheckedPool(holding, requirement).map(_ -> view))
                       .fold(result -> result.fold(cause -> leaveFailed(holding, written, cause),
                                                   Promise::success));
    }

    /// Written after the acquire, because only then the scope has a slot. An acquire that failed at once left none, and no
    /// line is written.
    private Option<WrittenLine> writeLine(SharedHolding holding, HealthRequirement requirement) {
        return sharedPools.entry(holding.poolKey())
                          .flatMap(holding::slotIn)
                          .map(slot -> HoldingLine.holdingLine(requirement, slot))
                          .map(line -> WrittenLine.writtenLine(line,
                                                               option(sharedHoldings.put(holding, line))));
    }

    /// A failed provide gives its slot back, because nobody else does: the unwind of a failed load does not reach the
    /// provider of the slice's own class loader. The slot stays when the slice holds the pool through a provide that
    /// succeeded. The line goes first, so of several failed provides that share a slot the last one finds no line and
    /// releases it. After a failed provision the pool is gone already and the release does nothing.
    private <T> Promise<T> leaveFailed(SharedHolding holding, Option<WrittenLine> written, Cause cause) {
        written.onPresent(line -> line.takeBack(sharedHoldings, holding));

        return failAfterClose(written.filter(_ -> !holdsPool(holding))
                                     .map(line -> sharedPools.releaseSlot(holding.poolKey(),
                                                                          holding.scope(),
                                                                          line.line().slot()))
                                     .or(Promise::unitPromise),
                              cause);
    }

    /// Whether the slice still holds the pool of `holding`, through any section.
    private boolean holdsPool(SharedHolding holding) {
        return sharedHoldings.entrySet()
                             .stream()
                             .filter(line -> line.getKey()
                                                 .samePoolAndScope(holding))
                             .anyMatch(line -> isCurrent(line.getKey(),
                                                         line.getValue()));
    }

    private boolean isCurrent(SharedHolding holding, HoldingLine line) {
        return sharedPools.entry(holding.poolKey())
                          .filter(entry -> holding.holds(entry, line))
                          .isPresent();
    }

    /// The refusal fails the provide, and [#leaveFailed] gives the slot back.
    private Promise<Unit> refuseUncheckedPool(SharedHolding holding, HealthRequirement requirement) {
        return option(sharedPools.current().get(holding.poolKey())).map(entry -> entry.pool()
                                                                                      .flatMap(provisioned -> refuseUnchecked(provisioned,
                                                                                                                              holding.configSection(),
                                                                                                                              requirement)))
                     .or(Promise::unitPromise);
    }

    /// `health = "required"` on a resource nobody checks is a promise nobody keeps, so it fails the load. Only the answer
    /// "no check" refuses: a resource that is dead right now has a check, and the monitor reports it.
    private static Promise<Unit> refuseUnchecked(Provisioned<?> provisioned,
                                                 String configSection,
                                                 HealthRequirement requirement) {
        return requirement == HealthRequirement.WARN
               ? Promise.unitPromise()
               : checkHealth(provisioned).flatMap(health -> refuseNotChecked(health, provisioned, configSection));
    }

    private static Promise<Unit> refuseNotChecked(ResourceHealth health,
                                                  Provisioned<?> provisioned,
                                                  String configSection) {
        return health instanceof ResourceHealth.NotChecked
               ? new SliceLoadingFailure.Fatal.ConfigurationFailed(configSection,
                                                                   ResourceProvisioningError.HealthNotChecked.healthNotChecked(provisioned.factory()
                                                                                                                                          .resourceType(),
                                                                                                                               configSection)).promise()
               : Promise.unitPromise();
    }

    /// Asks the factory that built the resource, or joins the check of it that already runs ([SharedCheck]).
    @SuppressWarnings("unchecked")
    private static Promise<ResourceHealth> checkHealth(Provisioned<?> provisioned) {
        var factory = (ResourceFactory<Object, ?>) provisioned.factory();

        return provisioned.check()
                          .ask(() -> factory.health(provisioned.resource()));
    }

    /// The per-slice counterpart of [#refuseUncheckedPool]. The entry of a failed provision is evicted, so no later release
    /// would find this resource: it is closed here.
    private Promise<Provisioned<?>> requireChecked(Provisioned<?> provisioned,
                                                   String configSection,
                                                   HealthRequirement requirement) {
        return refuseUnchecked(provisioned, configSection, requirement).<Provisioned<?>> map(_ -> provisioned.withRequirement(requirement))
                              .fold(result -> result.fold(cause -> closeRefused(provisioned, cause),
                                                          Promise::success));
    }

    private Promise<Provisioned<?>> closeRefused(Provisioned<?> provisioned, Cause refusal) {
        return failAfterClose(closeThroughOwningFactory(provisioned), refusal);
    }

    /// `cause` is what the caller must see, so a close that also fails is logged and not reported (FER: the load fails
    /// either way, and the resource is no longer in the cache).
    private static <T> Promise<T> failAfterClose(Promise<Unit> close, Cause cause) {
        return Promise.allOf(List.of(close))
                      .map(results -> logFailedCloses(cause.message(),
                                                      results))
                      .flatMap(_ -> cause.promise());
    }

    /// Reads the key `health` of the resource's own section, from the same place the section itself is bound from.
    private static Result<HealthRequirement> healthRequirement(String configSection,
                                                               Option<ProvisioningContext> context) {
        var key = HealthRequirement.keyOf(configSection);
        var value = compositeOf(context).fold(() -> ConfigService.instance().flatMap(service -> service.getString(key)),
                                              composite -> composite.getString(key));

        return HealthRequirement.healthRequirement(configSection, value).mapError(cause -> new SliceLoadingFailure.Fatal.ConfigurationFailed(configSection,
                                                                                                                                             cause));
    }

    /// Every resource that is open now: the per-slice ones, each shared pool once with all its holders, and those of the
    /// overlays. A resource still being provisioned is not listed yet, one whose release has started is not listed any more.
    public List<ProvisionedResource> provisionedResources() {
        var resources = new ArrayList<ProvisionedResource>();

        promiseCache.forEach((key, cached) -> openResource(cached).onPresent(provisioned -> resources.add(sliceResource(key,
                                                                                                                        provisioned))));
        sharedPools.current()
                   .forEach((key, entry) -> openResource(entry.pool()).onPresent(provisioned -> resources.add(sharedResource(key,
                                                                                                                             entry,
                                                                                                                             provisioned))));
        currentOverlays().forEach(overlay -> resources.addAll(overlay.provisionedResources()));
        // A pool whose only holder was refused a moment ago has no holder to report it for.
        return resources.stream()
                        .filter(resource -> !resource.holders()
                                                     .isEmpty())
                        .toList();
    }

    /// Adds the provider of a slice's class loader to what [#provisionedResources] lists.
    Unit includeOverlay(SpiResourceProvider overlay) {
        overlays.add(overlay);

        return Unit.unit();
    }

    private List<SpiResourceProvider> currentOverlays() {
        synchronized (overlays) {
            return List.copyOf(overlays);
        }
    }

    /// Never waits: `await` runs only on a promise that is already resolved.
    @TerminalOperation
    private static Option<Provisioned<?>> openResource(Promise<Provisioned<?>> cached) {
        return cached.isResolved()
               ? cached.await()
                       .option()
               : Option.none();
    }

    private static ProvisionedResource sliceResource(CacheKey key, Provisioned<?> provisioned) {
        return resourceOf(provisioned,
                          List.of(ResourceHolder.resourceHolder(key.scope(),
                                                                key.configSection(),
                                                                provisioned.requirement())));
    }

    private ProvisionedResource sharedResource(Object poolKey,
                                               SharedPools.SharedEntry entry,
                                               Provisioned<?> provisioned) {
        return resourceOf(provisioned,
                          sharedHoldings.entrySet()
                                        .stream()
                                        .filter(line -> line.getKey()
                                                            .poolKey()
                                                            .equals(poolKey))
                                        .filter(line -> line.getKey()
                                                            .holds(entry,
                                                                   line.getValue()))
                                        .map(line -> line.getKey()
                                                         .toHolder(line.getValue().requirement()))
                                        .sorted(Comparator.comparing(ResourceHolder::slice).thenComparing(ResourceHolder::section))
                                        .toList());
    }

    private static ProvisionedResource resourceOf(Provisioned<?> provisioned, List<ResourceHolder> holders) {
        return ProvisionedResource.provisionedResource(provisioned.poolId(),
                                                       provisioned.factory().resourceType().getSimpleName(),
                                                       holders,
                                                       () -> checkHealth(provisioned));
    }

    @SuppressWarnings("unchecked")
    private <T, C> Option<NodeShareable<T, C>> asShareable(ResourceFactory<T, C> factory) {
        return shareable.contains(factory)
               ? Option.some((NodeShareable<T, C>) factory)
               : Option.none();
    }

    /// A per-slice entry under today's key, for an unmarked factory or `pool_scope = "slice"`. The entry is a placeholder
    /// inserted by `computeIfAbsent`, and the provision runs after it returns, so no factory code runs under the bin
    /// lock. The eviction of a failed provision is today's.
    ///
    /// ```tla SharedPools:SP_Insert
    /// \* computeIfAbsent inserts an unresolved placeholder; this caller provisions it after computeIfAbsent returned.
    /// SP_Insert(s) ==
    ///     /\ SlicePath
    ///     /\ sliceCache[s] = 0
    ///     /\ spc[s] = 0
    ///     /\ nPools < MaxPools
    ///     /\ nAcq < MaxAcquires
    ///     /\ sliceCache' = [sliceCache EXCEPT ![s] = nPools + 1]
    ///     /\ spc' = [spc EXCEPT ![s] = nPools + 1]
    ///     /\ poolSt' = [poolSt EXCEPT ![nPools + 1] = "pending"]
    ///     /\ nPools' = nPools + 1
    ///     /\ nAcq' = nAcq + 1
    ///     /\ UNCHANGED <<entry, count, closed, shared, inflight, closing, captures, closes, caVars, thr, slotSt, slotOf,
    ///                    faults, staleHit>>
    /// ```
    ///
    /// ```tla SharedPools:SP_Provision
    /// \* Contained: a factory that throws synchronously fails the placeholder (Resolve's failure branch, evicted).
    /// \* Without the fix "contained" (336dca8f30) a throwing factory left the placeholder pending for good.
    /// SP_Provision(s) ==
    ///     /\ spc[s] # 0
    ///     /\ spc' = [spc EXCEPT ![s] = 0]
    ///     /\ \/ /\ inflight' = inflight \cup {spc[s]}
    ///           /\ UNCHANGED faults
    ///        \/ /\ ~Fix("contained")
    ///           /\ faults < MaxFaults
    ///           /\ faults' = faults + 1
    ///           /\ UNCHANGED inflight
    ///     /\ UNCHANGED <<entry, count, closed, poolSt, shared, closing, captures, closes, caVars, thr, slotSt, slotOf,
    ///                    nAcq, nPools, staleHit, sliceCache>>
    /// ```
    @SuppressWarnings("unchecked")
    private <T, C> Promise<T> provideSlicePool(ResourceFactory<T, C> factory,
                                               C config,
                                               Class<T> resourceType,
                                               String configSection,
                                               Option<ProvisioningContext> context,
                                               String scope,
                                               HealthRequirement requirement) {
        var key = new CacheKey(resourceType, configSection, scope);
        var placeholder = Promise.<Provisioned<?>> promise();
        var cached = promiseCache.computeIfAbsent(key, _ -> placeholder);

        if (cached == placeholder) {
            // Contained: a factory that throws synchronously fails the placeholder (evicted below) instead of
            // leaving it unresolved, which would hang this slice's own retry.
            Promise.unitPromise()
                   .flatMap(_ -> provisionBound(factory,
                                                config,
                                                resourceType,
                                                configSection,
                                                withSection(context, configSection)))
                   .flatMap(provisioned -> requireChecked(provisioned, configSection, requirement))
                   .onResult(placeholder::resolve);
        }

        return (Promise<T>) cached.withFailure(_ -> promiseCache.remove(key, cached))
                                  .map(Provisioned::resource);
    }

    /// Provision through `factory` with the bound `config`. A pool of a marked factory registers with the demand guard
    /// once it has opened, and the guard's probe runs detached from this path.
    private <T, C> Promise<Provisioned<?>> provisionBound(ResourceFactory<T, C> factory,
                                                          C config,
                                                          Class<T> resourceType,
                                                          String configSection,
                                                          Option<ProvisioningContext> context) {
        return invokeProvision(factory, config, context).<Provisioned<?>> map(resource -> Provisioned.provisioned(resource,
                                                                                                                  factory))
                              .mapError(cause -> classifyProvisionFailure(resourceType, configSection, cause))
                              .withSuccess(provisioned -> guardOpened(provisioned, factory, config, configSection));
    }

    @SuppressWarnings("unchecked")
    private <T, C> Unit guardOpened(Provisioned<?> provisioned,
                                    ResourceFactory<T, C> factory,
                                    C config,
                                    String configSection) {
        return asShareable(factory).map(shared -> guard.opened(provisioned.poolId(),
                                                               (T) provisioned.resource(),
                                                               shared,
                                                               shared.demand(config),
                                                               configSection + "@" + shared.demand(config).endpoint()))
                          .or(Unit.unit());
    }

    /// The slice a provisioning call belongs to, or [#UNATTRIBUTED_SCOPE] when the caller supplied
    /// no context to carry one.
    private static String provisioningScope(Option<ProvisioningContext> contextOpt) {
        return contextOpt.flatMap(context -> context.extension(String.class)
                                                    .option())
                         .or(UNATTRIBUTED_SCOPE);
    }

    @Override
    public boolean hasFactory(Class<?> resourceType) {
        return factories.containsKey(resourceType);
    }

    /// Release everything scoped to `sliceId`, closing each through the factory that built it.
    ///
    /// Because the key carries a scope, a slice releases exactly its own entries; the shared
    /// unattributed scope never matches a slice id and so is never released. Two #268 defects
    /// lived here: the close used `factoryList.getFirst()` rather than the factory whose
    /// `supports()` actually matched (R3 — wrong for the DB connectors, where async, R2DBC and
    /// JDBC all answer for `SqlConnector`), and the drop-to-empty test was a check-then-act over
    /// a consumer set (R5).
    ///
    /// Each matching entry is detached with `remove(key, cached)`: a conditional remove under the
    /// bin lock, so of any number of racing releases of one scope exactly one detaches a given
    /// entry and that one closes it, and a provision that replaced the entry in between is left
    /// alone. That single-remover property is the whole of what "atomic" means here; there is no
    /// second structure to keep in step (see `promiseCache`).
    ///
    /// NOTE on "last consumer": with a scoped key each `promiseCache` entry has exactly one consumer
    /// identity, so its release is per-scope. Node-shared pools (#2973) are the one cross-slice case:
    /// `releaseAll` removes this scope as a holder of each shared pool it holds, and only the release
    /// that removes the last holder closes the pool (see [SharedPools]).
    @Override
    public Promise<Unit> releaseAll(String sliceId) {
        // The shared unattributed scope is released by nobody here. Relying instead on "no real
        // slice is named <unattributed>" would make the pin an accident of naming rather than
        // an invariant, and a slice id that collided would quietly close a pool still in use.
        return UNATTRIBUTED_SCOPE.equals(sliceId)
               ? Promise.unitPromise()
               : releaseScope(sliceId, sharedPools.releaseScope(sliceId));
    }

    /// Close the shared (unattributed) scope: every resource provisioned through the context-free
    /// overload (#903).
    ///
    /// `releaseAll` can never reach it (see [#UNATTRIBUTED_SCOPE]), because a caller that presents no
    /// slice identity has no "last consumer", and closing on any one slice's unload would be
    /// use-after-close for every other holder. The only point at which no consumer remains is node
    /// shutdown, so that is the only caller. Same detach-then-close single-remover discipline as
    /// `releaseAll`, so a second call finds nothing and closes nothing.
    ///
    /// It also closes the node's shared pools (#2973): it refuses every later shared acquire with
    /// [ResourceProvisioningError.ProviderClosed], then drains them, closing each pool exactly once.
    public Promise<Unit> closeShared() {
        return releaseScope(UNATTRIBUTED_SCOPE, sharedPools.closeAll());
    }

    /// Releases `scope`'s entries, plus the shared-pool releases the caller already started (`shared`).
    ///
    /// ```tla SharedPools:SP_Release
    /// \* remove(key, cached) then cached.flatMap(close): the per-slice entry is detached once and its close waits.
    /// SP_Release(s) ==
    ///     /\ sliceCache[s] # 0
    ///     /\ sliceCache' = [sliceCache EXCEPT ![s] = 0]
    ///     /\ Capture(sliceCache[s])
    ///     /\ UNCHANGED <<entry, count, closed, poolSt, shared, inflight, closes, caVars, thr, slotSt, slotOf, nAcq,
    ///                    nPools, faults, staleHit, spc>>
    /// ```
    private Promise<Unit> releaseScope(String scope, List<Promise<Unit>> shared) {
        var closeFutures = new ArrayList<Promise<Unit>>(shared);

        for (var entry : new ArrayList<>(promiseCache.entrySet())) {
            var key = entry.getKey();

            if (!scope.equals(key.scope())) {
                continue;
            }

            var cached = entry.getValue();

            if (promiseCache.remove(key, cached)) {
                closeFutures.add(cached.flatMap(this::closeThroughOwningFactory));
            }
        }
        // Not every line of the scope: a close above may already have let the same slice take a pool again.
        sharedHoldings.entrySet()
                      .removeIf(line -> scope.equals(line.getKey().scope()) && !isCurrent(line.getKey(),
                                                                                          line.getValue()));
        if (closeFutures.isEmpty()) {
            return Promise.unitPromise();
        }
        // allOf collects Results rather than short-circuiting, so one resource that fails to close
        // (or one entry holding a failed provision) cannot block the release of the others. It also
        // never fails, so each failed close is logged here or it is not reported at all.
        return Promise.allOf(closeFutures).map(results -> logFailedCloses(scope, results));
    }

    private static Unit logFailedCloses(String scope, List<Result<Unit>> results) {
        results.forEach(result -> result.onFailure(cause -> System.getLogger(SpiResourceProvider.class.getName()).log(System.Logger.Level.WARNING,
                                                                                                                      "Resource close failed while releasing scope " + scope
                                                                                                                     + " — the resource is released from the cache anyway: " + cause.message())));

        return Unit.unit();
    }

    /// Close through the factory that built the resource, with a close that THROWS turned into a
    /// failed promise rather than trusted to the convention.
    ///
    /// THE ONE CLOSE FUNNEL (#2973): per-slice entries, shared pools (their last holder's release and the node-stop
    /// drain) and the unattributed scope all close here, so the demand guard deregisters a pool here and nowhere else.
    ///
    /// `releaseAll` applies this inline through `flatMap` on an already-resolved entry, so an
    /// exception escaping a factory's `close` — or an `AsyncCloseable.close()` the default
    /// dispatch invokes — would exit the release loop with every later entry still unreleased.
    /// Lifting it keeps "one bad resource cannot block the others" true for throws as well as for
    /// failed promises (review of #900, NOTE 2). The default close already absorbs and logs its own
    /// failures; this is the guard for the overrides and the implementors that do not.
    @SuppressWarnings("unchecked")
    private Promise<Unit> closeThroughOwningFactory(Provisioned<?> provisioned) {
        var factory = (ResourceFactory<Object, ?>) provisioned.factory();

        guard.closed(provisioned.poolId());

        return Result.lift(throwable -> closeThrew(provisioned, throwable),
                           () -> factory.close(provisioned.resource()))
                     .fold(Promise::failure, close -> close);
    }

    private static Cause closeThrew(Provisioned<?> provisioned, Throwable throwable) {
        var resourceType = provisioned.resource().getClass().getName();

        System.getLogger(SpiResourceProvider.class.getName()).log(System.Logger.Level.WARNING,
                                                                  "Resource close threw for " + resourceType
                                                                 + " — the resource is released from the cache anyway",
                                                                  throwable);

        return Causes.fromThrowable(throwable);
    }

    @SuppressWarnings("unchecked")
    private <T> Promise<Provisioned<?>> createProvisioned(Class<T> resourceType,
                                                          String configSection,
                                                          Option<ProvisioningContext> contextOpt) {
        var enrichedContext = contextOpt.map(this::enrichWithRuntimeExtensions);

        return option(factories.get(resourceType)).filter(list -> !list.isEmpty())
                     .map(factoryList -> provisionRequired((List<ResourceFactory<T, ?>>)(List<?>) factoryList,
                                                           resourceType,
                                                           configSection,
                                                           enrichedContext))
                     .or(() -> new SliceLoadingFailure.Fatal.ResourceFactoryNotFound(resourceType.getName()).promise());
    }

    /// Layer the node-wide runtime extensions under whatever the caller already supplied.
    ///
    /// Runtime extensions are DEFAULTS, not overrides. A slice that deliberately supplies its own
    /// value for an extension type — the deployed slice's codec as `Serializer`/`Deserializer`,
    /// which is the only codec that knows the application's own record types — must keep it.
    /// Overwriting unconditionally is what made application-typed stream events and distributed
    /// cache entries unencodable (#526). Every other registered extension type is untouched by
    /// this rule: none of them is ever supplied by a caller today, so the guard changes nothing
    /// for them.
    private ProvisioningContext enrichWithRuntimeExtensions(ProvisioningContext context) {
        var enriched = context;

        for (var entry : runtimeExtensions.entrySet()) {
            enriched = addUnlessSupplied(enriched, context, entry);
        }

        return enriched;
    }

    @SuppressWarnings("unchecked")
    private static ProvisioningContext addUnlessSupplied(ProvisioningContext enriched,
                                                         ProvisioningContext supplied,
                                                         Map.Entry<Class<?>, Object> entry) {
        return supplied.hasExtension(entry.getKey())
               ? enriched
               : enriched.withExtension((Class<Object>) entry.getKey(), entry.getValue());
    }

    private <T> Promise<Provisioned<?>> provisionRequired(List<ResourceFactory<T, ?>> factoryList,
                                                          Class<T> resourceType,
                                                          String configSection,
                                                          Option<ProvisioningContext> contextOpt) {
        return healthRequirement(configSection, contextOpt).async()
                                .flatMap(requirement -> loadConfigAndInvoke(factoryList,
                                                                            resourceType,
                                                                            configSection,
                                                                            contextOpt).flatMap(provisioned -> requireChecked(provisioned,
                                                                                                                              configSection,
                                                                                                                              requirement)));
    }

    private <T> Promise<Provisioned<?>> loadConfigAndInvoke(List<ResourceFactory<T, ?>> factoryList,
                                                            Class<T> resourceType,
                                                            String configSection,
                                                            Option<ProvisioningContext> contextOpt) {
        return loadConfig(configSection, factoryList.getFirst(), contextOpt).flatMap(config -> selectAndInvoke(factoryList,
                                                                                                               config,
                                                                                                               resourceType,
                                                                                                               configSection,
                                                                                                               contextOpt));
    }

    /// Select the factory whose `supports()` matches and REMEMBER it alongside the resource.
    ///
    /// The matched factory is the only one entitled to close what it built; `releaseAll` used to
    /// reach for `factoryList.getFirst()` instead, which is a different object whenever several
    /// factories answer for one resource type — exactly the DB case, where async, R2DBC and JDBC
    /// connectors all supply `SqlConnector` and are ordered by priority (#268 R3).
    @SuppressWarnings("unchecked")
    private <T, C> Promise<Provisioned<?>> selectAndInvoke(List<ResourceFactory<T, ?>> factoryList,
                                                           C config,
                                                           Class<T> resourceType,
                                                           String configSection,
                                                           Option<ProvisioningContext> contextOpt) {
        for (var factory : factoryList) {
            var typed = (ResourceFactory<T, C>) factory;

            if (typed.supports(config)) {
                return invokeProvision(typed,
                                       config,
                                       withSection(contextOpt, configSection)).<Provisioned<?>> map(resource -> Provisioned.provisioned(resource,
                                                                                                                                        typed))
                                      .mapError(cause -> classifyProvisionFailure(resourceType, configSection, cause));
            }
        }

        return new SliceLoadingFailure.Fatal.ResourceFactoryNotFound(resourceType.getName()).promise();
    }

    /// The context a PER-SLICE factory is invoked with: the caller's, plus the section it is provisioned for (#280 R27).
    /// The node-shared path (`provideWith`'s `sharedPools.acquire`) calls `provisionBound` with the caller's context
    /// untouched, so a [NodeShareable] factory never learns a section.
    private static Option<ProvisioningContext> withSection(Option<ProvisioningContext> contextOpt,
                                                           String configSection) {
        return contextOpt.map(context -> context.withExtension(ResourceSection.class,
                                                               ResourceSection.resourceSection(configSection)));
    }

    private static <T, C> Promise<T> invokeProvision(ResourceFactory<T, C> factory,
                                                     C config,
                                                     Option<ProvisioningContext> contextOpt) {
        return contextOpt.fold(() -> factory.provision(config), context -> factory.provision(config, context));
    }

    /// Classify a resource-provisioning failure for the slice-loading FSM (spec §6 / decision #7).
    /// A TRANSIENT capacity shortage ({@link ResourceCapacityExhausted}, e.g. `STREAM_MEMORY_EXCEEDED`)
    /// becomes {@link SliceLoadingFailure.Intermittent.ResourceUnavailable} so the deployment FSM
    /// RETRIES with backoff (the pool may clear) and surfaces `DeploymentFailed` only after
    /// MAX_RETRIES — visibly failed, not "deployed but dead". Everything else stays
    /// {@link SliceLoadingFailure.Fatal.ResourceCreationFailed} (permanent, no retry).
    private static SliceLoadingFailure classifyProvisionFailure(Class<?> resourceType,
                                                                String configSection,
                                                                Cause cause) {
        return ResourceCapacityExhausted.isTransientCapacity(cause)
               ? new SliceLoadingFailure.Intermittent.ResourceUnavailable(resourceType.getSimpleName(), cause)
               : new SliceLoadingFailure.Fatal.ResourceCreationFailed(resourceType.getSimpleName(), configSection, cause);
    }

    private <T, C> Promise<C> loadConfig(String section,
                                         ResourceFactory<T, C> factory,
                                         Option<ProvisioningContext> contextOpt) {
        return factory.sectionBinder()
                      .map(binder -> bindOrRefuse(binder, factory, section, contextOpt))
                      .or(() -> loadConfig(section,
                                           factory.configType(),
                                           contextOpt));
    }

    private static <T, C> Promise<C> bindOrRefuse(ResourceFactory.SectionBinder<C> binder,
                                                  ResourceFactory<T, C> factory,
                                                  String section,
                                                  Option<ProvisioningContext> contextOpt) {
        return contextOpt.flatMap(context -> compositeOf(contextOpt).map(composite -> bindSection(binder,
                                                                                                  withoutHealthKey(composite,
                                                                                                                   section),
                                                                                                  section,
                                                                                                  context)))
                         .or(() -> noProviderForSectionBinder(factory, section));
    }

    /// The second intentional exception to #547 (the first is [#topicNameFallback]): the `[json]` section is
    /// provisioned implicitly for every slice with HTTP routes, and the runtime has complete defaults for it, so a
    /// runtime with no slice composite to read it from (a minimal runtime, a slice whose `resources.toml` does not
    /// parse) binds it as absent, the implicit generated codec under default options. Only absence falls back: with
    /// a composite, a present `[json]` is bound strictly and a fault fails provisioning. Every other section binder
    /// keeps the refusal.
    @SuppressWarnings("unchecked")
    private static <T, C> Promise<C> noProviderForSectionBinder(ResourceFactory<T, C> factory, String section) {
        if (factory.configType().equals(JsonSectionConfig.class)) {
            return Promise.success((C) JsonSectionConfig.defaults(section));
        }

        return new SliceLoadingFailure.Fatal.ConfigurationFailed(section,
                                                                 new ResourceProvisioningError.SectionBinderNeedsProvider(factory.resourceType(),
                                                                                                                          section)).promise();
    }

    private static <C> Promise<C> bindSection(ResourceFactory.SectionBinder<C> binder,
                                              ConfigurationProvider composite,
                                              String section,
                                              ProvisioningContext context) {
        return binder.bind(composite, section, context)
                     .mapError(cause -> new SliceLoadingFailure.Fatal.ConfigurationFailed(section, cause))
                     .async();
    }

    /// #1549: a factory's own section binder reads the slice's configuration provider. With no provider in the
    /// context such a factory is REFUSED ([ResourceProvisioningError.SectionBinderNeedsProvider]) — never
    /// handed to the record binder, which would silently default the section.
    private static Option<ConfigurationProvider> compositeOf(Option<ProvisioningContext> contextOpt) {
        return contextOpt.flatMap(context -> context.extension(ConfigurationProvider.class)
                                                    .option());
    }

    @SuppressWarnings("unchecked")
    private <C> Promise<C> loadConfig(String section, Class<C> configType, Option<ProvisioningContext> contextOpt) {
        var loaded = (Result<Object>) resolveConfigLoader(contextOpt).apply(section, configType);

        return topicNameFallback(section, configType, loaded).mapError(cause -> new SliceLoadingFailure.Fatal.ConfigurationFailed(section,
                                                                                                                                  cause))
                                .map(obj -> (C) obj)
                                .async();
    }

    /// Route a typed-topic publisher's address off the manifest-derived topic name (#396): the
    /// `section` passed for a [TopicConfig] resource is the topic name resolved from the single-source
    /// `Topic<T>` constant (the generated factory provisions the publisher by that name), so a missing
    /// resources.toml `[section]` — the author no longer writes `topic_name` — defaults to a topic
    /// named after the section instead of failing slice activation. Non-topic resources are unaffected.
    ///
    /// Only config ABSENCE takes the fallback — [ConfigError.SectionNotFound] (the section is not
    /// in resources.toml) and [ResourceProvisioningError.ConfigServiceNotAvailable] (no config
    /// service at all, e.g. minimal runtimes): in both states there is nothing declared to honor,
    /// and the topic name is derivable, which is the point of #396. A section that EXISTS but
    /// fails binding or validation (the durable-pubsub §3 constraint, inert ephemeral keys, a
    /// mistyped `durability` enum value) must fail activation loudly — recovering it into an
    /// ephemeral default would silently downgrade a declared-durable topic to fire-and-forget
    /// delivery.
    ///
    /// This is the first of two intentional exceptions to #547's "no resource type silently synthesises
    /// configuration" gate (the second, the implicit `[json]` section, is at [#noProviderForSectionBinder]): `TopicConfig` is a single-field record whose value the runtime already
    /// knows independently of `resources.toml` (the topic name), so there is nothing to synthesise —
    /// declaring it here, by design, rather than removing it, is #547's Gap-1 resolution. It also
    /// means `ConfigSectionPreflightValidator`'s deploy-time pre-flight does not REQUIRE a topic section to exist;
    /// only generic [SliceTopology.ResourceDep] resources are gated on presence. A topic section that does exist is
    /// bound through this same binder at deploy (`TopicSectionPreflight`, #811), so its refusal comes at deploy.
    private static Result<Object> topicNameFallback(String section, Class<?> configType, Result<Object> loaded) {
        return configType.equals(TopicConfig.class)
               ? loaded.fold(cause -> recoverAbsentTopicConfig(section, cause), Result::success)
               : loaded;
    }

    private static Result<Object> recoverAbsentTopicConfig(String section, Cause cause) {
        return switch (cause) {
            case ConfigError.SectionNotFound _, ResourceProvisioningError.ConfigServiceNotAvailable _ -> Result.success(new TopicConfig(section));
            default -> cause.result();
        };
    }

    /// Resolve the configuration loader for this provisioning call.
    ///
    /// When the provided context carries a `ConfigurationProvider` extension, the per-call
    /// slice-composite is used (wrapped in `ProviderBasedConfigService` for section binding).
    /// Otherwise the loader falls back to the constructor-supplied `configLoader` (typically
    /// the global `ConfigService.instance()` singleton).
    private Fn2<Result<?>, String, Class<?>> resolveConfigLoader(Option<ProvisioningContext> contextOpt) {
        return contextOpt.flatMap(SpiResourceProvider::extractCompositeLoader)
                         .or(configLoader);
    }

    private static Option<Fn2<Result<?>, String, Class<?>>> extractCompositeLoader(ProvisioningContext context) {
        return context.extension(ConfigurationProvider.class)
                      .option()
                      .map(SpiResourceProvider::loaderFromComposite);
    }

    private static Fn2<Result<?>, String, Class<?>> loaderFromComposite(ConfigurationProvider composite) {
        return (section, configClass) -> refuseMisplacedPoolScope(composite, section, configClass).flatMap(_ -> bindRecord(composite,
                                                                                                                           section,
                                                                                                                           configClass));
    }

    private static Result<?> bindRecord(ConfigurationProvider composite, String section, Class<?> configClass) {
        return ProviderBasedConfigService.providerBasedConfigService(withoutHealthKey(composite, section)).config(section,
                                                                                                                  configClass);
    }

    /// The key `health` is this provider's own, so a binder that refuses unknown keys must not see it.
    private static ConfigurationProvider withoutHealthKey(ConfigurationProvider composite, String section) {
        return KeyHidingConfigProvider.keyHidingConfigProvider(HealthRequirement.keyOf(section)::equals, composite);
    }

    private static Result<Unit> refuseMisplacedPoolScope(ConfigurationProvider composite,
                                                         String section,
                                                         Class<?> configClass) {
        return DatabaseConnectorConfig.class.equals(configClass)
               ? MisplacedPoolScope.refuseMisplacedPoolScope(composite, section).flatMap(_ -> RemovedDatasourceKeys.refuseRemovedKeys(composite,
                                                                                                                                      section))
               : Result.unitResult();
    }

    /// Identity of a cached resource. `scope` is the provisioning slice's id, or
    /// [#UNATTRIBUTED_SCOPE] for the context-free overload — see [#provideShared] for why the
    /// slice dimension is required rather than optional.
    private record CacheKey(Class<?> resourceType, String configSection, String scope) {}

    /// A provisioned resource together with the factory that actually built it, so the release
    /// path closes through the SAME factory rather than guessing at the head of the priority list.
    ///
    /// `poolId` is a fresh identity per provisioning, so the demand guard can deregister exactly the pool being closed
    /// (#2973). `resource` is always the underlying instance, never a holder's view.
    ///
    /// `requirement` is what the one holder of a PER-SLICE resource asks for. For a shared pool it stays at the default and
    /// is not read: there every holder has its own, in `sharedHoldings`.
    ///
    /// `check` belongs to the resource and not to a copy of this record, so every copy carries the same one.
    record Provisioned<T>(T resource,
                          ResourceFactory<T, ?> factory,
                          Object poolId,
                          HealthRequirement requirement,
                          SharedCheck check) {
        static <T> Provisioned<T> provisioned(T resource, ResourceFactory<T, ?> factory) {
            return new Provisioned<>(resource, factory, new Object(), HealthRequirement.WARN, SharedCheck.sharedCheck());
        }

        Provisioned<T> withRequirement(HealthRequirement asked) {
            return new Provisioned<>(resource, factory, poolId, asked, check);
        }
    }

    /// One slice's use of a shared pool through one section; a slice may name the same pool by two sections.
    private record SharedHolding(Object poolKey, String configSection, String scope) {
        static SharedHolding sharedHolding(Object poolKey, String configSection, String scope) {
            return new SharedHolding(poolKey, configSection, scope);
        }

        boolean samePoolAndScope(SharedHolding other) {
            return poolKey.equals(other.poolKey) && scope.equals(other.scope);
        }

        /// The slot by which the scope holds the pool now.
        Option<Promise<?>> slotIn(SharedPools.SharedEntry entry) {
            return option(entry.holders().get(scope));
        }

        /// Compares identities: every holding has a slot of its own.
        boolean holds(SharedPools.SharedEntry entry, HoldingLine line) {
            return entry.holders()
                        .get(scope) == line.slot();
        }

        ResourceHolder toHolder(HealthRequirement requirement) {
            return ResourceHolder.resourceHolder(scope, configSection, requirement);
        }
    }

    /// What one holding asks for. `slot` is the promise [SharedPools] makes for each holding, so it tells this holding from
    /// an earlier or a later one of the same slice.
    private record HoldingLine(HealthRequirement requirement, Promise<?> slot) {
        static HoldingLine holdingLine(HealthRequirement requirement, Promise<?> slot) {
            return new HoldingLine(requirement, slot);
        }
    }

    /// A line one provide wrote, with the line of an earlier provide of the same section it took the place of. One provide
    /// may fail where the earlier one succeeded, when the section's requirement changed in between.
    private record WrittenLine(HoldingLine line, Option<HoldingLine> replaced) {
        static WrittenLine writtenLine(HoldingLine line, Option<HoldingLine> replaced) {
            return new WrittenLine(line,
                                   replaced.filter(before -> before.slot() == line.slot()));
        }

        /// Does nothing when another provide has changed the line since.
        boolean takeBack(Map<SharedHolding, HoldingLine> lines, SharedHolding holding) {
            return replaced.map(before -> lines.replace(holding, line, before))
                           .or(() -> lines.remove(holding, line));
        }
    }
}
