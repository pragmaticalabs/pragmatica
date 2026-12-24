// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.config.cluster;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeSet;

import org.pragmatica.aether.environment.SourceName;
import org.pragmatica.lang.Option;

import static org.pragmatica.aether.config.cluster.DiffPlan.diffPlan;
import static org.pragmatica.aether.environment.SourceName.sourceNameOrDefault;


@SuppressWarnings({"JBCT-SEQ-01", "JBCT-UTIL-02"})
public final class ClusterBootstrapConfigDiff {
    private ClusterBootstrapConfigDiff() {}

    public static DiffPlan diff(ClusterBootstrapConfig stored, ClusterBootstrapConfig desired) {
        var additions = new ArrayList<DiffAction>();
        var modifications = new ArrayList<DiffAction>();
        var removals = new ArrayList<DiffAction>();
        var immutable = new ArrayList<DiffAction>();

        diffImmutableFields(stored, desired, immutable);
        diffClusterLevel(stored, desired, modifications);
        if (!stored.communities().equals(desired.communities()) || !stored.communityPolicy()
                                                                          .equals(desired.communityPolicy())) {
            modifications.add(new DiffAction.CommunityPlacementChange());
        }

        diffRuntimeProfiles(stored.runtimes(), desired.runtimes(), modifications);
        diffSources(stored.sources(), desired.sources(), additions, modifications, removals);

        return diffPlan(additions, modifications, removals, immutable);
    }

    public static String formatPlan(DiffPlan plan, ClusterBootstrapConfig stored, ClusterBootstrapConfig desired) {
        var sb = new StringBuilder();

        appendHeader(sb, stored, desired);
        appendActions(sb, plan.allActions());

        return sb.toString();
    }

    private static void diffImmutableFields(ClusterBootstrapConfig stored,
                                            ClusterBootstrapConfig desired,
                                            List<DiffAction> immutable) {
        if (!Objects.equals(stored.cluster().name(),
                            desired.cluster().name())) {
            immutable.add(new DiffAction.ImmutableFieldChange("cluster.name"));
        }
    }

    private static void diffClusterLevel(ClusterBootstrapConfig stored,
                                         ClusterBootstrapConfig desired,
                                         List<DiffAction> modifications) {
        if (!Objects.equals(stored.cluster().version(),
                            desired.cluster().version())) {
            modifications.add(new DiffAction.ClusterLevelChange("version",
                                                                stored.cluster().version(),
                                                                desired.cluster().version()));
        }

        if (!Objects.equals(stored.maxNodes(), desired.maxNodes())) {
            modifications.add(new DiffAction.ClusterLevelChange("max_nodes",
                                                                String.valueOf(stored.maxNodes()),
                                                                String.valueOf(desired.maxNodes())));
        }
    }

    /// #1966: profile CONTENT was never diffed, so editing `image` or `jvm_args` of a profile that both configs declare
    /// produced an empty plan and `apply` reported nothing to do. Profiles present on one side only are not content
    /// changes: an unreferenced new profile is inert and a referenced one surfaces as a role `RuntimeChange`.
    private static void diffRuntimeProfiles(Map<String, RuntimeProfile> storedProfiles,
                                            Map<String, RuntimeProfile> desiredProfiles,
                                            List<DiffAction> modifications) {
        new TreeSet<>(storedProfiles.keySet()).stream()
                                              .filter(desiredProfiles::containsKey)
                                              .map(name -> profileChange(name,
                                                                         storedProfiles.get(name),
                                                                         desiredProfiles.get(name)))
                                              .flatMap(Option::stream)
                                              .forEach(modifications::add);
    }

    private static Option<DiffAction> profileChange(String name, RuntimeProfile stored, RuntimeProfile desired) {
        var fields = new ArrayList<String>();

        addIfChanged(fields, "type", stored.type(), desired.type());
        addIfChanged(fields, "image", stored.image(), desired.image());
        addIfChanged(fields, "jvm_args", stored.jvmArgs(), desired.jvmArgs());
        addIfChanged(fields, "jar_url", stored.jarUrl(), desired.jarUrl());
        addIfChanged(fields, "jar_sha256", stored.jarSha256(), desired.jarSha256());

        return fields.isEmpty()
               ? Option.none()
               : Option.some(new DiffAction.RuntimeProfileChange(name, String.join(", ", fields)));
    }

    private static void addIfChanged(List<String> fields, String field, Object stored, Object desired) {
        if (!Objects.equals(stored, desired)) {
            fields.add(field);
        }
    }

