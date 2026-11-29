// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.environment.gcp;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.nio.charset.StandardCharsets;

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
import org.pragmatica.cloud.gcp.GcpClient;
import org.pragmatica.cloud.gcp.GcpError;
import org.pragmatica.cloud.gcp.api.InsertInstanceRequest;
import org.pragmatica.cloud.gcp.api.InsertInstanceRequest.AccessConfig;
import org.pragmatica.cloud.gcp.api.InsertInstanceRequest.Disk;
import org.pragmatica.cloud.gcp.api.InsertInstanceRequest.InitializeParams;
import org.pragmatica.cloud.gcp.api.InsertInstanceRequest.Metadata;
import org.pragmatica.cloud.gcp.api.InsertInstanceRequest.MetadataItem;
import org.pragmatica.cloud.gcp.api.InsertInstanceRequest.NetworkInterfaceConfig;
import org.pragmatica.cloud.gcp.api.Instance;
import org.pragmatica.cloud.gcp.api.Operation;
import org.pragmatica.cloud.gcp.api.SetLabelsRequest;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.pragmatica.lang.Option.option;
import static org.pragmatica.lang.Result.success;
import static org.pragmatica.lang.utils.Causes.cause;


public record GcpComputeProvider(GcpClient client, GcpEnvironmentConfig config) implements ComputeProvider {
    private static final Logger log = LoggerFactory.getLogger(GcpComputeProvider.class);
    private static final String MANAGED_LABEL_KEY = "aether-managed";
    private static final String MANAGED_LABEL_VALUE = "true";
    private static final String NODE_ID_LABEL = "aether-node-id";

    public static Result<GcpComputeProvider> gcpComputeProvider(GcpClient client, GcpEnvironmentConfig config) {
        return success(new GcpComputeProvider(client, config));
    }

    @Override
    public ProviderDefaults providerDefaults() {
        return ProviderDefaults.providerDefaults(config.machineType(),
                                                 config.sourceImage(),
                                                 "",
                                                 "",
                                                 option(config.userData()),
                                                 true);
    }

    /// Translate a fully-resolved [ProvisionRequest] into a GCP insert-instance call.
    /// [ProvisionRequest#resolve] has already applied the machine-type / image / zone / user-data
    /// precedence (#442, #459), so this consumes those fields verbatim — no provider-side
    /// re-derivation. The resolved instanceSize becomes the machine type and the resolved image
    /// becomes the boot-disk source image (both were previously DROPPED here in favor of the
    /// config defaults — this is the fix). A SPOT request is REJECTED loud: GCP's
    /// [InsertInstanceRequest] carries no provisioningModel field on this client, so honoring a
    /// spot request silently would provision an on-demand instance — the exact silent-downgrade
    /// this surface eliminates.
    @Override
    public Promise<InstanceInfo> createFrom(ProvisionRequest request) {
        var unsupported = request.refuseOperationId("gcp");

        if (unsupported.isPresent()) {
            return unsupported.unwrap()
                              .promise();
        }

        if (request.market() instanceof InstanceType.Spot) {
            return SPOT_UNSUPPORTED.promise();
        }

        var zone = Option.some(request.zone().isBlank()
                               ? config.gcpConfig().zone()
                               : request.zone());
        var userData = request.userData().or("");
        var labels = labelsFor(request.context());
        var insert = buildInsertRequest(request.instanceSize(), request.image(), zone, userData, labels);

        return client.insertInstance(insert)
                     .flatMap(GcpComputeProvider::ensureOperationAccepted)
                     .flatMap(_ -> confirmRunning(pendingInstance(insert),
                                                  ReadinessPolicy.cloudDefault()))
                     .onFailure(GcpComputeProvider::logProvisionFailureRollbackGap)
                     .mapError(cause -> toProvisionError(request.instanceSize(),
                                                         zone.or(""),
                                                         cause));
    }

