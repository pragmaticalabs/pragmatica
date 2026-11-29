// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.environment.azure;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import org.pragmatica.aether.environment.ClusterName;
import org.pragmatica.aether.environment.ComputeProvider;
import org.pragmatica.aether.environment.EnvironmentError;
import org.pragmatica.aether.environment.InstanceId;
import org.pragmatica.aether.environment.InstanceInfo;
import org.pragmatica.aether.environment.InstanceStatus;
import org.pragmatica.aether.environment.InstanceType;
import org.pragmatica.aether.environment.ProviderDefaults;
import org.pragmatica.aether.environment.ProvisionContext;
import org.pragmatica.aether.environment.ProvisionRequest;
import org.pragmatica.aether.environment.ReadinessPolicy;
import org.pragmatica.cloud.azure.AzureClient;
import org.pragmatica.cloud.azure.AzureError;
import org.pragmatica.cloud.azure.api.CreateVmRequest;
import org.pragmatica.cloud.azure.api.CreateVmRequest.HardwareProfile;
import org.pragmatica.cloud.azure.api.CreateVmRequest.ImageReference;
import org.pragmatica.cloud.azure.api.CreateVmRequest.LinuxConfiguration;
import org.pragmatica.cloud.azure.api.CreateVmRequest.ManagedDisk;
import org.pragmatica.cloud.azure.api.CreateVmRequest.NetworkInterfaceRef;
import org.pragmatica.cloud.azure.api.CreateVmRequest.NetworkProfile;
import org.pragmatica.cloud.azure.api.CreateVmRequest.OsDisk;
import org.pragmatica.cloud.azure.api.CreateVmRequest.OsProfile;
import org.pragmatica.cloud.azure.api.CreateVmRequest.SshConfiguration;
import org.pragmatica.cloud.azure.api.CreateVmRequest.SshPublicKey;
import org.pragmatica.cloud.azure.api.CreateVmRequest.StorageProfile;
import org.pragmatica.cloud.azure.api.CreateVmRequest.VmRequestProperties;
import org.pragmatica.cloud.azure.api.ResourceRow;
import org.pragmatica.cloud.azure.api.VirtualMachine;
import org.pragmatica.cloud.azure.api.VirtualMachine.Status;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.pragmatica.lang.Option.option;
import static org.pragmatica.lang.Result.success;


public record AzureComputeProvider(AzureClient client, AzureEnvironmentConfig config) implements ComputeProvider {
    private static final Logger log = LoggerFactory.getLogger(AzureComputeProvider.class);
    private static final String NODE_ID_TAG = "aether-node-id";

    public static Result<AzureComputeProvider> azureComputeProvider(AzureClient client, AzureEnvironmentConfig config) {
        return success(new AzureComputeProvider(client, config));
    }

    @Override
    public ProviderDefaults providerDefaults() {
        return ProviderDefaults.providerDefaults(config.vmSize(),
                                                 config.image(),
                                                 "",
                                                 "",
                                                 option(config.userData()),
                                                 true);
    }

    /// Translate a fully-resolved [ProvisionRequest] into an Azure create-VM call.
    /// [ProvisionRequest#resolve] has already applied the vm-size / image / zone / user-data
    /// precedence (#442, #459), so this consumes those fields verbatim — no provider-side
    /// re-derivation. The pre-W1 `provision(ProvisionSpec)` path DROPPED the spec's instance size
    /// and image and always created from `config.vmSize()` / `config.image()`; consuming
    /// [ProvisionRequest#instanceSize] and [ProvisionRequest#image] here is the fix for that
    /// silent-drop. A SPOT request is REJECTED loud: Azure's [CreateVmRequest] / [VmRequestProperties]
    /// carries no priority=Spot / evictionPolicy field, so no spot arm can be built and honoring the
    /// request silently would provision an on-demand VM — the exact silent-downgrade class this
    /// surface eliminates.
    @Override
    public Promise<InstanceInfo> createFrom(ProvisionRequest request) {
        var unsupported = request.refuseOperationId("azure");

        if (unsupported.isPresent()) {
            return unsupported.unwrap()
                              .promise();
        }

        if (request.market() instanceof InstanceType.Spot) {
            return SPOT_UNSUPPORTED.promise();
        }

        return client.createVm(buildCreateRequest(request.instanceSize(),
                                                  request.image(),
                                                  zonesFor(request.zone()),
                                                  tagsFor(request.context()),
                                                  request.userData().or("")))
                     .map(AzureComputeProvider::toInstanceInfo)
                     .flatMap(info -> confirmRunning(info,
                                                     ReadinessPolicy.cloudDefault()))
                     .onFailure(AzureComputeProvider::logProvisionFailureRollbackGap)
                     .mapError(cause -> toProvisionError(request.instanceSize(),
                                                         request.zone(),
                                                         cause));
    }

