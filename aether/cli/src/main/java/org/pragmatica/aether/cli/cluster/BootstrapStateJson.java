// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.cli.cluster;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.pragmatica.aether.environment.ClusterName;
import org.pragmatica.aether.environment.FirewallId;
import org.pragmatica.aether.environment.FirewallName;
import org.pragmatica.aether.environment.SourceName;
import org.pragmatica.aether.cli.cluster.BootstrapState.PhaseStatus;
import org.pragmatica.json.JsonMapper;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Verify;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Functions.Fn2;
import org.pragmatica.lang.utils.Causes;

import tools.jackson.databind.JsonNode;

import static org.pragmatica.lang.Result.success;


@SuppressWarnings({"JBCT-SEQ-01", "JBCT-UTIL-02"})
sealed interface BootstrapStateJson {
    record unused() implements BootstrapStateJson {}

    JsonMapper MAPPER = JsonMapper.defaultJsonMapper();

    static String toJson(BootstrapState state) {
        var sb = new StringBuilder(512);

        sb.append("{\n");
        appendStringField(sb,
                          "clusterName",
                          state.clusterName().value());
        sb.append(",\n");
        appendStringField(sb, "configHash", state.configHash());
        sb.append(",\n");
        appendStringField(sb, "startedAt", state.startedAt());
        sb.append(",\n");
        appendPhases(sb, state.phases());
        sb.append(",\n");
        appendResources(sb, state.createdResources());
        sb.append(",\n");
        appendStringList(sb, "provisionedNodeIds", state.provisionedNodeIds());
        sb.append(",\n");
        appendStringList(sb, "collectedAddresses", state.collectedAddresses());
        sb.append(",\n");
        appendStringField(sb, "clusterSecret", state.clusterSecret());
        sb.append(",\n");
        appendSources(sb, state.sources());
        sb.append(",\n");
        appendStringList(sb, "startedNodeIds", state.startedNodeIds());
        sb.append("\n}");

        return sb.toString();
    }

    static Result<BootstrapState> fromJson(String json) {
        return MAPPER.readTree(json).flatMap(BootstrapStateJson::parseTree);
    }

    /// The cluster name is parsed OUT of the lifted block: a state file naming a cluster outside the
    /// grammar is a corrupt file, and reporting it as such beats letting an unusable name through to
    /// the cleanup sweeps, whose `aether-cluster=<name>` selector would then match nothing.
    private static Result<BootstrapState> parseTree(JsonNode root) {
        return ClusterName.clusterName(root.path("clusterName").asText()).flatMap(clusterName -> liftedParse(root,
                                                                                                             clusterName));
    }

    private static Result<BootstrapState> liftedParse(JsonNode root, ClusterName clusterName) {
        return Result.lift(ParseError::new, () -> doParse(root, clusterName));
    }

    @SuppressWarnings("JBCT-EX-01")
    private static BootstrapState doParse(JsonNode root, ClusterName clusterName) {
        var configHash = root.path("configHash").asText();
        var startedAt = root.path("startedAt").asText();
        var phases = parsePhases(root.path("phases"));
        var resources = parseResources(root.path("createdResources"), clusterName);
        var nodeIds = parseStringList(root.path("provisionedNodeIds"));
        var addresses = parseStringList(root.path("collectedAddresses"));
        var clusterSecret = root.path("clusterSecret").asText("");
        var sources = parseSources(root.path("sources"));

        return BootstrapState.bootstrapState(clusterName,
                                             configHash,
                                             startedAt,
                                             phases,
                                             resources,
                                             nodeIds,
                                             addresses,
                                             clusterSecret,
                                             sources).withStartedNodeIds(parseStringList(root.path("startedNodeIds")));
    }

    private static Map<String, SourceCleanupHandle> parseSources(JsonNode node) {
        if (node.isMissingNode() || node.isNull() || !node.isObject()) {
            return Map.of();
        }

        var sources = new LinkedHashMap<String, SourceCleanupHandle>();

        for (var entry : node.properties()) {
            parseSourceCleanupHandle(entry.getValue()).onPresent(handle -> sources.put(entry.getKey(), handle));
        }

        return Map.copyOf(sources);
    }

