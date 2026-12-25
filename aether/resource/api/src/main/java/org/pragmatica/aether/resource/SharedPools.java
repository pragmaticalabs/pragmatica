// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.resource;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import org.pragmatica.aether.resource.SpiResourceProvider.Provisioned;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Functions.Fn0;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.NullReturn;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;

import static org.pragmatica.lang.Option.option;
import static org.pragmatica.lang.Promise.promise;


/// The node's shared pools (#2973): one entry per share key, holding the pool and its holders in ONE value.
///
/// **Every transition is one `ConcurrentHashMap.compute` on the key**, so per key they are totally ordered, and no
/// second structure sits beside the map (the #900 SF-2 shape). Inside `compute` the code only allocates unresolved
/// promises and copies an immutable holder map: it runs no factory code, neither `provision` nor `view`, so a factory or
/// a view that re-enters the provider cannot hit `Recursive update`.
///
/// - **acquire** adds the slice as a holder (a keyed set: the same slice acquiring twice counts once and receives the
///   same view). The thread that inserts the entry provisions the pool after `compute` returns; the thread that adds a
///   holder resolves that holder's view slot.
/// - **release** removes one holder. The mapping function captures the entry it removes when no holder remains, and only
///   a captured entry is closed: a `null` from `compute` also means "the key was absent", so it is never read as "I am
///   the closer". Each pool is therefore closed exactly once, by the release that removed its last holder.
/// - **closeAll** (node stop) sets `closed` first, so every later acquire refuses inside `compute`, then drains the map
///   with the same capture.
///
/// Guarantee and limit: a slice that holds a pool never has it closed by another slice's release. When an acquire races
/// the last holder's release and the release runs first, the old pool closes and the acquire opens a new one; the two
/// overlap briefly on the server.
final class SharedPools {
    private static final System.Logger LOG = System.getLogger(SharedPools.class.getName());

    /// The pool (resolved by the provisioning holder) and each holder's view slot. `holders` is immutable and replaced
    /// on every transition. `Provisioned` holds the underlying pool, never a view, so the close reaches the pool.
    record SharedEntry(Promise<Provisioned<?>> pool, Map<String, Promise<?>> holders, String label) {
        SharedEntry with(String scope, Promise<?> slot) {
            var next = new HashMap<>(holders);

            next.put(scope, slot);

            return new SharedEntry(pool, Map.copyOf(next), label);
        }

        /// The entry without `scope`, or `null` when no holder would remain (`compute` removes the key then).
        @NullReturn
        SharedEntry without(String scope) {
            var next = new HashMap<>(holders);

            next.remove(scope);

            return next.isEmpty()
                   ? null
                   : new SharedEntry(pool, Map.copyOf(next), label);
        }
    }

    /// What one `acquire` transition decided, written only by its own mapping function.
    private static final class Admission {
        private boolean refused;
        private boolean created;
        private boolean newHolder;
        private SharedEntry entry;
        private Promise<?> slot;
    }

    /// What one release transition captured, written only by its own mapping function.
    private static final class Departure {
        private SharedEntry removed;
        private int remaining;
        private boolean wasHolder;
        /// A release's claim on `closeAll`'s wait, registered before the removing `compute` (see [#departing]); absent for
        /// a drain, whose closes `closeAll` collects itself.
        private Promise<Unit> pending;
    }

    private final Map<Object, SharedEntry> entries = new ConcurrentHashMap<>();
    private final AtomicBoolean closed = new AtomicBoolean();
    /// Every release or close in flight, whoever started it: `closeAll` must not report node stop done while a release is
    /// between removing its pool and finishing the close. A release registers its claim BEFORE its removing `compute`,
    /// so there is no moment when the pool has left the map and no claim stands for it; the claim leaves the set when the
    /// release settles (its close completed, or nothing was captured).
    private final Set<Promise<Unit>> pendingCloses = ConcurrentHashMap.newKeySet();
    private final Fn1<Promise<Unit>, Provisioned<?>> closer;
    private volatile Option<TraceSink> trace = Option.none();

    private SharedPools(Fn1<Promise<Unit>, Provisioned<?>> closer) {
        this.closer = closer;
    }

    /// `closer` is the provider's one close funnel, shared with the per-slice path.
    static SharedPools sharedPools(Fn1<Promise<Unit>, Provisioned<?>> closer) {
        return new SharedPools(closer);
    }

    /// Test-only trace hook for TLA+ trace validation (`tools/tla/trace.py`, spec `SharedPools`): absent in production,
    /// where no event is built and no lock is taken. When set, each atomic region runs and records its event under the
    /// sink's monitor, taken inside any bin lock the region already holds (bin, then sink: the only order), so the
    /// recorded sequence is a linearization of the regions. Event names are the spec's action names; an empty event
    /// records nothing.
    interface TraceSink {
        Unit event(Object... event);
    }

    Unit traceTo(TraceSink sink) {
        trace = Option.some(sink);

        return Unit.unit();
    }

    private <R> R region(Fn0<R> body, Fn1<Object[], R> event) {
        return trace.fold(body::apply, sink -> recorded(sink, body, event));
    }

    private static <R> R recorded(TraceSink sink, Fn0<R> body, Fn1<Object[], R> event) {
        synchronized (sink) {
            var result = body.apply();

            sink.event(event.apply(result));

            return result;
        }
    }