    /// Azure has no spot arm on this client — [CreateVmRequest.VmRequestProperties] exposes no
    /// priority=Spot / evictionPolicy field — so a SPOT request reaching this provider cannot be
    /// honored and must fail loud rather than silently provision an on-demand VM.
    private static final Cause SPOT_UNSUPPORTED = EnvironmentError.provisionFailed(new RuntimeException("Azure spot (priority=Spot + evictionPolicy) provisioning is not yet implemented on this client; a SPOT request must not silently downgrade to on-demand"));

    /// Rollback acknowledgment for Azure provisions. `createVm` is atomic — failure
    /// returns no resource, success returns a `VirtualMachine` whose tags were bundled
    /// into the create request. Post-create readiness confirmation (confirmRunning,
    /// infra-readiness only) can now surface a VM that never reached RUNNING; that orphan
    /// IS a real resource and its cleanup is owned at a higher layer (CTM auto-heal
    /// deleteVm). Surface a WARN so operators can correlate failures with any orphan.
    private static void logProvisionFailureRollbackGap(Cause cause) {
        log.warn("Azure provision failed ({}); no VM-side rollback issued because createVm is atomic — relying on caller to retry or sweep",
                 cause.message());
    }

    @Override
    public Promise<Unit> terminate(InstanceId instanceId) {
        return client.deleteVm(instanceId.value())
                     .mapError(cause -> toTerminateError(instanceId, cause));
    }

    @Override
    public Promise<List<InstanceInfo>> listInstances() {
        return client.listVms()
                     .map(AzureComputeProvider::toInstanceInfoList)
                     .mapError(AzureComputeProvider::toListInstancesError);
    }

    @Override
    public Promise<InstanceInfo> instanceStatus(InstanceId instanceId) {
        return client.getVm(instanceId.value())
                     .map(AzureComputeProvider::toInstanceInfo)
                     .mapError(cause -> toStatusError(instanceId, cause));
    }

    @Override
    public Promise<Unit> applyTags(InstanceId id, Map<String, String> tags) {
        return client.updateTags(id.value(),
                                 tags)
                     .mapToUnit();
    }

    @Override
    public Promise<List<InstanceInfo>> listInstances(Map<String, String> tagFilter) {
        return client.queryResources(buildTagFilterQuery(tagFilter))
                     .map(AzureComputeProvider::toInstanceInfoListFromRows)
                     .mapError(AzureComputeProvider::toListInstancesError);
    }

    private CreateVmRequest buildCreateRequest(String vmSize,
                                               String image,
                                               List<String> zones,
                                               Map<String, String> tags,
                                               String userData) {
        var name = generateVmName();
        var imageRef = parseImageUrn(image);
        var hardware = new HardwareProfile(vmSize);
        var storage = new StorageProfile(imageRef, new OsDisk("FromImage", new ManagedDisk("Standard_LRS")));
        var sshKey = new SshPublicKey("/home/" + config.adminUsername() + "/.ssh/authorized_keys", config.sshPublicKey());
        var linux = new LinuxConfiguration(true, new SshConfiguration(List.of(sshKey)));
        var os = new OsProfile(name, config.adminUsername(), linux, encodeCustomData(userData));
        var network = new NetworkProfile(List.of(new NetworkInterfaceRef(config.vnetSubnetId())));
        var properties = new VmRequestProperties(hardware, storage, os, network);

        return CreateVmRequest.createVmRequest(name,
                                               config.azureConfig().location(),
                                               tags,
                                               properties,
                                               zones);
    }