    private static Option<SourceCleanupHandle> parseSourceCleanupHandle(JsonNode node) {
        if (node.isMissingNode() || node.isNull() || !node.isObject()) {
            return Option.none();
        }

        var provider = node.path("provider").asText("");
        var regionText = node.path("region").asText("");
        var region = regionText.isEmpty()
                     ? Option.<String> none()
                     : Option.some(regionText);
        var envVars = parseStringMap(node.path("credentialEnvVars"));

        return Option.some(SourceCleanupHandle.sourceCleanupHandle(provider, region, envVars));
    }

    private static Map<String, String> parseStringMap(JsonNode node) {
        if (node.isMissingNode() || node.isNull() || !node.isObject()) {
            return Map.of();
        }

        var map = new LinkedHashMap<String, String>();

        for (var entry : node.properties()) {
            map.put(entry.getKey(),
                    entry.getValue().asText(""));
        }

        return Map.copyOf(map);
    }

    private static Map<BootstrapPhase, PhaseStatus> parsePhases(JsonNode node) {
        var phases = new EnumMap<BootstrapPhase, PhaseStatus>(BootstrapPhase.class);

        for (var phase : BootstrapPhase.values()) {
            phases.put(phase, PhaseStatus.PENDING);
        }

        if (node.isMissingNode() || node.isNull()) {
            return Map.copyOf(phases);
        }

        var fieldNames = node.properties();

        for (var entry : fieldNames) {
            var phase = parsePhaseEnum(entry.getKey());
            var status = parseStatusEnum(entry.getValue().asText());

            if (phase != null && status != null) {
                phases.put(phase, status);
            }
        }

        return Map.copyOf(phases);
    }

    private static BootstrapPhase parsePhaseEnum(String name) {
        return Result.lift(() -> BootstrapPhase.valueOf(name)).or((BootstrapPhase) null);
    }

    private static PhaseStatus parseStatusEnum(String name) {
        return Result.lift(() -> PhaseStatus.valueOf(name)).or((PhaseStatus) null);
    }

    private static List<CreatedResource> parseResources(JsonNode node, ClusterName clusterName) {
        if (node.isMissingNode() || node.isNull() || !node.isArray()) {
            return List.of();
        }

        var resources = new ArrayList<CreatedResource>();

        for (var element : node) {
            resources.add(parseSingleResourceNode(element, clusterName));
        }

        return List.copyOf(resources);
    }

    /// Every entry either parses into a [CreatedResource] or fails the load; none is skipped. An entry is
    /// a handle on a resource that may be billing, so the cases that cannot be interpreted are refused
    /// for the reason an unusable `CloudFirewall` is (see [#parseCloudFirewall]): a skipped entry leaves
    /// a file that still parses, and the next `BootstrapStatePersistence#appendResource` re-saves it
    /// WITHOUT the entry, so destroy would report success while the resource keeps billing.
    ///
    ///  - an unknown or missing `"type"` — an older CLI reading a ledger a newer one wrote;
    ///  - a blank `resourceId` / `containerId` on the two variants whose id is what destroy hands to the
    ///    provider (`asText()` turns an absent field into `""`, and `""` would reach `terminate("")`).
    ///
    /// No schema-version field marks the file's generation (a format decision, not made here); the type
    /// name is the only discriminator the reader has.
    @SuppressWarnings("JBCT-PAT-01")
    private static CreatedResource parseSingleResourceNode(JsonNode node, ClusterName clusterName) {
        var type = node.path("type").asText("");

        return switch (type) {
            case "ProvisionedVm" -> CreatedResource.ProvisionedVm.provisionedVm(node.path("provider").asText(),
                                                                                requiredId(node, type, "resourceId"),
                                                                                node.path("sourceName").asText(),
                                                                                node.path("role").asText());
            case "CloudFirewall" -> parseCloudFirewall(node, clusterName);
            case "FloatingIpAssignment" -> CreatedResource.FloatingIpAssignment.floatingIpAssignment(node.path("provider").asText(),
                                                                                                     node.path("floatingIp").asText(),
                                                                                                     node.path("targetNodeId").asText());
            case "DockerNetwork" -> CreatedResource.DockerNetwork.dockerNetwork(node.path("networkName").asText());
            case "DockerContainer" -> CreatedResource.DockerContainer.dockerContainer(requiredId(node,
                                                                                                 type,
                                                                                                 "containerId"),
                                                                                      node.path("sourceName").asText());
            case "SshDeployedConfig" -> CreatedResource.SshDeployedConfig.sshDeployedConfig(node.path("host").asText(),
                                                                                            node.path("remotePath").asText());
            case "SshKeyResource" -> CreatedResource.SshKeyResource.sshKeyResource(node.path("provider").asText(),
                                                                                   node.path("sshKeyId").asLong(),
                                                                                   node.path("name").asText());
            default -> refuse(UnknownResourceType.FACTORY.apply(type));
        };
    }