    private Unit note(Object... event) {
        return region(Unit::unit, _ -> event);
    }

    private static Object[] admitEvent(String scope, Object key, Admission admission) {
        return new Object[]{"Acq_Admit", scope, key, outcome(admission), admission.created
                                                                         ? admission.entry.pool()
                                                                         : ""};
    }

    private static String outcome(Admission admission) {
        return admission.refused
               ? "refused"
               : admission.created
                 ? "insert"
                 : admission.newHolder
                   ? "add"
                   : "join";
    }

    private static String captured(Departure departure, String yes, String no) {
        return option(departure.removed).map(_ -> yes)
                     .or(no);
    }

    private static Object[] postDrainEvent(String scope, Object key, Departure late) {
        return new Object[]{"Acq_Post", scope, key, captured(late, "drained", "nodrain")};
    }

    private static Object[] drainEvent(Object key, Departure departure) {
        return new Object[]{"CA_Drain", key, captured(departure, "captured", "empty")};
    }

    /// Adds `scope` as a holder of the pool under `key` and yields that holder's view. `provision` runs only when this
    /// call inserted the entry, after `compute` returned.
    <T> Promise<T> acquire(Object key,
                           String scope,
                           NodeShareable<T, ?> shareable,
                           Fn0<Promise<Provisioned<?>>> provision,
                           String label) {
        var admission = new Admission();

        entries.compute(key,
                        (_, current) -> region(() -> admit(current, scope, label, admission),
                                               _ -> admitEvent(scope, key, admission)));
        if (admission.refused) {
            return ResourceProvisioningError.ProviderClosed.INSTANCE.promise();
        }

        return closedAfterAdmission(key, scope)
               ? refuseAfterAdmission(key, scope, admission)
               : admitted(key, scope, shareable, provision, label, admission);
    }

    /// The acquire path after a transition that no node stop overtook: wires the eviction and the holder's slot, and
    /// provisions when this call created the entry.
    ///
    /// ```tla SharedPools:Acq_Provision
    /// \* Contained (`Promise.unitPromise().flatMap(_ -> provision.apply())`): a factory that throws synchronously fails
    /// \* the pool like an asynchronous failure (Resolve's failure branch), so it is evicted instead of wedging the key.
    /// \* Without the fix "contained" (336dca8f30, v2978a F1) `provision.apply()` was called directly, and a factory
    /// \* that throws left the pool pending for good: that fault branch consumes the budget and never resolves.
    /// Acq_Provision(t) ==
    ///     /\ pc[t] = "provision"
    ///     /\ pc' = [pc EXCEPT ![t] = "wait"]
    ///     /\ \/ /\ inflight' = inflight \cup {tpool[t]}
    ///           /\ UNCHANGED faults
    ///        \/ /\ ~Fix("contained")
    ///           /\ faults < MaxFaults
    ///           /\ faults' = faults + 1
    ///           /\ UNCHANGED inflight
    ///     /\ UNCHANGED <<entry, count, closed, poolSt, shared, closing, captures, closes, caVars, created, newHolder,
    ///                    tslot, tpool, sawClosed, afterClosedHit, slotSt, slotOf, nAcq, nPools, staleHit, sliceCache,
    ///                    spc>>
    /// ```
    @SuppressWarnings("unchecked")
    private <T> Promise<T> admitted(Object key,
                                    String scope,
                                    NodeShareable<T, ?> shareable,
                                    Fn0<Promise<Provisioned<?>>> provision,
                                    String label,
                                    Admission admission) {
        var pool = admission.entry.pool();
        var slot = (Promise<T>) admission.slot;
        // The eviction is a DEPENDENT transform registered ahead of this holder's slot, so a caller observing the
        // failure finds the entry already gone and a retry provisions afresh (the SF-1 rule, as on the per-slice path).
        // Attached after `compute` returned: an already-failed pool applies it synchronously, and a `compute` inside a
        // `compute` throws `Recursive update`.
        var evicting = pool.withFailure(_ -> evictFailed(key, pool));
        var attached = admission.newHolder
                       ? evicting.withResult(result -> fillSlot(slot, result, shareable, key, scope))
                       : evicting;

        logAdmission(admission, label, scope);
        if (admission.created) {
            provisionUnlessStopped(pool, provision, label, scope, key);
        }

        return attached.flatMap(_ -> slot);
    }

    /// Opens the pool this call inserted, unless node stop began since the admission check: then the pool is resolved with
    /// `ProviderClosed` instead, so nothing is provisioned only to be closed by the drain. The skip is an optimisation
    /// that no invariant detects the removal of: with it removed, [#fillSlot] still refuses through [#unlessStopped] and
    /// the drain still closes the pool exactly once (the flag is a final `AtomicBoolean`, no seam reads it between the
    /// check and the factory call). It is modelled all the same (`Acq_Skip`), so the recorded run of a skip is a
    /// behaviour of the spec. Contained: a factory that
    /// throws synchronously fails the pool (and is evicted) instead of leaving the placeholder unresolved, which would
    /// wedge the key and every release waiting on it.
    private Promise<Provisioned<?>> provisionUnlessStopped(Promise<Provisioned<?>> pool,
                                                           Fn0<Promise<Provisioned<?>>> provision,
                                                           String label,
                                                           String scope,
                                                           Object key) {
        return stoppedBeforeProvision(scope, key)
               ? pool.resolve(ResourceProvisioningError.ProviderClosed.INSTANCE.<Provisioned<?>> result())
               : Promise.unitPromise()
                        .flatMap(_ -> provisioning(provision, scope, key))
                        .onSuccess(_ -> LOG.log(System.Logger.Level.INFO, "opened shared pool {0} for {1}", label, scope))
                        .onResult(result -> resolved(pool, result));
    }