    /// GCP answers a rejected insert with a 200 whose [Operation] carries an `error` member (quota, invalid
    /// resource, ...). Only an error already present on the response is read here: the insert is not
    /// polled to completion, so a failure that GCP reports later still surfaces as a readiness timeout.
    private static Promise<Operation> ensureOperationAccepted(Operation operation) {
        return operation.failure()
                        .fold(() -> Promise.success(operation),
                              message -> cause("GCP insert operation " + operation.name()
                                              + " reported an error: " + message).promise());
    }

    private InstanceInfo pendingInstance(InsertInstanceRequest request) {
        var zone = request.zoneOverride().or(config.gcpConfig().zone());

        return new InstanceInfo(new InstanceId(zone + "/" + request.name()),
                                InstanceStatus.PROVISIONING,
                                List.of(),
                                InstanceType.ON_DEMAND,
                                request.labels(),
                                Option.option(request.labels().get(NODE_ID_LABEL)),
                                Option.none());
    }

    /// GCP's [InsertInstanceRequest] exposes no `provisioningModel=SPOT` field on this client, so a
    /// spot arm cannot be assembled here. A SPOT request must fail loud rather than silently
    /// downgrade to an on-demand instance.
    private static final Cause SPOT_UNSUPPORTED = EnvironmentError.provisionFailed(new RuntimeException("GCP spot (provisioningModel=SPOT) provisioning is not yet implemented on this client; a SPOT request must not silently downgrade to on-demand"));

    /// A blank resolved zone requests the provider's client-level default placement; a concrete
    /// zone is threaded onto the insert request as the per-instance override.
    private static Option<String> zoneOverride(String zone) {
        return zone.isBlank()
               ? Option.empty()
               : Option.some(zone);
    }

    /// Rollback acknowledgment for GCP provisions. `insertInstance` starts a long-running
    /// [Operation]: the call returning does not mean the VM exists, and the operation may
    /// still fail after it (only an error already on the response is read, see
    /// [#ensureOperationAccepted]). Post-create readiness confirmation (confirmRunning,
    /// infra-readiness only) can also surface a VM that never reached RUNNING. Such an
    /// orphan IS a real resource and is not deleted here; cleanup is owned at a higher
    /// layer (CTM auto-heal terminate), so surface a WARN so operators can correlate.
    private static void logProvisionFailureRollbackGap(Cause cause) {
        log.warn("GCP provision failed ({}); no instance-side rollback issued (insertInstance is a long-running operation, a VM may exist) — relying on caller to retry or sweep",
                 cause.message());
    }

    @Override
    public Promise<Unit> terminate(InstanceId instanceId) {
        return client.deleteInstance(instanceId.value())
                     .mapError(cause -> toTerminateError(instanceId, cause));
    }

    @Override
    public Promise<List<InstanceInfo>> listInstances() {
        return client.listAllInstances("")
                     .map(GcpComputeProvider::toInstanceInfoList)
                     .mapError(GcpComputeProvider::toListInstancesError);
    }

    @Override
    public Promise<List<InstanceInfo>> listInstances(Map<String, String> tagFilter) {
        return client.listAllInstances(toLabelFilter(tagFilter))
                     .map(GcpComputeProvider::toInstanceInfoList)
                     .mapError(GcpComputeProvider::toListInstancesError);
    }

    @Override
    public Promise<InstanceInfo> instanceStatus(InstanceId instanceId) {
        return client.getInstance(instanceId.value())
                     .map(GcpComputeProvider::toInstanceInfo)
                     .mapError(cause -> toStatusError(instanceId, cause));
    }

    @Override
    public Promise<Unit> applyTags(InstanceId id, Map<String, String> tags) {
        return client.getInstance(id.value())
                     .flatMap(instance -> setLabelsOnInstance(id.value(),
                                                              instance,
                                                              tags));
    }