    /// Azure ARM requires `osProfile.customData` to be Base64-encoded cloud-init/userData.
    /// Empty input yields an empty string so the NON_EMPTY-annotated field is omitted from
    /// the request body entirely (preserves prior behaviour when no userData is supplied).
    private static String encodeCustomData(String userData) {
        return userData.isEmpty()
               ? ""
               : Base64.getEncoder().encodeToString(userData.getBytes(StandardCharsets.UTF_8));
    }

    private static Map<String, String> tagsFor(ProvisionContext ctx) {
        var tags = new java.util.HashMap<String, String>();

        tags.put("aether-managed", "true");
        resolveClusterName(ctx).onPresent(name -> tags.put("aether-cluster", name.value()));
        if (!ctx.role().isEmpty()) {
            tags.put("aether-role", ctx.role());
        }
        // Unconditional: SourceName cannot be blank, so the historical emptiness guard here was dead.
        tags.put("aether-source",
                 ctx.sourceName().value());
        tags.put(NODE_ID_TAG, ctx.resolveNodeId());
        tags.putAll(ctx.extraTags());

        return Map.copyOf(tags);
    }

    /// Resolution chain: the provisioning context, then `AETHER_CLUSTER_NAME` (the pre-bootstrap
    /// window). Ends [Option#empty] rather than at a placeholder — an unresolved cluster leaves the
    /// `aether-cluster` tag OFF, exactly as the historical empty string did, and never stamps a name
    /// a scoped cleanup sweep would then have to guess at. A value outside the RFC-1035 grammar in
    /// the env var reads as absent here rather than as a name no selector can match.
    private static Option<ClusterName> resolveClusterName(ProvisionContext ctx) {
        return ctx.clusterName()
                  .orElse(() -> ClusterName.maybeClusterName(System.getenv("AETHER_CLUSTER_NAME")));
    }

    /// The resolved zone from a [ProvisionRequest] is already a bare zone name (or `""` for the
    /// provider default placement — [ProvisionRequest#resolve] flattened the placement hint).
    /// Azure's `zones` field is omitted (`NON_EMPTY`) for the empty case.
    private static List<String> zonesFor(String zone) {
        return zone.isBlank()
               ? List.of()
               : List.of(zone);
    }

    private static String generateVmName() {
        return "aether-" + UUID.randomUUID()
                               .toString()
                               .substring(0, 8);
    }

    static ImageReference parseImageUrn(String urn) {
        var parts = urn.split(":");

        return new ImageReference(parts.length > 0
                                  ? parts[0]
                                  : "Canonical",
                                  parts.length > 1
                                  ? parts[1]
                                  : "0001-com-ubuntu-server-jammy",
                                  parts.length > 2
                                  ? parts[2]
                                  : "22_04-lts-gen2",
                                  parts.length > 3
                                  ? parts[3]
                                  : "latest");
    }

    static InstanceInfo toInstanceInfo(VirtualMachine vm) {
        var tags = safeTags(vm);

        return new InstanceInfo(new InstanceId(vm.name()),
                                mapStatus(vm),
                                List.of(),
                                InstanceType.ON_DEMAND,
                                tags,
                                Option.option(tags.get(NODE_ID_TAG)),
                                Option.option(vm.zones()).flatMap(zones -> Option.from(zones.stream().findFirst())));
    }

    static InstanceInfo toInstanceInfoFromRow(ResourceRow row) {
        var tags = safeTags(row);

        return new InstanceInfo(new InstanceId(row.name()),
                                mapRowStatus(row),
                                List.of(),
                                InstanceType.ON_DEMAND,
                                tags,
                                Option.option(tags.get(NODE_ID_TAG)),
                                Option.option(row.zones()).flatMap(zones -> Option.from(zones.stream().findFirst())));
    }

    private static Map<String, String> safeTags(VirtualMachine vm) {
        return option(vm.tags()).or(Map.of());
    }

    private static Map<String, String> safeTags(ResourceRow row) {
        return option(row.tags()).or(Map.of());
    }