    /// The re-read of `closed` that gates provisioning. A clear flag records nothing: the factory call that follows is
    /// `Acq_Provision`, which the spec takes whatever `closed` says (the read and the call are not one step). A set flag
    /// is `Acq_Skip`, recorded at the read; the resolve follows at once, outside the region, and the eviction it triggers
    /// is its own recorded step (`Evict`, inside the bin lock), so a drain that captures the entry in between is a
    /// behaviour of the spec.
    ///
    /// ```tla SharedPools:Acq_Skip
    /// \* The node stop began before the pool this thread created was opened: the pool is resolved with ProviderClosed
    /// \* and the factory is never called. The eviction the failure triggers is the separate step Evict. No fault is
    /// \* consumed: the failure is the code's own, not the factory's.
    /// Acq_Skip(t) ==
    ///     LET p == tpool[t]
    ///     IN /\ pc[t] = "provision"
    ///        /\ closed
    ///        /\ pc' = [pc EXCEPT ![t] = "wait"]
    ///        /\ poolSt' = [poolSt EXCEPT ![p] = "failed"]
    ///        /\ UNCHANGED <<entry, count, closed, shared, inflight, closing, captures, closes, caVars, created, newHolder,
    ///                       tslot, tpool, sawClosed, afterClosedHit, slotSt, slotOf, nAcq, nPools, faults, staleHit,
    ///                       sliceCache, spc>>
    /// ```
    private boolean stoppedBeforeProvision(String scope, Object key) {
        return region(closed::get, seen -> skipEvent(scope, key, seen));
    }

    private static Object[] skipEvent(String scope, Object key, boolean stopped) {
        return stopped
               ? new Object[]{"Acq_Skip", scope, key}
               : new Object[0];
    }

    private Promise<Provisioned<?>> provisioning(Fn0<Promise<Provisioned<?>>> provision, String scope, Object key) {
        note("Acq_Provision", scope, key);

        return provision.apply();
    }

    private Promise<Provisioned<?>> resolved(Promise<Provisioned<?>> pool, Result<Provisioned<?>> result) {
        note("Resolve",
             pool,
             result.isSuccess()
             ? "open"
             : "failed");

        return pool.resolve(result);
    }

    /// The re-read of `closed` right after the admission `compute` returned (the first half of `Acq_Post`; the drain in
    /// [#refuseAfterAdmission] is the second).
    private boolean closedAfterAdmission(Object key, String scope) {
        return region(closed::get,
                      seen -> seen
                              ? new Object[0]
                              : new Object[]{"Acq_Post", scope, key, "nodrain"});
    }

    /// Store-then-load against `closeAll`'s flag; three cases, by where the acquirer's flag read falls.
    /// 1. The flag is already visible after the admission (this method): the acquirer fails with `ProviderClosed`, never
    ///    a view. When this call created the entry, its pool is resolved with `ProviderClosed` instead of being
    ///    provisioned, so the drain's close completes on a failed pool; holders that joined the entry meanwhile fail with
    ///    the same cause.
    /// 2. The flag is not yet visible, but the drain sees the insert: the drain registers its close on the pool before
    ///    this acquirer registers its holder slot, so the close runs first. [#fillSlot] re-reads the flag AFTER making the
    ///    view, which is always set before the drain registers anything, and fails the slot with `ProviderClosed`
    ///    instead of handing out a view of a pool the drain has closed.
    /// 3. The flag is set after the view was issued: the holder was served from an open pool, which node stop closes.
    ///
    /// ```tla SharedPools:Acq_Post
    /// \* Runs after the admission compute returned: re-reads `closed` and, when set, fails with ProviderClosed: a pool
    /// \* this thread created is resolved with that failure instead of being provisioned, and the key is drained
    /// \* through the same capture as closeAll. The ghost sawClosed records a read of closed that still yields a view.
    /// \* Without the fix "ruling" (adb7a765da, v2978c F3) the drain ran but the acquire went on to a view; without
    /// \* "postdrain" as well (336dca8f30, v2978a F2) there was no re-read at all.
    /// Acq_Post(t) ==
    ///     LET k == t[2]
    ///         e == entry[k]
    ///         fail == Fix("ruling") /\ Fix("postdrain") /\ closed
    ///     IN /\ pc[t] = "post"
    ///        /\ sawClosed' = [sawClosed EXCEPT ![t] = closed /\ ~fail]
    ///        /\ IF Fix("postdrain") /\ closed /\ e.pool # 0
    ///           THEN /\ entry' = [entry EXCEPT ![k] = NoEntry]
    ///                /\ count' = [count EXCEPT ![k] = @ - 1]
    ///                /\ Capture(e.pool)
    ///           ELSE UNCHANGED <<entry, count, captures, closing>>
    ///        /\ IF fail
    ///           THEN /\ poolSt' = IF created[t] THEN [poolSt EXCEPT ![tpool[t]] = "failed"] ELSE poolSt
    ///                /\ slotSt' = IF newHolder[t] THEN [slotSt EXCEPT ![tslot[t]] = "failed"] ELSE slotSt
    ///                /\ pc' = [pc EXCEPT ![t] = "idle"]
    ///                /\ created' = [created EXCEPT ![t] = FALSE]
    ///                /\ newHolder' = [newHolder EXCEPT ![t] = FALSE]
    ///                /\ tslot' = [tslot EXCEPT ![t] = 0]
    ///                /\ tpool' = [tpool EXCEPT ![t] = 0]
    ///           ELSE /\ pc' = [pc EXCEPT ![t] = IF created[t] THEN "provision" ELSE "wait"]
    ///                /\ UNCHANGED <<poolSt, slotSt, created, newHolder, tslot, tpool>>
    ///        /\ UNCHANGED <<closed, shared, inflight, closes, caVars, afterClosedHit, slotOf, nAcq, nPools, faults,
    ///                       staleHit, sliceCache, spc>>
    /// ```
    private <T> Promise<T> refuseAfterAdmission(Object key, String scope, Admission admission) {
        var late = departing();
        var refusal = ResourceProvisioningError.ProviderClosed.INSTANCE;

        if (admission.created) {
            admission.entry.pool().resolve(refusal.<Provisioned<?>> result());
        }

        entries.compute(key, (_, current) -> region(() -> drain(current, late), _ -> postDrainEvent(scope, key, late)));
        option(late.removed).onPresent(removed -> close(removed).onResult(late.pending::resolve))
              .onEmpty(() -> late.pending.succeed(Unit.unit()));

        return refusal.promise();
    }