    private static String requiredId(JsonNode node, String type, String field) {
        return Verify.ensure(node.path(field).asText(),
                             Verify.Is::present,
                             BlankResourceId.FACTORY.apply(type, field))
                     .fold(BootstrapStateJson::refuse, id -> id);
    }

    /// Raised inside [#liftedParse]'s `Result.lift`, which turns it into the failed load — the same
    /// channel [#firewallId] uses for an unusable firewall id.
    @SuppressWarnings("JBCT-EX-01")
    private static <T> T refuse(Cause cause) {
        throw new IllegalStateException(cause.message());
    }

    /// `firewallId` is read with `asText()`, which yields `"12345"` for a LEGACY unquoted number and
    /// the value itself for a quoted string — the back-compat property `BootstrapStateJsonBackCompatTest`
    /// pins, and the reason the field is not read with `asLong()`.
    ///
    /// The three fields degrade differently ON PURPOSE, because they are load-bearing to different
    /// degrees:
    ///
    ///  - `firewallId` has NO safe fallback and is the only handle destroy has on a PAID resource.
    ///    An unreadable one therefore fails the whole file (via [#liftedParse]'s lift), so the operator
    ///    is told; dropping the entry would let destroy report success while the firewall keeps
    ///    billing, which is the lie [BootstrapCleanup#deleteCloudFirewall] was written to end. Recovery
    ///    is to repair the `firewallId` field in `bootstrap-state.json` (or delete the firewall by hand
    ///    and remove the entry).
    ///  - `sourceName` degrades to [SourceName#DEFAULT]; it labels the entry, nothing selects on it here.
    ///  - `name` is DERIVED, so an unreadable one is re-derived with [FirewallName#forSource] — the same
    ///    value the writer would have produced. It is a display string; deletion is by id alone.
    private static CreatedResource parseCloudFirewall(JsonNode node, ClusterName clusterName) {
        var sourceName = SourceName.sourceNameOrDefault(node.path("sourceName").asText());

        return CreatedResource.CloudFirewall.cloudFirewall(node.path("provider").asText(),
                                                           firewallId(node),
                                                           sourceName,
                                                           firewallName(node, clusterName, sourceName));
    }

    private static FirewallId firewallId(JsonNode node) {
        return FirewallId.firewallId(node.path("firewallId").asText()).getOrThrow(UNUSABLE_FIREWALL_ENTRY);
    }

    String UNUSABLE_FIREWALL_ENTRY = "Unusable CloudFirewall entry in bootstrap-state.json — refusing to load a cleanup "
                                   + "ledger whose firewall cannot be identified; repair the entry's firewallId (or "
                                   + "delete the firewall by hand and drop the entry) to make the file loadable again";

    private static FirewallName firewallName(JsonNode node, ClusterName clusterName, SourceName sourceName) {
        return FirewallName.firewallName(node.path("name").asText()).or(FirewallName.forSource(clusterName, sourceName));
    }

    private static List<String> parseStringList(JsonNode node) {
        if (node.isMissingNode() || node.isNull() || !node.isArray()) {
            return List.of();
        }

        var result = new ArrayList<String>();

        for (var element : node) {
            result.add(element.asText());
        }

        return List.copyOf(result);
    }