    /// Provider-agnostic node-id key upper layers select by (`NodeLifecycleManager.NODE_ID_TAG`). This
    /// provider STAMPS the hyphenated [#NODE_ID_TAG], so a lookup written as `Map.of("aether.node-id", id)`
    /// must be rewritten here or it matches nothing and an existing VM reads as ABSENT — which the
    /// auto-heal in-flight tracker would take as a deletion (#1049). Mirrors
    /// `HetznerComputeProvider.translateKeys`.
    static final String UPPER_LAYER_NODE_ID_TAG = "aether.node-id";

    static String buildTagFilterQuery(Map<String, String> tagFilter) {
        var baseQuery = "Resources | where type == \"microsoft.compute/virtualmachines\"";
        var tagClauses = translateKeys(tagFilter).entrySet()
                                      .stream()
                                      .map(AzureComputeProvider::toTagClause)
                                      .collect(Collectors.joining(" "));

        return baseQuery + tagClauses;
    }

    private static String toTagClause(Map.Entry<String, String> entry) {
        return " | where tags[\"" + entry.getKey() + "\"] == \"" + entry.getValue() + "\"";
    }

    static Map<String, String> translateKeys(Map<String, String> tagFilter) {
        if (!tagFilter.containsKey(UPPER_LAYER_NODE_ID_TAG)) {
            return tagFilter;
        }

        var translated = new LinkedHashMap<>(tagFilter);
        var value = translated.remove(UPPER_LAYER_NODE_ID_TAG);

        translated.put(NODE_ID_TAG, value);

        return translated;
    }

    private static List<InstanceInfo> toInstanceInfoList(List<VirtualMachine> vms) {
        return vms.stream()
                  .map(AzureComputeProvider::toInstanceInfo)
                  .toList();
    }

    private static List<InstanceInfo> toInstanceInfoListFromRows(List<ResourceRow> rows) {
        return rows.stream()
                   .map(AzureComputeProvider::toInstanceInfoFromRow)
                   .toList();
    }

    /// #1049 — status of a VM as Resource Graph lists it. Previously hard-coded RUNNING, which made every
    /// stopped, deallocated or failed VM read as present to the auto-heal tracker. Power state first, then
    /// provisioning state, exactly as [#mapStatus] reads a VM: provisioning state reflects only the last
    /// control-plane operation, so a running VM whose last tag update failed is still running. Neither
    /// present → [InstanceStatus#UNKNOWN].
    static InstanceStatus mapRowStatus(ResourceRow row) {
        var properties = Option.<Map<?, ?>> option(row.properties()).or(Map.of());

        return rowPowerStateCode(properties).map(AzureComputeProvider::powerStateToStatus)
                                .or(() -> rowProvisioningStatus(properties));
    }

    /// The row's provisioning state, mapped; [InstanceStatus#UNKNOWN] when the row carries none.
    private static InstanceStatus rowProvisioningStatus(Map<?, ?> properties) {
        return rowProvisioningState(properties).map(AzureComputeProvider::provisioningStateToStatus)
                                   .or(InstanceStatus.UNKNOWN);
    }

    /// Resource Graph carries a VM's power state at `properties.extended.instanceView.powerState.code`.
    private static Option<String> rowPowerStateCode(Map<?, ?> properties) {
        return nestedMap(properties, "extended").flatMap(extended -> nestedMap(extended, "instanceView"))
                        .flatMap(instanceView -> nestedMap(instanceView, "powerState"))
                        .flatMap(powerState -> text(powerState, "code"));
    }

    private static Option<String> rowProvisioningState(Map<?, ?> properties) {
        return text(properties, "provisioningState");
    }

    private static Option<Map<?, ?>> nestedMap(Map<?, ?> map, String key) {
        return option(map.get(key)).filter(Map.class::isInstance)
                     .map(value -> (Map<?, ?>) value);
    }

    private static Option<String> text(Map<?, ?> map, String key) {
        return option(map.get(key)).filter(String.class::isInstance)
                     .map(String.class::cast);
    }