    private Promise<Unit> setLabelsOnInstance(String instanceName, Instance instance, Map<String, String> tags) {
        var fingerprint = extractLabelFingerprint(instance);

        return client.setLabels(instanceName,
                                new SetLabelsRequest(tags, fingerprint))
                     .mapToUnit();
    }

    private static String extractLabelFingerprint(Instance instance) {
        return "";
    }

    private InsertInstanceRequest buildInsertRequest(String machineType,
                                                     String image,
                                                     Option<String> zoneOverride,
                                                     String userData,
                                                     Map<String, String> labels) {
        var name = generateInstanceName(labels);
        var disk = buildBootDisk(image,
                                 zoneOverride.or(config.gcpConfig().zone()));
        var networkInterface = buildNetworkInterface();
        var metadata = buildMetadata(userData);

        return new InsertInstanceRequest(name,
                                         zonalResource(zoneOverride.or(config.gcpConfig().zone()),
                                                       "machineTypes",
                                                       machineType),
                                         List.of(disk),
                                         List.of(networkInterface),
                                         labels,
                                         metadata,
                                         zoneOverride);
    }

    private static Map<String, String> labelsFor(ProvisionContext ctx) {
        var labels = new java.util.HashMap<String, String>();

        labels.put(MANAGED_LABEL_KEY, MANAGED_LABEL_VALUE);
        resolveClusterName(ctx).onPresent(name -> labels.put("aether-cluster", name.value()));
        if (!ctx.role().isEmpty()) {
            labels.put("aether-role", ctx.role());
        }
        // Unconditional: SourceName cannot be blank, so the historical emptiness guard here was dead.
        labels.put("aether-source",
                   ctx.sourceName().value());
        labels.put(NODE_ID_LABEL, ctx.resolveNodeId());
        labels.putAll(ctx.extraTags());

        return Map.copyOf(labels);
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

    private Disk buildBootDisk(String image, String zone) {
        return new Disk(true, true, new InitializeParams(image, 20, zonalResource(zone, "diskTypes", "pd-standard")));
    }

    private static String zonalResource(String zone, String collection, String name) {
        return name.contains("/")
               ? name
               : "zones/" + zone + "/" + collection + "/" + name;
    }

    private NetworkInterfaceConfig buildNetworkInterface() {
        return new NetworkInterfaceConfig(config.network(),
                                          config.subnetwork(),
                                          List.of(new AccessConfig("External NAT", "ONE_TO_ONE_NAT")));
    }

    private Metadata buildMetadata(String userData) {
        return new Metadata(List.of(new MetadataItem("startup-script", userData)));
    }

    private static String generateInstanceName(Map<String, String> labels) {
        var identity = labels.getOrDefault("aether-cluster", "")
                     + "/" + labels.getOrDefault("aether-source", "")
                     + "/" + labels.get(NODE_ID_LABEL);

        return "aether-" + UUID.nameUUIDFromBytes(identity.getBytes(StandardCharsets.UTF_8));
    }

    static InstanceInfo toInstanceInfo(Instance instance) {
        var labels = safeLabels(instance);

        return new InstanceInfo(new InstanceId(instanceReference(instance)),
                                mapStatus(instance.status()),
                                collectAddresses(instance),
                                InstanceType.ON_DEMAND,
                                labels,
                                Option.option(labels.get(NODE_ID_LABEL)),
                                Option.option(instance.zone()).map(zone -> zone.substring(zone.lastIndexOf('/') + 1)));
    }

    private static String instanceReference(Instance instance) {
        return Option.option(instance.zone())
                     .filter(zone -> !zone.isBlank())
                     .map(zone -> zone.substring(zone.lastIndexOf('/') + 1) + "/" + instance.name())
                     .or(instance.name());
    }

    private static Map<String, String> safeLabels(Instance instance) {
        return option(instance.labels()).or(Map.of());
    }

    private static List<InstanceInfo> toInstanceInfoList(List<Instance> instances) {
        return instances.stream()
                        .map(GcpComputeProvider::toInstanceInfo)
                        .toList();
    }

    /// Compute Engine's documented `Instance.status` values (GCP's `TERMINATED` is a stopped instance, not a
    /// deleted one). `REPAIRING`, and any value not listed here, map to [InstanceStatus#UNKNOWN] (#1049):
    /// reading them as terminated drops an auto-heal replacement that still exists.
    static InstanceStatus mapStatus(String gcpStatus) {
        return switch (gcpStatus) {
            case "PROVISIONING", "STAGING", "PENDING" -> InstanceStatus.PROVISIONING;
            case "RUNNING" -> InstanceStatus.RUNNING;
            case "STOPPING", "TERMINATED", "SUSPENDED", "SUSPENDING", "PENDING_STOP", "STOPPED", "DEPROVISIONING" -> InstanceStatus.STOPPING;
            default -> InstanceStatus.UNKNOWN;
        };
    }

    static List<String> collectAddresses(Instance instance) {
        return option(instance.networkInterfaces()).map(GcpComputeProvider::extractIpsFromInterfaces)
                     .or(List.of());
    }

    private static List<String> extractIpsFromInterfaces(List<Instance.NetworkInterface> interfaces) {
        return interfaces.stream()
                         .map(Instance.NetworkInterface::networkIP)
                         .toList();
    }

    /// Provider-agnostic node-id key upper layers select by (`NodeLifecycleManager.NODE_ID_TAG`). GCP label
    /// keys admit no `.`, and this provider STAMPS the hyphenated [#NODE_ID_LABEL], so the dotted key is
    /// rewritten here or a node-id lookup matches nothing and an existing instance reads as ABSENT — which
    /// the auto-heal in-flight tracker would take as a deletion (#1049). Mirrors
    /// `HetznerComputeProvider.translateKeys`.
    static final String UPPER_LAYER_NODE_ID_TAG = "aether.node-id";

    static String toLabelFilter(Map<String, String> tagFilter) {
        return translateKeys(tagFilter).entrySet()
                            .stream()
                            .map(GcpComputeProvider::toLabelFilterEntry)
                            .reduce(GcpComputeProvider::combineWithAnd)
                            .orElse("");
    }

    private static String toLabelFilterEntry(Map.Entry<String, String> entry) {
        return "labels." + entry.getKey() + "=" + entry.getValue();
    }

    private static String combineWithAnd(String a, String b) {
        return a + " AND " + b;
    }

    static Map<String, String> translateKeys(Map<String, String> tagFilter) {
        if (!tagFilter.containsKey(UPPER_LAYER_NODE_ID_TAG)) {
            return tagFilter;
        }

        var translated = new LinkedHashMap<>(tagFilter);
        var value = translated.remove(UPPER_LAYER_NODE_ID_TAG);

        translated.put(NODE_ID_LABEL, value);

        return translated;
    }

    /// #3413 P8b hop 1: a `404` on the by-id status lookup means the instance is GONE, which is an answer
    /// to "what is this instance's state", not a failure — so it maps to [EnvironmentError.InstanceNotFound]
    /// and the caller can tell "absent" from "the provider could not be asked". Keyed on the status, never
    /// on the code string. Every other failure keeps the [#toProvisionError] mapping; no requested spec is
    /// available on this path, so the blank type and zone are the lookup form.
    private static EnvironmentError toStatusError(InstanceId instanceId, Cause cause) {
        if (cause instanceof GcpError.ApiError apiError && apiError.statusCode() == 404) {
            return EnvironmentError.instanceNotFound(instanceId);
        }

        return toProvisionError("", "", cause);
    }

    /// GCP machine types are retired and their per-zone availability varies, exactly as on Hetzner
    /// (where the incident that motivated this was measured), so a rejection has to name what was
    /// asked for. A blank `zone` here means the insert requested the client-level default placement
    /// — [EnvironmentError.ProvisionFailed] renders that as "not recorded", never as an empty field.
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
