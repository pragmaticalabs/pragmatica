// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.resource;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

import org.pragmatica.aether.resource.ResourceHealthListener.Change;
import org.pragmatica.aether.resource.ResourceHealthStatus.State;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Functions.Fn0;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;

import static org.pragmatica.lang.Unit.unit;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;


/// Checks every open resource of this node and remembers which ones do not answer.
///
/// It only observes: it depends on the list of resources, a listener and a clock, and on nothing that decides about the
/// node. It has no timer of its own; the owner calls [#tick] every [#CHECK_INTERVAL].
///
/// A resource becomes unhealthy after [#FAILURES_TO_UNHEALTHY] failed checks in a row and healthy after one success. A
/// resource has at most one check running: a tick that finds the previous check unfinished skips that resource. A check
/// that does not end counts as failed after [SharedCheck#LIMIT], so the next tick asks again.
///
/// `busy` holds the ids that are being checked or forgotten, and only the caller that added an id touches its entry in
/// `known` and reports it. So the reports about one resource are ordered, and `RELEASED` never comes before the `UNHEALTHY`
/// it closes, also when the resource is released while its deciding check runs.
public final class ResourceHealthMonitor {
    public static final TimeSpan CHECK_INTERVAL = timeSpan(10).seconds();
    public static final int FAILURES_TO_UNHEALTHY = 3;

    private final Fn0<List<ProvisionedResource>> resources;
    private final ResourceHealthListener listener;
    private final Clock clock;
    private final Map<Object, Watched> known = new ConcurrentHashMap<>();
    private final Set<Object> busy = ConcurrentHashMap.newKeySet();

    private ResourceHealthMonitor(Fn0<List<ProvisionedResource>> resources,
                                  ResourceHealthListener listener,
                                  Clock clock) {
        this.resources = resources;
        this.listener = listener;
        this.clock = clock;
    }

    public static ResourceHealthMonitor resourceHealthMonitor(Fn0<List<ProvisionedResource>> resources,
                                                              ResourceHealthListener listener,
                                                              Clock clock) {
        return new ResourceHealthMonitor(resources, listener, clock);
    }

    /// Forgets the resources that are no longer open and starts a check of each open one. Does not wait for the checks.
    public Unit tick() {
        // Taken before the list: an id known by now was listed before and is never listed again once it is gone, so a tick
        // that overlaps another one cannot take a newly opened resource for a released one.
        var seen = Set.copyOf(known.keySet());
        var open = resources.apply();
        var openIds = open.stream().map(ProvisionedResource::id).collect(Collectors.toSet());

        seen.stream().filter(id -> !openIds.contains(id)).forEach(this::forget);
        open.forEach(this::ask);

        return unit();
    }

    /// The open resources a tick has seen. A released resource is absent at once, a new one until its first tick.
    public List<ResourceHealthStatus> snapshot() {
        return resources.apply()
                        .stream()
                        .flatMap(resource -> statusOf(resource).stream())
                        .toList();
    }

    private Option<ResourceHealthStatus> statusOf(ProvisionedResource resource) {
        return Option.option(known.get(resource.id())).map(watched -> watched.status(resource));
    }

    /// An id whose check still runs is left for the next tick.
    private Unit forget(Object id) {
        return busy.add(id)
               ? forgetClaimed(id)
               : unit();
    }

    private Unit forgetClaimed(Object id) {
        Option.option(known.remove(id))
              .filter(watched -> watched.state() == State.UNHEALTHY)
              .onPresent(watched -> report(Change.RELEASED, watched));

        return release(id);
    }

    private Unit ask(ProvisionedResource resource) {
        return busy.add(resource.id())
               ? askClaimed(resource)
               : unit();
    }

    private Unit askClaimed(ProvisionedResource resource) {
        var before = known.computeIfAbsent(resource.id(),
                                           _ -> Watched.watched(resource, clock.instant()));

        resource.check().apply().withResult(answer -> settle(before, resource, answer));

        return unit();
    }