    static InstanceStatus mapStatus(VirtualMachine vm) {
        return option(vm.properties()).flatMap(AzureComputeProvider::extractPowerState)
                     .map(AzureComputeProvider::powerStateToStatus)
                     .or(provisioningStateToStatus(vm));
    }

    private static Option<String> extractPowerState(VirtualMachine.VmProperties props) {
        return option(props.instanceView()).flatMap(iv -> option(iv.statuses()))
                     .flatMap(AzureComputeProvider::findPowerStateCode);
    }

    private static Option<String> findPowerStateCode(List<Status> statuses) {
        return Option.from(statuses.stream().filter(AzureComputeProvider::isPowerState).map(Status::code).findFirst());
    }

    private static boolean isPowerState(Status status) {
        return option(status.code()).map(c -> c.startsWith("PowerState/"))
                     .or(false);
    }

    private static InstanceStatus powerStateToStatus(String code) {
        return switch (code) {
            case "PowerState/running" -> InstanceStatus.RUNNING;
            case "PowerState/deallocated", "PowerState/stopped" -> InstanceStatus.STOPPING;
            case "PowerState/starting" -> InstanceStatus.PROVISIONING;
            case "PowerState/deallocating", "PowerState/stopping" -> InstanceStatus.STOPPING;
            default -> InstanceStatus.UNKNOWN;
        };
    }

    private static InstanceStatus provisioningStateToStatus(VirtualMachine vm) {
        return option(vm.properties()).flatMap(properties -> option(properties.provisioningState()))
                     .map(AzureComputeProvider::provisioningStateToStatus)
                     .or(InstanceStatus.UNKNOWN);
    }

    /// Azure's documented VM provisioning states. `Failed` reads as stopping, which the auto-heal tracker
    /// classifies as a failed replacement. Any state not listed here (e.g. `Canceled`) maps to
    /// [InstanceStatus#UNKNOWN] (#1049).
    private static InstanceStatus provisioningStateToStatus(String state) {
        return switch (state) {
            case "Succeeded" -> InstanceStatus.RUNNING;
            case "Creating", "Updating" -> InstanceStatus.PROVISIONING;
            case "Deleting", "Failed" -> InstanceStatus.STOPPING;
            default -> InstanceStatus.UNKNOWN;
        };
    }

    /// #3413 P8b hop 1: a `404` on the by-id status lookup means the VM is GONE, which is an answer
    /// to "what is this instance's state", not a failure — so it maps to [EnvironmentError.InstanceNotFound]
    /// and the caller can tell "absent" from "the provider could not be asked". Azure answers a missing
    /// VM with more than one code string (`ResourceNotFound`, `NotFound`), so the mapping keys on the
    /// status, never on the code. Every other failure keeps the [#toProvisionError] mapping; no requested
    /// spec is available on this path, so the blank type and zone are the lookup form.
    private static EnvironmentError toStatusError(InstanceId instanceId, Cause cause) {
        if (cause instanceof AzureError.ApiError apiError && apiError.statusCode() == 404) {
            return EnvironmentError.instanceNotFound(instanceId);
        }

        return toProvisionError("", "", cause);
    }

    /// Azure VM sizes are retired and their per-region availability varies, exactly as on Hetzner
    /// (where the incident that motivated this was measured), so a rejection has to name what was
    /// asked for — `SkuNotAvailable` names the sku but not the region it was refused in.
    private static EnvironmentError toProvisionError(String instanceType, String zone, Cause cause) {
        // #1111: the VM EXISTS (it was created, then failed readiness): the typed cause reaches the caller, never flattened into a rejection.
        if (cause instanceof EnvironmentError.ProvisionReadinessTimeout timeout) {
            return timeout;
        }

        return EnvironmentError.provisionFailed(instanceType, zone, new RuntimeException(cause.message()));
    }

    private static EnvironmentError toTerminateError(InstanceId instanceId, Cause cause) {
        return EnvironmentError.terminateFailed(instanceId, new RuntimeException(cause.message()));
    }

    private static EnvironmentError toListInstancesError(Cause cause) {
        return EnvironmentError.listInstancesFailed(new RuntimeException(cause.message()));
    }
}