    private static void diffSources(Map<String, SourceProfile> storedSources,
                                    Map<String, SourceProfile> desiredSources,
                                    List<DiffAction> additions,
                                    List<DiffAction> modifications,
                                    List<DiffAction> removals) {
        var allKeys = new HashSet<String>();

        allKeys.addAll(storedSources.keySet());
        allKeys.addAll(desiredSources.keySet());
        for (var key : allKeys) {
            var stored = Option.option(storedSources.get(key));
            var desired = Option.option(desiredSources.get(key));

            classifySourceDiff(sourceNameOrDefault(key), stored, desired, additions, modifications, removals);
        }
    }

    /// `key` is a map key of an already-parsed config on BOTH sides (stored comes from KV, desired from
    /// the TOML parser), and [ClusterBootstrapConfigParser] rejects a blank source name — so the total
    /// [SourceName#sourceNameOrDefault] conversion cannot reach its default here.
    private static void classifySourceDiff(SourceName key,
                                           Option<SourceProfile> stored,
                                           Option<SourceProfile> desired,
                                           List<DiffAction> additions,
                                           List<DiffAction> modifications,
                                           List<DiffAction> removals) {
        if (stored.isEmpty()) {
            desired.onPresent(d -> addNewSource(key, d, additions));
        } else if (desired.isEmpty()) {
            removals.add(new DiffAction.RemoveSource(key));
        } else {
            stored.onPresent(s -> desired.onPresent(d -> diffExistingSource(key,
                                                                            s,
                                                                            d,
                                                                            additions,
                                                                            modifications,
                                                                            removals)));
        }
    }

    private static void addNewSource(SourceName sourceName, SourceProfile source, List<DiffAction> additions) {
        additions.add(new DiffAction.AddSource(sourceName));
        for (var entry : source.roles().entrySet()) {
            additions.add(new DiffAction.AddRole(sourceName, entry.getKey(), roleSize(entry.getValue())));
        }
    }

    private static void diffExistingSource(SourceName sourceName,
                                           SourceProfile stored,
                                           SourceProfile desired,
                                           List<DiffAction> additions,
                                           List<DiffAction> modifications,
                                           List<DiffAction> removals) {
        diffSourceFields(sourceName, stored, desired, modifications);
        diffRoles(sourceName, stored.roles(), desired.roles(), additions, modifications, removals);
    }

    private static void diffSourceFields(SourceName sourceName,
                                         SourceProfile stored,
                                         SourceProfile desired,
                                         List<DiffAction> modifications) {
        checkSourceField(sourceName, "credentials", stored.credentials(), desired.credentials(), modifications);
        checkSourceField(sourceName, "databases", stored.databases(), desired.databases(), modifications);
        checkSourceField(sourceName, "region", stored.region(), desired.region(), modifications);
        checkSourceField(sourceName, "zone", stored.zone(), desired.zone(), modifications);
        checkSourceField(sourceName, "zones", stored.zones(), desired.zones(), modifications);
        checkSourceField(sourceName, "loadBalancer", stored.loadBalancer(), desired.loadBalancer(), modifications);
        checkSourceField(sourceName,
                         "loadBalancerIps",
                         stored.loadBalancerIps(),
                         desired.loadBalancerIps(),
                         modifications);
        checkSourceField(sourceName,
                         "loadBalancerEndpoint",
                         stored.loadBalancerEndpoint(),
                         desired.loadBalancerEndpoint(),
                         modifications);
        checkSourceField(sourceName, "firewallRules", stored.firewallRules(), desired.firewallRules(), modifications);
        checkSourceField(sourceName,
                         "replacementCeiling",
                         stored.replacementCeiling(),
                         desired.replacementCeiling(),
                         modifications);
        checkSourceField(sourceName, "leadTime", stored.leadTime(), desired.leadTime(), modifications);
        checkSourceField(sourceName, "maxNodes", stored.maxNodes(), desired.maxNodes(), modifications);
        checkSourceField(sourceName, "preference", stored.preference(), desired.preference(), modifications);
        checkSourceField(sourceName, "costClass", stored.costClass(), desired.costClass(), modifications);
        checkSourceField(sourceName, "fallback", stored.fallback(), desired.fallback(), modifications);
        if (!Objects.equals(stored.nodeConfig(), desired.nodeConfig())) {
            modifications.add(new DiffAction.NodeConfigChange(sourceName));
        }
    }