    /// The `compute` mapping function: refuses after node stop (keeping whatever is there, absent included), inserts
    /// the entry when absent, otherwise joins it.
    ///
    /// ```tla SharedPools:Acq_Admit
    /// \* One compute on the key: refuse after node stop, insert (this thread provisions), re-join, or join.
    /// Acq_Admit(t) ==
    ///     LET s == t[1]
    ///         k == t[2]
    ///         e == entry[k]
    ///         sl == nAcq + 1
    ///         p == nPools + 1
    ///     IN /\ pc[t] = "idle"
    ///        /\ nAcq < MaxAcquires
    ///        /\ nAcq' = nAcq + 1
    ///        /\ sawClosed' = [sawClosed EXCEPT ![t] = FALSE]
    ///        /\ IF closed
    ///           THEN /\ UNCHANGED pc
    ///                /\ UNCHANGED <<entry, poolSt, shared, nPools, slotSt, slotOf, created, newHolder, tslot, tpool>>
    ///           ELSE IF e.pool = 0
    ///           THEN /\ nPools < MaxPools
    ///                /\ entry' = [entry EXCEPT ![k] = [pool |-> p, holders |-> [NoHolders EXCEPT ![s] = sl]]]
    ///                /\ poolSt' = [poolSt EXCEPT ![p] = "pending"]
    ///                /\ shared' = shared \cup {p}
    ///                /\ nPools' = p
    ///                /\ slotSt' = [slotSt EXCEPT ![sl] = "pending"]
    ///                /\ slotOf' = [slotOf EXCEPT ![sl] = t]
    ///                /\ created' = [created EXCEPT ![t] = TRUE]
    ///                /\ newHolder' = [newHolder EXCEPT ![t] = TRUE]
    ///                /\ tslot' = [tslot EXCEPT ![t] = sl]
    ///                /\ tpool' = [tpool EXCEPT ![t] = p]
    ///                /\ pc' = [pc EXCEPT ![t] = "admitted"]
    ///           ELSE IF e.holders[s] # 0
    ///           THEN /\ created' = [created EXCEPT ![t] = FALSE]
    ///                /\ newHolder' = [newHolder EXCEPT ![t] = FALSE]
    ///                /\ tslot' = [tslot EXCEPT ![t] = e.holders[s]]
    ///                /\ tpool' = [tpool EXCEPT ![t] = e.pool]
    ///                /\ pc' = [pc EXCEPT ![t] = "post"]
    ///                /\ UNCHANGED <<entry, poolSt, shared, nPools, slotSt, slotOf>>
    ///           ELSE /\ entry' = [entry EXCEPT ![k].holders[s] = sl]
    ///                /\ slotSt' = [slotSt EXCEPT ![sl] = "pending"]
    ///                /\ slotOf' = [slotOf EXCEPT ![sl] = t]
    ///                /\ created' = [created EXCEPT ![t] = FALSE]
    ///                /\ newHolder' = [newHolder EXCEPT ![t] = TRUE]
    ///                /\ tslot' = [tslot EXCEPT ![t] = sl]
    ///                /\ tpool' = [tpool EXCEPT ![t] = e.pool]
    ///                /\ pc' = [pc EXCEPT ![t] = "post"]
    ///                /\ UNCHANGED <<poolSt, shared, nPools>>
    ///        /\ UNCHANGED <<count, closed, inflight, closing, captures, closes, caVars, faults, staleHit, sliceCache, spc,
    ///                       afterClosedHit>>
    /// ```
    @NullReturn
    private SharedEntry admit(SharedEntry current, String scope, String label, Admission admission) {
        if (closed.get()) {
            admission.refused = true;

            return current;
        }

        return option(current).fold(() -> inserted(scope, label, admission),
                                    present -> joined(present, scope, admission));
    }