    private Unit settle(Watched before, ProvisionedResource resource, Result<ResourceHealth> answer) {
        var health = answer.fold(ResourceHealth.Unhealthy::unhealthy, found -> found);
        var after = before.after(resource, health, clock.instant());

        known.put(resource.id(), after);
        changeBetween(before.state(), after.state()).onPresent(change -> report(change, after));

        return release(resource.id());
    }

    private Unit release(Object id) {
        busy.remove(id);

        return unit();
    }

    /// The first success of a new resource is no change worth a report.
    private static Option<Change> changeBetween(State before, State after) {
        if (before == after) {
            return Option.none();
        }

        return switch (after) {
            case UNHEALTHY -> Option.some(Change.UNHEALTHY);
            case HEALTHY -> Option.some(Change.RECOVERED).filter(_ -> before == State.UNHEALTHY);
            case PENDING, NOT_CHECKED -> Option.none();
        };
    }

    /// FER: a listener that throws loses this one report, and the state it was about stays readable in [#snapshot]. The
    /// containment here is what keeps the id from staying in `busy`, which would end the checks of this resource.
    private Unit report(Change change, Watched watched) {
        Result.lift(() -> listener.changed(change,
                                           watched.status(watched.resource()))).onFailure(cause -> logLostReport(change,
                                                                                                                 watched,
                                                                                                                 cause));

        return unit();
    }

    private static Unit logLostReport(Change change, Watched watched, Cause cause) {
        System.getLogger(ResourceHealthMonitor.class.getName()).log(System.Logger.Level.WARNING,
                                                                    "The report {0} for resource section {1} was lost: {2}",
                                                                    change,
                                                                    watched.section(),
                                                                    cause.message());

        return unit();
    }

    /// What is remembered of one resource between its checks. `resource` is as the latest check found it.
    private record Watched(ProvisionedResource resource,
                           String section,
                           State state,
                           Instant since,
                           Option<Cause> cause,
                           int failures) {
        static Watched watched(ProvisionedResource resource, Instant now) {
            return watched(resource, sectionOf(resource), State.PENDING, now, Option.none(), 0);
        }

        static Watched watched(ProvisionedResource resource,
                               String section,
                               State state,
                               Instant since,
                               Option<Cause> cause,
                               int failures) {
            return new Watched(resource, section, state, since, cause, failures);
        }

        private static String sectionOf(ProvisionedResource resource) {
            return Option.from(resource.holders().stream().map(ResourceHolder::section).findFirst()).or("");
        }

        ResourceHealthStatus status(ProvisionedResource current) {
            return ResourceHealthStatus.resourceHealthStatus(current, section, state, since, cause);
        }

        Watched after(ProvisionedResource current, ResourceHealth health, Instant now) {
            return switch (health) {
                case ResourceHealth.NotChecked _ -> notChecked(current, now);
                case ResourceHealth.Healthy _ -> entered(current, State.HEALTHY, now, Option.none(), 0);
                case ResourceHealth.Unhealthy(var found) -> failed(current, found, now);
            };
        }

        /// Says nothing about the resource, so it replaces only the absence of an answer.
        private Watched notChecked(ProvisionedResource current, Instant now) {
            return state == State.PENDING
                   ? entered(current, State.NOT_CHECKED, now, Option.none(), failures)
                   : watched(current, section, state, since, cause, failures);
        }

        private Watched failed(ProvisionedResource current, Cause found, Instant now) {
            var inRow = failures + 1;

            return inRow >= FAILURES_TO_UNHEALTHY
                   ? entered(current, State.UNHEALTHY, now, Option.some(found), inRow)
                   : watched(current, section, state, since, cause, inRow);
        }

        private Watched entered(ProvisionedResource current, State next, Instant now, Option<Cause> why, int inRow) {
            return watched(current,
                           section,
                           next,
                           next == state
                           ? since
                           : now,
                           why,
                           inRow);
        }
    }
}