    private static void checkSourceField(SourceName sourceName,
                                         String field,
                                         Object storedValue,
                                         Object desiredValue,
                                         List<DiffAction> modifications) {
        if (!Objects.equals(storedValue, desiredValue)) {
            modifications.add(new DiffAction.SourceFieldChange(sourceName, field));
        }
    }

    private static void diffRoles(SourceName sourceName,
                                  Map<NodeRole, RoleSubTable> storedRoles,
                                  Map<NodeRole, RoleSubTable> desiredRoles,
                                  List<DiffAction> additions,
                                  List<DiffAction> modifications,
                                  List<DiffAction> removals) {
        var allRoles = new HashSet<NodeRole>();

        allRoles.addAll(storedRoles.keySet());
        allRoles.addAll(desiredRoles.keySet());
        for (var role : allRoles) {
            var stored = Option.option(storedRoles.get(role));
            var desired = Option.option(desiredRoles.get(role));

            classifyRoleDiff(sourceName, role, stored, desired, additions, modifications, removals);
        }
    }

    private static void classifyRoleDiff(SourceName sourceName,
                                         NodeRole role,
                                         Option<RoleSubTable> stored,
                                         Option<RoleSubTable> desired,
                                         List<DiffAction> additions,
                                         List<DiffAction> modifications,
                                         List<DiffAction> removals) {
        if (stored.isEmpty()) {
            desired.onPresent(d -> additions.add(new DiffAction.AddRole(sourceName, role, roleSize(d))));
        } else if (desired.isEmpty()) {
            stored.onPresent(s -> removals.add(new DiffAction.RemoveRole(sourceName, role, roleSize(s))));
        } else {
            stored.onPresent(s -> desired.onPresent(d -> diffExistingRole(sourceName,
                                                                          role,
                                                                          s,
                                                                          d,
                                                                          additions,
                                                                          modifications,
                                                                          removals)));
        }
    }

    private static void diffExistingRole(SourceName sourceName,
                                         NodeRole role,
                                         RoleSubTable stored,
                                         RoleSubTable desired,
                                         List<DiffAction> additions,
                                         List<DiffAction> modifications,
                                         List<DiffAction> removals) {
        var storedSize = roleSize(stored);
        var desiredSize = roleSize(desired);

        if (storedSize < desiredSize) {
            additions.add(new DiffAction.ScaleUp(sourceName, role, storedSize, desiredSize));
        } else if (storedSize > desiredSize) {
            removals.add(new DiffAction.ScaleDown(sourceName, role, storedSize, desiredSize));
        }

        if (!Objects.equals(stored.runtimeRef(), desired.runtimeRef())) {
            modifications.add(new DiffAction.RuntimeChange(sourceName, role, stored.runtimeRef(), desired.runtimeRef()));
        }
    }

    /// The node count a role declares, as every diff action reports it: its `count` plus its pinned `hosts`. Public for the
    /// #686 route check, which sizes the roles of a removed source with the same rule.
    public static int roleSize(RoleSubTable role) {
        return role.count()
                   .or(0) + role.hosts()
                                .map(List::size)
                                .or(0);
    }

    private static void appendHeader(StringBuilder sb, ClusterBootstrapConfig stored, ClusterBootstrapConfig desired) {
        sb.append("Cluster: ").append(stored.cluster().name()).append('\n');
        appendSummaryLine(sb, "Current", stored);
        appendSummaryLine(sb, "Desired", desired);
        sb.append('\n');
    }

    private static void appendSummaryLine(StringBuilder sb, String label, ClusterBootstrapConfig config) {
        var coreCount = countByRole(config, NodeRole.CORE);
        var workerCount = countByRole(config, NodeRole.WORKER);
        var sourceCount = config.sources().size();

        sb.append(label)
          .append(": ")
          .append(coreCount)
          .append(" cores, ")
          .append(workerCount)
          .append(" workers (")
          .append(sourceCount)
          .append(" sources)\n");
    }

    private static int countByRole(ClusterBootstrapConfig config, NodeRole role) {
        return config.sources()
                     .values()
                     .stream()
                     .flatMap(s -> Option.option(s.roles().get(role)).stream())
                     .mapToInt(ClusterBootstrapConfigDiff::roleSize)
                     .sum();
    }

    private static void appendActions(StringBuilder sb, List<DiffAction> actions) {
        for (var action : actions) {
            sb.append("  ").append(action.symbol()).append(' ').append(action.description()).append('\n');
        }
    }
}