    private static SharedEntry inserted(String scope, String label, Admission admission) {
        var slot = promise();

        admission.created = true;
        admission.newHolder = true;
        admission.slot = slot;
        admission.entry = new SharedEntry(promise(), Map.of(scope, slot), label);

        return admission.entry;
    }

    private static SharedEntry joined(SharedEntry current, String scope, Admission admission) {
        if (current.holders().containsKey(scope)) {
            admission.slot = current.holders().get(scope);
            admission.entry = current;

            return current;
        }

        var slot = promise();

        admission.newHolder = true;
        admission.slot = slot;
        admission.entry = current.with(scope, slot);

        return admission.entry;
    }

    /// Resolves the slot of the holder this thread added: the view on success, the pool's failure otherwise, and
    /// `ProviderClosed` once node stop began before the view was made (see [#unlessStopped]). It runs as
    /// a dependent of the pool, which is after `compute` returned, so outside the bin lock.
    ///
    /// ```tla SharedPools:Acq_Fill
    /// \* The holder's slot resolves from the pool: the view on success, the failure otherwise, and (guard "stopguard",
    /// \* [#unlessStopped]) the failure when node stop began, read after the view was made. A re-joining holder receives
    /// \* its existing slot. The ghost records a view of a pool that node stop closed (flag set, so the guard refuses it
    /// \* when present), alongside a view after the post-admission read saw closed.
    /// Acq_Fill(t) ==
    ///     LET p == tpool[t]
    ///         sl == tslot[t]
    ///         view == ~SlotFails(t)
    ///     IN /\ pc[t] = "wait"
    ///        /\ IF newHolder[t]
    ///           THEN /\ poolSt[p] \in {"open", "failed", "closed"}
    ///                /\ slotSt' = [slotSt EXCEPT ![sl] = IF SlotFails(t) THEN "failed" ELSE "view"]
    ///           ELSE /\ slotSt[sl] # "pending"
    ///                /\ UNCHANGED slotSt
    ///        /\ afterClosedHit' = (afterClosedHit \/ (view /\ (sawClosed[t] \/ (newHolder[t] /\ closed /\ poolSt[p] = "closed"))))
    ///        /\ pc' = [pc EXCEPT ![t] = "idle"]
    ///        /\ created' = [created EXCEPT ![t] = FALSE]
    ///        /\ newHolder' = [newHolder EXCEPT ![t] = FALSE]
    ///        /\ tslot' = [tslot EXCEPT ![t] = 0]
    ///        /\ tpool' = [tpool EXCEPT ![t] = 0]
    ///        /\ sawClosed' = [sawClosed EXCEPT ![t] = FALSE]
    ///        /\ UNCHANGED <<entry, count, closed, poolSt, shared, inflight, closing, captures, closes, caVars,
    ///                       slotOf, nAcq, nPools, faults, staleHit, sliceCache, spc>>
    /// ```
    @SuppressWarnings("unchecked")
    private <T> Promise<T> fillSlot(Promise<T> slot,
                                    Result<Provisioned<?>> result,
                                    NodeShareable<T, ?> shareable,
                                    Object key,
                                    String scope) {
        return slot.resolve(result.fold(cause -> failedFill(cause, key, scope),
                                        provisioned -> unlessStopped(shareable.view((T) provisioned.resource(),
                                                                                    () -> releaseSlot(key, scope, slot)),
                                                                     key,
                                                                     scope)));
    }

    private <T> Result<T> failedFill(Cause cause, Object key, String scope) {
        note("Acq_Fill", scope, key, "failed");

        return cause.result();
    }

    /// Hands the view out only if node stop had not begun when this check runs, after the view was made. The flag is set
    /// before the drain registers or runs any close, so a flag still clear here means the drain's close had not run yet;
    /// a flag already set means the pool may be closed, and the view is discarded, never handed out. The read is the
    /// `Acq_Fill` step of a successful pool, recorded with its final outcome: "failed" when the flag was set, so the
    /// trace never says "view" for a slot this guard refused. Scope: node stop
    /// only. A holder's own release racing its provisioning can still close the pool before the view is made (#3178).
    private <T> Result<T> unlessStopped(T view, Object key, String scope) {
        return region(closed::get, stopped -> fillEvent(scope, key, stopped))
               ? ResourceProvisioningError.ProviderClosed.INSTANCE.<T> result()
               : Result.success(view);
    }

    private static Object[] fillEvent(String scope, Object key, boolean stopped) {
        return new Object[]{"Acq_Fill", scope, key, stopped
                                                    ? "failed"
                                                    : "view"};
    }