    private static void appendStringField(StringBuilder sb, String key, String value) {
        sb.append("  \"").append(escapeJson(key)).append("\": \"").append(escapeJson(value)).append('"');
    }

    private static void appendPhases(StringBuilder sb, Map<BootstrapPhase, PhaseStatus> phases) {
        sb.append("  \"phases\": {");
        var first = true;

        for (var phase : BootstrapPhase.values()) {
            var status = phases.getOrDefault(phase, PhaseStatus.PENDING);

            if (!first) {
                sb.append(',');
            }

            sb.append("\n    \"").append(phase.name()).append("\": \"").append(status.name()).append('"');
            first = false;
        }

        sb.append("\n  }");
    }

    private static void appendResources(StringBuilder sb, List<CreatedResource> resources) {
        sb.append("  \"createdResources\": [");
        for (int i = 0; i < resources.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }

            sb.append("\n    ");
            appendResourceJson(sb, resources.get(i));
        }

        if (!resources.isEmpty()) {
            sb.append('\n');
        }

        sb.append("  ]");
    }

    @Contract
    @SuppressWarnings("JBCT-PAT-01")
    private static void appendResourceJson(StringBuilder sb, CreatedResource resource) {
        switch (resource) {
            case CreatedResource.ProvisionedVm vm -> appendVm(sb, vm);
            case CreatedResource.CloudFirewall firewall -> appendCloudFirewall(sb, firewall);
            case CreatedResource.FloatingIpAssignment ip -> appendFloatingIp(sb, ip);
            case CreatedResource.DockerContainer container -> appendDockerContainer(sb, container);
            case CreatedResource.DockerNetwork network -> appendDockerNetwork(sb, network);
            case CreatedResource.SshDeployedConfig config -> appendSshConfig(sb, config);
            case CreatedResource.SshKeyResource key -> appendSshKey(sb, key);
        }
    }

    private static void appendSshKey(StringBuilder sb, CreatedResource.SshKeyResource key) {
        sb.append("{\"type\": \"SshKeyResource\", \"provider\": \"")
          .append(escapeJson(key.provider()))
          .append("\", \"sshKeyId\": ")
          .append(key.sshKeyId())
          .append(", \"name\": \"")
          .append(escapeJson(key.name()))
          .append("\"}");
    }

    private static void appendVm(StringBuilder sb, CreatedResource.ProvisionedVm vm) {
        sb.append("{\"type\": \"ProvisionedVm\", \"provider\": \"")
          .append(escapeJson(vm.provider()))
          .append("\", \"resourceId\": \"")
          .append(escapeJson(vm.resourceId()))
          .append("\", \"sourceName\": \"")
          .append(escapeJson(vm.sourceName()))
          .append("\", \"role\": \"")
          .append(escapeJson(vm.role()))
          .append("\"}");
    }

    private static void appendCloudFirewall(StringBuilder sb, CreatedResource.CloudFirewall firewall) {
        sb.append("{\"type\": \"CloudFirewall\", \"provider\": \"")
          .append(escapeJson(firewall.provider()))
          .append("\", \"firewallId\": \"")
          .append(escapeJson(firewall.firewallId().value()))
          .append("\", \"sourceName\": \"")
          .append(escapeJson(firewall.sourceName().value()))
          .append("\", \"name\": \"")
          .append(escapeJson(firewall.name().value()))
          .append("\"}");
    }

    private static void appendFloatingIp(StringBuilder sb, CreatedResource.FloatingIpAssignment ip) {
        sb.append("{\"type\": \"FloatingIpAssignment\", \"provider\": \"")
          .append(escapeJson(ip.provider()))
          .append("\", \"floatingIp\": \"")
          .append(escapeJson(ip.floatingIp()))
          .append("\", \"targetNodeId\": \"")
          .append(escapeJson(ip.targetNodeId()))
          .append("\"}");
    }

    private static void appendDockerNetwork(StringBuilder sb, CreatedResource.DockerNetwork network) {
        sb.append("{\"type\": \"DockerNetwork\", \"networkName\": \"")
          .append(escapeJson(network.networkName()))
          .append("\"}");
    }

    private static void appendDockerContainer(StringBuilder sb, CreatedResource.DockerContainer container) {
        sb.append("{\"type\": \"DockerContainer\", \"containerId\": \"")
          .append(escapeJson(container.containerId()))
          .append("\", \"sourceName\": \"")
          .append(escapeJson(container.sourceName()))
          .append("\"}");
    }

    private static void appendSshConfig(StringBuilder sb, CreatedResource.SshDeployedConfig config) {
        sb.append("{\"type\": \"SshDeployedConfig\", \"host\": \"")
          .append(escapeJson(config.host()))
          .append("\", \"remotePath\": \"")
          .append(escapeJson(config.remotePath()))
          .append("\"}");
    }

    private static void appendSources(StringBuilder sb, Map<String, SourceCleanupHandle> sources) {
        sb.append("  \"sources\": {");
        var first = true;

        for (var entry : sources.entrySet()) {
            if (!first) {
                sb.append(',');
            }

            sb.append("\n    \"").append(escapeJson(entry.getKey())).append("\": ");
            appendSourceCleanupHandle(sb, entry.getValue());
            first = false;
        }

        if (!sources.isEmpty()) {
            sb.append("\n  ");
        }

        sb.append('}');
    }

    private static void appendSourceCleanupHandle(StringBuilder sb, SourceCleanupHandle handle) {
        sb.append("{\"provider\": \"")
          .append(escapeJson(handle.provider()))
          .append("\", \"region\": \"")
          .append(escapeJson(handle.region().or("")))
          .append("\", \"credentialEnvVars\": {");
        var first = true;

        for (var entry : handle.credentialEnvVars().entrySet()) {
            if (!first) {
                sb.append(", ");
            }

            sb.append('"')
              .append(escapeJson(entry.getKey()))
              .append("\": \"")
              .append(escapeJson(entry.getValue()))
              .append('"');
            first = false;
        }

        sb.append("}}");
    }

    private static void appendStringList(StringBuilder sb, String key, List<String> values) {
        sb.append("  \"").append(escapeJson(key)).append("\": [");
        for (int i = 0; i < values.size(); i++) {
            if (i > 0) {
                sb.append(", ");
            }

            sb.append('"').append(escapeJson(values.get(i))).append('"');
        }

        sb.append(']');
    }

    // RET-06: defensive null-coalescing when serializing a possibly-absent string field to JSON.
    @SuppressWarnings("JBCT-RET-06")
    private static String escapeJson(String value) {
        if (value == null) {
            return "";
        }

        return value.replace("\\", "\\\\")
                    .replace("\"", "\\\"")
                    .replace("\n", "\\n")
                    .replace("\r", "\\r")
                    .replace("\t", "\\t");
    }

    /// An entry whose `"type"` this CLI cannot interpret. `type` is empty when the field is absent. The
    /// operator's way out is the CLI version that wrote the file, or repairing the entry by hand.
    record UnknownResourceType(String type, String message) implements Cause {
        static final Fn1<UnknownResourceType, String> FACTORY = Causes.forOneValue("Unknown or missing resource type '%s' in bootstrap-state.json; refusing to load a ledger entry this CLI cannot interpret, since re-saving would drop the handle on a resource that may still be billing",
                                                                                   UnknownResourceType::new);
    }

    /// An entry of a known `type` whose id field is absent or blank.
    record BlankResourceId(String type, String field, String message) implements Cause {
        static final Fn2<BlankResourceId, String, String> FACTORY = Causes.forTwoValues("Unusable %s entry in bootstrap-state.json; refusing to load a ledger entry with no %s, since destroy would hand an empty id to the provider",
                                                                                        BlankResourceId::new);
    }

    record ParseError(Throwable cause) implements Cause.HoldsThrowable {
        @Override
        public String message() {
            return "Failed to parse bootstrap state JSON: " + cause.getMessage();
        }
    }
}