    /// A failed pool was never opened, so it has nothing to close. Its holders all receive the failure, and the next
    /// acquire opens a fresh pool. Conditional on identity, so it can never evict a newer entry.
    ///
    /// ```tla SharedPools:Resolve
    /// \* The provision promise resolves (environment: the factory). On failure the eviction dependent removes the entry
    /// \* that still holds this pool (conditional on identity); the per-slice path's `withFailure` eviction likewise.
    /// Resolve(p) ==
    ///     /\ p \in inflight
    ///     /\ inflight' = inflight \ {p}
    ///     /\ \/ /\ poolSt' = [poolSt EXCEPT ![p] = "open"]
    ///           /\ UNCHANGED <<entry, count, faults, sliceCache>>
    ///        \/ /\ faults < MaxFaults
    ///           /\ faults' = faults + 1
    ///           /\ poolSt' = [poolSt EXCEPT ![p] = "failed"]
    ///           /\ entry' = [k \in Keys |-> IF entry[k].pool = p THEN NoEntry ELSE entry[k]]
    ///           /\ count' = [k \in Keys |-> IF entry[k].pool = p THEN count[k] - 1 ELSE count[k]]
    ///           /\ sliceCache' = [s \in Scopes |-> IF sliceCache[s] = p THEN 0 ELSE sliceCache[s]]
    ///     /\ UNCHANGED <<closed, shared, closing, captures, closes, caVars, thr, slotSt, slotOf, nAcq, nPools,
    ///                    staleHit, spc>>
    /// ```
    private Unit evictFailed(Object key, Promise<Provisioned<?>> failed) {
        entries.compute(key,
                        (_, current) -> region(() -> unlessFailed(current, failed), _ -> evictEvent(current, failed)));

        return Unit.unit();
    }

    /// `null` (the `compute` contract for "remove") when `current` holds the failed pool; otherwise `current` unchanged.
    /// The step is recorded only when it removes: the entry it finds gone (a drain took it first) or replaced is no step.
    ///
    /// ```tla SharedPools:Evict
    /// \* The eviction dependent of a failed pool: the compute removes the entry that still holds it (by identity). A
    /// \* failure Resolve already evicted leaves nothing to remove here, which is a stutter; Acq_Skip's failure leaves the
    /// \* entry for this step.
    /// Evict(p) ==
    ///     /\ poolSt[p] = "failed"
    ///     /\ entry' = [k \in Keys |-> IF entry[k].pool = p THEN NoEntry ELSE entry[k]]
    ///     /\ count' = [k \in Keys |-> IF entry[k].pool = p THEN count[k] - 1 ELSE count[k]]
    ///     /\ UNCHANGED <<poolSt, closed, shared, inflight, closing, captures, closes, caVars, thr, slotSt, slotOf, nAcq,
    ///                    nPools, faults, staleHit, sliceCache, spc>>
    /// ```
    @NullReturn
    private static SharedEntry unlessFailed(SharedEntry current, Promise<Provisioned<?>> failed) {
        return option(current).filter(entry -> entry.pool() != failed)
                     .or((SharedEntry) null);
    }

    private static Object[] evictEvent(SharedEntry current, Promise<Provisioned<?>> failed) {
        return option(current).filter(entry -> entry.pool() == failed)
                     .map(_ -> new Object[]{"Evict", failed})
                     .or(new Object[0]);
    }

    /// Removes `scope` as a holder of `key`; closes the pool when this removed the last holder. Idempotent: a scope that
    /// is not a holder, or a key that is absent, changes nothing and closes nothing.
    Promise<Unit> release(Object key, String scope) {
        var departure = departing();

        entries.compute(key, (_, current) -> depart(current, scope, departure));

        return closeIfCaptured(departure, scope);
    }

    /// Release bound to the holding a view was issued for: a no-op when `scope` now holds a different slot (the view
    /// outlived its holding and the scope re-acquired) or no longer holds the key at all.
    Promise<Unit> releaseSlot(Object key, String scope, Promise<?> slot) {
        var departure = departing();

        entries.compute(key, (_, current) -> departIfHolding(current, scope, slot, departure));

        return closeIfCaptured(departure, scope);
    }

    /// The `compute` mapping function of a view's release: leaves only when `scope` still holds `slot`.
    ///
    /// ```tla SharedPools:ViewStop
    /// \* The view's stop runs releaseSlot(key, scope, slot): it leaves only the holding it was issued for. The ghost
    /// \* staleHit records a stop that changed a holding other than its own (implementation-independent). Without the
    /// \* fix "slotbound" (336dca8f30, v2978a F3) the stop ran release(key, scope): bound to the scope, not the holding.
    /// ViewStop(sl) ==
    ///     LET s == slotOf[sl][1]
    ///         k == slotOf[sl][2]
    ///     IN /\ slotSt[sl] = "view"
    ///        /\ slotSt' = [slotSt EXCEPT ![sl] = "stopped"]
    ///        /\ IF IF Fix("slotbound") THEN entry[k].holders[s] = sl ELSE entry[k].holders[s] # 0
    ///           THEN Leave(k, s)
    ///           ELSE UNCHANGED <<entry, count, captures, closing>>
    ///        /\ staleHit' = (staleHit \/ (entry[k].holders[s] # sl /\ entry'[k].holders[s] # entry[k].holders[s]))
    ///        /\ UNCHANGED <<closed, poolSt, shared, inflight, closes, caVars, thr, slotOf, nAcq, nPools, faults,
    ///                       sliceCache, spc>>
    /// ```
    @NullReturn
    private static SharedEntry departIfHolding(SharedEntry current,
                                               String scope,
                                               Promise<?> slot,
                                               Departure departure) {
        return option(current).filter(entry -> entry.holders()
                                                    .get(scope) == slot)
                     .fold(() -> current,
                           entry -> leave(entry, scope, departure));
    }

    /// The `compute` mapping function of a release: an absent key or a scope that is not a holder is left as it is.
    ///
    /// ```tla SharedPools:ReleaseAll
    /// \* releaseScope -> release(key, scope): one compute that removes the holder, capturing the entry when last.
    /// ReleaseAll(s, k) ==
    ///     /\ entry[k].holders[s] # 0
    ///     /\ Leave(k, s)
    ///     /\ UNCHANGED <<closed, poolSt, shared, inflight, closes, caVars, thr, slotSt, slotOf, nAcq, nPools, faults,
    ///                    staleHit, sliceCache, spc>>
    /// ```
    @NullReturn
    private static SharedEntry depart(SharedEntry current, String scope, Departure departure) {
        return option(current).filter(entry -> entry.holders()
                                                    .containsKey(scope))
                     .fold(() -> current,
                           entry -> leave(entry, scope, departure));
    }

    /// The entry without `scope`, or `null` (remove) when `scope` was the last holder; the removed entry is captured.
    @NullReturn
    private static SharedEntry leave(SharedEntry current, String scope, Departure departure) {
        var next = current.without(scope);

        departure.wasHolder = true;
        departure.remaining = current.holders().size() - 1;
        if (current.holders().size() == 1) {
            departure.removed = current;
        }

        return next;
    }

    /// A release's (or a refused joiner's) departure, with its claim on `closeAll`'s wait already registered.
    private Departure departing() {
        var departure = new Departure();
        var claim = Promise.<Unit> promise();

        departure.pending = claim;
        pendingCloses.add(claim);
        claim.onResultRun(() -> pendingCloses.remove(claim));

        return departure;
    }

    private Promise<Unit> closeIfCaptured(Departure departure, String scope) {
        return option(departure.removed).map(this::close)
                     .or(() -> logDeparture(departure, scope))
                     .onResult(departure.pending::resolve);
    }

    private Promise<Unit> logDeparture(Departure departure, String scope) {
        if (departure.wasHolder) {
            LOG.log(System.Logger.Level.INFO, "{0} left shared pool (holders={1})", scope, departure.remaining);
        }

        return Promise.unitPromise();
    }

    /// The shared-pool caller of the provider's one close funnel.
    ///
    /// ```tla SharedPools:Close_Pool
    /// \* pool.flatMap(closer): waits for the pool to resolve; closes an opened pool, skips a failed one.
    /// Close_Pool(p) ==
    ///     /\ p \in closing
    ///     /\ poolSt[p] \in {"open", "failed"}
    ///     /\ closing' = closing \ {p}
    ///     /\ IF poolSt[p] = "open"
    ///        THEN /\ poolSt' = [poolSt EXCEPT ![p] = "closed"]
    ///             /\ closes' = [closes EXCEPT ![p] = @ + 1]
    ///        ELSE UNCHANGED <<poolSt, closes>>
    ///     /\ UNCHANGED <<entry, count, closed, shared, inflight, captures, caVars, thr, slotSt, slotOf, nAcq, nPools,
    ///                    faults, staleHit, sliceCache, spc>>
    /// ```
    private Promise<Unit> close(SharedEntry entry) {
        var closing = entry.pool()
                           .flatMap(provisioned -> closeProvisioned(entry, provisioned))
                           .onSuccess(_ -> LOG.log(System.Logger.Level.INFO,
                                                   "closed shared pool {0}",
                                                   entry.label()));

        pendingCloses.add(closing);

        return closing.onResultRun(() -> pendingCloses.remove(closing));
    }

    private Promise<Unit> closeProvisioned(SharedEntry entry, Provisioned<?> provisioned) {
        note("Close_Pool", entry.pool());

        return closer.apply(provisioned);
    }

    /// Releases `scope` from every pool it holds. The walk is over a table snapshot, not `List.copyOf`: that asks the
    /// view `isEmpty()`, the map's striped count, and could return nothing while the scope still holds a pool.
    List<Promise<Unit>> releaseScope(String scope) {
        var releases = new ArrayList<Promise<Unit>>();

        for (var entry : new ArrayList<>(entries.entrySet())) {
            if (entry.getValue().holders().containsKey(scope)) {
                releases.add(release(entry.getKey(), scope));
            }
        }

        return releases;
    }

    /// Node stop: refuse every later acquire, then drain. Only `compute`s already in flight can still insert once the
    /// flag is visible, and the loop catches them. Each pool closes exactly once: the drain uses the same capture as a
    /// release, never a plain `remove(key)`. The loop runs on key presence, never on `isEmpty()`: the map's count is a sum
    /// of striped cells, not a snapshot, so a concurrent insert and remove of another key can make it read zero while a
    /// held key is still present. The result also carries the closes a release started before the drain, still pending.
    ///
    /// ```tla SharedPools:CA_Flag
    /// CA_Flag == /\ ca = "idle"
    ///            /\ closed' = TRUE
    ///            /\ ca' = "check"
    ///            /\ UNCHANGED <<entry, count, poolSt, shared, inflight, closing, captures, closes, caSnap, caPools, thr,
    ///                           slotSt, slotOf, nAcq, nPools, faults, staleHit, sliceCache, spc>>
    /// ```
    List<Promise<Unit>> closeAll() {
        region(this::flagClosed, _ -> new Object[]{"CA_Flag"});
        var closes = new LinkedHashSet<Promise<Unit>>();

        for (var keys = presentKeys(); !keys.isEmpty(); keys = presentKeys()) {
            drainKeys(keys, closes);
        }

        closes.addAll(pendingCloses);

        return new ArrayList<>(closes);
    }

    /// The keys found by walking the table. Not `List.copyOf`: that asks the key view `isEmpty()`, which is the map's
    /// count again, and returns an empty list on the very read this drain must not trust.
    ///
    /// ```tla SharedPools:CA_Check
    /// \* A pass walks the key set and the loop ends when a walk finds no key. Without the fix "exactempty" (adb7a765da,
    /// \* N1) the loop read `isEmpty()`, the published count (CHM sumCount, which a concurrent insert not yet counted
    /// \* can drive to <= 0 while another key is present). On return, the closes still in flight (pendingCloses: every
    /// \* close started, and every release's claim registered before its removing compute) join the returned list;
    /// \* without the fix "claims" (adb7a765da, the strict invariant) only the drain's own captures did.
    /// \* The walk is lock-free: a key a thread inserted inside its admission compute (pc = "admitted", see Visible) is not
    /// \* in the table the walk reads until that compute returns (SharedPools.java:183, the `entries.compute` of acquire; a
    /// \* ConcurrentHashMap links the new node only after the mapping function returned), so the walk cannot see it.
    /// CA_Check == /\ ca = "check"
    ///             /\ IF IF Fix("exactempty") THEN \A k \in Keys : ~Visible(k) ELSE Total <= 0
    ///                THEN /\ ca' = "returned"
    ///                     /\ caPools' = IF Fix("claims") THEN caPools \cup (closing \cap shared) ELSE caPools
    ///                     /\ UNCHANGED caSnap
    ///                ELSE /\ caSnap' = {k \in Keys : Visible(k)}
    ///                     /\ ca' = IF caSnap' = {} THEN "check" ELSE "drain"
    ///                     /\ UNCHANGED caPools
    ///             /\ UNCHANGED <<entry, count, closed, poolSt, shared, inflight, closing, captures, closes, thr,
    ///                            slotSt, slotOf, nAcq, nPools, faults, staleHit, sliceCache, spc>>
    /// ```
    private List<Object> presentKeys() {
        return region(() -> new ArrayList<Object>(entries.keySet()),
                      keys -> new Object[]{"CA_Check", keys.isEmpty()
                                                       ? "returned"
                                                       : "drain"});
    }

    private Unit flagClosed() {
        closed.set(true);

        return Unit.unit();
    }

    private void drainKeys(List<Object> keys, Set<Promise<Unit>> closes) {
        for (var key : keys) {
            var departure = new Departure();

            entries.compute(key,
                            (_, current) -> region(() -> drain(current, departure), _ -> drainEvent(key, departure)));
            option(departure.removed).onPresent(removed -> closes.add(close(removed)));
        }
    }

    /// The drain's `compute` mapping function: captures the entry and removes it (`null` is the `compute` contract).
    ///
    /// ```tla SharedPools:CA_Drain
    /// CA_Drain(k) ==
    ///     /\ ca = "drain"
    ///     /\ k \in caSnap
    ///     /\ caSnap' = caSnap \ {k}
    ///     /\ ca' = IF caSnap' = {} THEN "check" ELSE "drain"
    ///     /\ IF entry[k].pool # 0
    ///        THEN /\ entry' = [entry EXCEPT ![k] = NoEntry]
    ///             /\ count' = [count EXCEPT ![k] = @ - 1]
    ///             /\ Capture(entry[k].pool)
    ///             /\ caPools' = caPools \cup {entry[k].pool}
    ///        ELSE UNCHANGED <<entry, count, captures, closing, caPools>>
    ///     /\ UNCHANGED <<closed, poolSt, shared, inflight, closes, thr, slotSt, slotOf, nAcq, nPools, faults, staleHit,
    ///                    sliceCache, spc>>
    /// ```
    @NullReturn
    private static SharedEntry drain(SharedEntry current, Departure departure) {
        departure.removed = current;

        return null;
    }

    /// The holders of `key`, for tests and logs; empty when the key is absent.
    Option<Integer> holderCount(Object key) {
        return option(entries.get(key)).map(entry -> entry.holders()
                                                          .size());
    }

    /// The entry of `key` as it is now, for a reader that changes nothing.
    Option<SharedEntry> entry(Object key) {
        return option(entries.get(key));
    }

    /// The entries as they are now, for a reader that changes nothing. Each entry is one immutable value, so its holders are
    /// consistent with each other; two entries may be read at different moments.
    ///
    /// Not `Map.copyOf(entries)`: it asks `isEmpty` first, which reads a count that may be behind the entries, and it
    /// throws when a walk over a map that changes meets the same key twice.
    Map<Object, SharedEntry> current() {
        var copy = new HashMap<Object, SharedEntry>();

        entries.forEach(copy::put);

        return copy;
    }

    int size() {
        return entries.size();
    }

    private static Unit logAdmission(Admission admission, String label, String scope) {
        if (admission.newHolder && !admission.created) {
            LOG.log(System.Logger.Level.INFO,
                    "{0} joined shared pool {1} (holders={2})",
                    scope,
                    label,
                    admission.entry.holders().size());
        }

        return Unit.unit();
    }
}
