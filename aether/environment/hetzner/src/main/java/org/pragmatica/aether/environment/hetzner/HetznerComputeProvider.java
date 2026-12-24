// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.environment.hetzner;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.pragmatica.aether.environment.ClusterName;
import org.pragmatica.aether.environment.ComputeProvider;
import org.pragmatica.aether.environment.EnvironmentError;
import org.pragmatica.aether.environment.FirewallId;
import org.pragmatica.aether.environment.FirewallName;
import org.pragmatica.aether.environment.IngressHandle;
import org.pragmatica.aether.environment.InstanceId;
import org.pragmatica.aether.environment.InstanceInfo;
import org.pragmatica.aether.environment.InstanceStatus;
import org.pragmatica.aether.environment.InstanceType;
import org.pragmatica.aether.environment.OperationId;
import org.pragmatica.aether.environment.ProviderDefaults;
import org.pragmatica.aether.environment.ProvisionContext;
import org.pragmatica.aether.environment.ProvisionRequest;
import org.pragmatica.aether.environment.ReadinessPolicy;
import org.pragmatica.aether.environment.SourceName;
import org.pragmatica.cloud.hetzner.HetznerClient;
import org.pragmatica.cloud.hetzner.HetznerError;
import org.pragmatica.cloud.hetzner.api.Firewall;
import org.pragmatica.cloud.hetzner.api.Firewall.CreateFirewallRequest;
import org.pragmatica.cloud.hetzner.api.Server;
import org.pragmatica.cloud.hetzner.api.Server.CreateServerRequest;
import org.pragmatica.cloud.hetzner.api.SshKey;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.Verify;
import org.pragmatica.lang.parse.Number;
import org.pragmatica.lang.utils.Causes;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.pragmatica.lang.Option.option;
import static org.pragmatica.lang.Result.success;


public record HetznerComputeProvider(HetznerClient client, HetznerEnvironmentConfig config) implements ComputeProvider {
    private static final Logger log = LoggerFactory.getLogger(HetznerComputeProvider.class);

    public static Result<HetznerComputeProvider> hetznerComputeProvider(HetznerClient client,
                                                                        HetznerEnvironmentConfig config) {
        return success(new HetznerComputeProvider(client, config));
    }

    /// G1-a: the server is named by the request's [OperationId], and Hetzner refuses a second server with an existing name,
    /// atomically (P-G1 A2, A3).
    @Override
    public boolean honoursOperationId() {
        return true;
    }

    @Override
    public ProviderDefaults providerDefaults() {
        return ProviderDefaults.providerDefaults(config.serverType(),
                                                 config.image(),
                                                 DEFAULT_IMAGE,
                                                 config.region(),
                                                 option(config.userData()),
                                                 true);
    }

    /// Translate a fully-resolved [ProvisionRequest] into a Hetzner create-server call.
    /// [ProvisionRequest#resolve] has already applied the server-type / image / zone / user-data
    /// precedence (#442, #459), so this consumes those fields verbatim — no provider-side
    /// re-derivation. SSH-key ids stay resolved provider-side (an async account lookup) but are now
    /// scoped to THIS cluster (RFC-0016 W3 §3.2–3.3): the lookup filters the cluster-scoped
    /// `aether-bootstrap-<cluster>` name prefix derived from the persisted cluster name — never the
    /// old account-wide bare prefix. A SPOT request is REJECTED loud: Hetzner has no spot product, so
    /// honoring it silently would provision an on-demand server — the exact silent-downgrade class
    /// this surface eliminates.
    @Override
    public Promise<InstanceInfo> createFrom(ProvisionRequest request) {
        if (request.market() instanceof InstanceType.Spot) {
            return SPOT_UNSUPPORTED.promise();
        }

        if (!Verify.Is.present(request.zone())) {
            return REGION_UNRESOLVED.promise();
        }

        return requireClusterName(request.context()).fold(Cause::promise,
                                                          clusterName -> createLabelled(request, clusterName));
    }

    private Promise<InstanceInfo> createLabelled(ProvisionRequest request, ClusterName clusterName) {
        var nodeId = request.context().resolveNodeId();

        return operationIdOf(request, clusterName, nodeId).async()
                            .flatMap(operation -> createAndConfirm(request,
                                                                   operation,
                                                                   labelsFor(request.context(),
                                                                             clusterName,
                                                                             nodeId,
                                                                             operation)))
                            .mapError(cause -> toProvisionError(request.instanceSize(),
                                                                request.zone(),
                                                                cause));
    }

    /// The identity of this create: the request's operation id, else `<cluster>-<nodeId>` ([OperationId#forNode]) for the cluster this
    /// create resolved. The node id is resolved ONCE by the caller (a self-minted one differs per resolution), because the server name,
    /// the `aether-node-id` label and the `aether.op` label must describe one create. An id outside the [OperationId] grammar (a cluster
    /// name too long for it included) is refused: a name the provider cannot deduplicate on is not a fallback to take silently.
    private static Result<OperationId> operationIdOf(ProvisionRequest request, ClusterName clusterName, String nodeId) {
        return request.operationId()
                      .fold(() -> requireOperationId(clusterName, nodeId),
                            Result::success);
    }

    private static Result<OperationId> requireOperationId(ClusterName clusterName, String nodeId) {
        return OperationId.forNode(clusterName, nodeId).mapError(cause -> Causes.cause("Refusing to provision: node id '" + nodeId
                                                                                      + "' of cluster '" + clusterName.value()
                                                                                      + "' cannot name a Hetzner server",
                                                                                       Option.some(cause)));
    }

    /// RFC-0017 C2 — a VM whose cluster cannot be identified MUST NOT be created.
    ///
    /// The label is the ONLY handle teardown has on a cluster-provisioned node: it is not recorded
    /// in `bootstrap-state.json`, so `aether cluster destroy` finds it by sweeping
    /// `aether-cluster=<name>`. A server stamped `aether-cluster=unknown` is invisible to that sweep
    /// and to every scoped cleanup path — a permanent, billable orphan that only an account-wide
    /// reap would catch, and account-wide reaps are what destroyed the standing `test-pg` VM (#572).
    ///
    /// Failing here costs one loud provisioning error at the only moment the problem is cheap to
    /// fix. [#resolveClusterName]'s `AETHER_CLUSTER_NAME` fallback is retained — it covers the
    /// genuine pre-bootstrap window — so this fires only when context, env AND provider config are
    /// all silent, which means nothing downstream could have attributed the server either.
    ///
    /// The refusal is now the EMPTY case of [#resolveClusterName], not a comparison against a magic
    /// `"unknown"` string. That string is itself a valid cluster name under the grammar, so the old
    /// gate could not tell an unresolved cluster from one an operator had actually named `unknown` —
    /// and it refused the second, correctly-attributed one.
    private Result<ClusterName> requireClusterName(ProvisionContext ctx) {
        return resolveClusterName(ctx).toResult(CLUSTER_NAME_UNRESOLVED);
    }

    private static final Cause CLUSTER_NAME_UNRESOLVED = EnvironmentError.provisionFailed(new RuntimeException("Refusing to provision: no cluster name resolved from the provisioning context, AETHER_CLUSTER_NAME, "
                                                                                                              + "or the provider config. The server would carry no aether-cluster label, which no scoped "
                                                                                                              + "cleanup can find — it would leak as a billable orphan. Set the cluster name on the provisioning "
                                                                                                              + "context (bootstrap/CTM) or export AETHER_CLUSTER_NAME."));

    /// #992 — a blank region never reaches the wire as `"location":""`. `cluster init` requires an explicit
    /// region, but a config written by any other means reaches this provider too, and Hetzner is the one
    /// provider whose placement is not already a required credential (AWS/GCP/Azure refuse a blank region at
    /// factory construction). The check sits here, at the create-server call, rather than in the factory:
    /// cleanup and discovery build this provider without a region and never place a server. Aether never
    /// picks a jurisdiction on the operator's behalf.
    private static final Cause REGION_UNRESOLVED = EnvironmentError.provisionFailed(new RuntimeException("Refusing to provision: no Hetzner region resolved — neither the placement nor `[cloud.compute] region` "
                                                                                                        + "names a location, so the server would be created with an empty location and land wherever "
                                                                                                        + "Hetzner chooses. Set the source's region (e.g. `region = \"fsn1\"`)."));

    /// Hetzner offers no spot/preemptible product. PF-16 ([ClusterBootstrapConfigValidator]) already
    /// rejects a spot sub-table on Hetzner at parse, so a SPOT request reaching this provider is a
    /// bug — the rejection makes the guarantee structural instead of dependent on a distant validator.
    private static final Cause SPOT_UNSUPPORTED = EnvironmentError.provisionFailed(new RuntimeException("Hetzner offers no spot/preemptible product; spot sub-tables are rejected at validation (PF-16) — "
                                                                                                       + "a SPOT request reaching this provider is a bug"));

    private Promise<InstanceInfo> createAndConfirm(ProvisionRequest request,
                                                   OperationId operation,
                                                   Map<String, String> labels) {
        return buildCreateRequest(request, operation, labels).onSuccess(HetznerComputeProvider::logCreateRequest)
                                 .flatMap(create -> createNamed(create, operation))
                                 .map(HetznerComputeProvider::toInstanceInfo)
                                 .flatMap(info -> confirmRunning(info,
                                                                 ReadinessPolicy.cloudDefault()))
                                 .onFailure(HetznerComputeProvider::logProvisionFailureRollbackGap);
    }

    /// The create, with a refused NAME answered by who holds it. A `uniqueness_error` (HTTP 409, P-G1 A2) means the name is taken: the server
    /// that holds it is looked up by exact name, and it is `AlreadyExists` when it carries this create's cluster and node-id
    /// labels (the create already happened), `NameHeldByOther` when it does not. Neither is ever followed by another create. A
    /// name nobody lists yet (the visibility lag, P-G1 A6) stays the provider's own refusal, which is a failed create, not a retry.
    private Promise<Server> createNamed(CreateServerRequest create, OperationId operation) {
        return client.createServer(create)
                     .fold(result -> result.fold(cause -> nameRefused(create, operation, cause),
                                                 Promise::success));
    }

    private Promise<Server> nameRefused(CreateServerRequest create, OperationId operation, Cause cause) {
        return isNameTaken(cause)
               ? client.listServers()
                       .flatMap(servers -> holderOf(servers, create, operation, cause))
               : cause.promise();
    }

    private static boolean isNameTaken(Cause cause) {
        return cause instanceof HetznerError.ApiError apiError && NAME_TAKEN_CODE.equals(apiError.code());
    }

    private static Promise<Server> holderOf(List<Server> servers,
                                            CreateServerRequest create,
                                            OperationId operation,
                                            Cause refusal) {
        return servers.stream()
                      .filter(server -> create.name()
                                              .equals(server.name()))
                      .findFirst()
                      .map(holder -> holderCause(holder, create, operation))
                      .orElse(refusal)
                      .promise();
    }

    private static Cause holderCause(Server holder, CreateServerRequest create, OperationId operation) {
        return carriesLabelsOf(holder, create)
               ? EnvironmentError.alreadyExists(operation, toInstanceInfo(holder))
               : EnvironmentError.nameHeldByOther(operation,
                                                  new InstanceId(String.valueOf(holder.id())));
    }

    private static boolean carriesLabelsOf(Server holder, CreateServerRequest create) {
        var labels = safeLabels(holder);

        return create.labels()
                     .get(CLUSTER_LABEL)
                     .equals(labels.get(CLUSTER_LABEL)) && create.labels()
                                                                 .get(NODE_ID_LABEL)
                                                                 .equals(labels.get(NODE_ID_LABEL));
    }

    private static final String NAME_TAKEN_CODE = "uniqueness_error";

    /// #442 v2b — operator-visible record of the EXACT labels sent to Hetzner at create time. The
    /// server is created with whatever this map holds, so this line is the ground truth for
    /// "did the VM get aether-cluster/aether-role?" — it distinguishes a provider that stamped them
    /// (any absence is then Hetzner-side) from a caller that supplied an unlabeled context (a wiring
    /// gap). Fires once per provisioned VM (bootstrap seed, CTM replacement, scale) — all
    /// infrequent, so INFO is not hot-path noise.
    ///
    /// #444 residual — the firewall count is on the SAME line for the same reason: it is the ground
    /// truth for "was this VM created firewalled?", and `firewalls=0` means the server accepts ALL
    /// inbound. Reading it here beats inferring it from a later Hetzner console check.
    private static void logCreateRequest(CreateServerRequest request) {
        log.info("Hetzner provision: creating server '{}' (serverType={}) with {} ssh key(s), {} firewall(s) and labels {}",
                 request.name(),
                 request.serverType(),
                 request.sshKeys().size(),
                 request.firewalls().size(),
                 request.labels());
    }

    /// Rollback acknowledgment for Hetzner provisions. `createServer` is atomic from
    /// the provider's perspective — failure means no server allocated, success means
    /// the server exists with labels and userData applied in the same request. Post-create
    /// readiness confirmation (confirmRunning, infra-readiness only) can now surface a
    /// server that never reached RUNNING; that orphan IS a real resource and its cleanup
    /// is owned at a higher layer (CTM auto-heal deleteServer). Surface a WARN so
    /// operators can correlate provision failures with any orphan that DOES surface.
    private static void logProvisionFailureRollbackGap(Cause cause) {
        log.warn("Hetzner provision failed ({}); no server-side rollback issued because createServer is atomic — relying on caller to retry or sweep",
                 cause.message());
    }

    @Override
    public Promise<Unit> terminate(InstanceId instanceId) {
        var serverId = parseServerId(instanceId);
        var result = serverId.async().flatMap(this::destroyServer);

        return mapTerminateError(result, instanceId);
    }

    private static Promise<Unit> mapTerminateError(Promise<Unit> result, InstanceId instanceId) {
        return result.mapError(cause -> toTerminateError(instanceId, cause));
    }

    @Override
    public Promise<List<InstanceInfo>> listInstances() {
        return client.listServers()
                     .map(HetznerComputeProvider::toInstanceInfoList)
                     .mapError(HetznerComputeProvider::toListInstancesError);
    }

    @Override
    public Promise<Unit> applyTags(InstanceId id, Map<String, String> tags) {
        return parseServerId(id).async()
                            .flatMap(serverId -> mergeLabels(serverId, tags));
    }

    @Override
    public Promise<List<InstanceInfo>> listInstances(Map<String, String> tagFilter) {
        return validLabelSelector(translateKeys(tagFilter)).async()
                                 .flatMap(this::listBySelector);
    }

    /// An EMPTY filter is the unfiltered list and says so by sending no `label_selector` at all (never `label_selector=`).
    private Promise<List<InstanceInfo>> listBySelector(String selector) {
        return (selector.isEmpty()
                ? client.listServers()
                : client.listServers(selector)).map(HetznerComputeProvider::toInstanceInfoList)
                                               .mapError(HetznerComputeProvider::toListInstancesError);
    }

    private static final java.util.regex.Pattern SELECTOR_VALUE_RX = java.util.regex.Pattern.compile("^[a-zA-Z0-9_.-]{1,63}$");

    /// The selector is joined by `,` and split by `=`, `!`, `(`, `)`, `<`, `>` and spaces on Hetzner's side, so a key or value
    /// carrying any of them rewrites the query (`x,aether-cluster!=y`, `x in (a,b)`). Keys and values are therefore checked
    /// against Hetzner's own label grammar, a value must be non-empty, and anything else is refused typed BEFORE a request.
    static Result<String> validLabelSelector(Map<String, String> tagFilter) {
        var entries = tagFilter.entrySet().stream().map(HetznerComputeProvider::validLabelEntry).toList();
        // The first refused entry is the failure, as itself (not wrapped in a composite).
        return entries.stream()
                      .filter(Result::isFailure)
                      .findFirst()
                      .map(refused -> refused.map(entry -> ""))
                      .orElseGet(() -> Result.success(entries.stream()
                                                             .map(entry -> entry.or(""))
                                                             .collect(Collectors.joining(","))));
    }

    private static Result<String> validLabelEntry(Map.Entry<String, String> entry) {
        var key = entry.getKey();
        var value = entry.getValue();

        return key != null && HETZNER_LABEL_KEY_RX.matcher(key).matches() && value != null && SELECTOR_VALUE_RX.matcher(value).matches()
               ? Result.success(key + "=" + value)
               : EnvironmentError.listInstancesFailed(new IllegalArgumentException("refusing a label selector entry '" + key
                                                                                  + "=" + value
                                                                                  + "': the key must match Hetzner's label key grammar and the value must be 1-63 characters of [a-zA-Z0-9_.-]")).result();
    }

    @Override
    public Promise<InstanceInfo> instanceStatus(InstanceId instanceId) {
        var serverId = parseServerId(instanceId);

        return serverId.async()
                       .flatMap(this::serverById)
                       .map(HetznerComputeProvider::toInstanceInfo)
                       .mapError(cause -> toStatusError(instanceId, cause));
    }

    private Promise<Unit> destroyServer(long serverId) {
        return client.deleteServer(serverId);
    }

    /// #442 v2b — Hetzner's label update REPLACES the server's whole label map, so a partial
    /// `applyTags` (the node self-stamps only `aether-node-id` at join, `AetherNode.tagMatchingInstance`)
    /// would wipe the `aether-cluster` / `aether-role` / `aether-source` labels the create stamped —
    /// leaving a VM the harness's label-scoped enumeration can no longer find. Read-modify-write: fetch
    /// the server's current labels, overlay the new tags (new keys win), and write the union back. The
    /// VM's existing labels are the source of truth for the base set, so this is config-independent and
    /// correct across replacement-of-replacement chains (each generation's create already stamped the
    /// right base labels). The self-tag / self-register calls run once at join and are serialized on the
    /// node, so the read-modify-write lost-update window is negligible here.
    private Promise<Unit> mergeLabels(long serverId, Map<String, String> tags) {
        return client.getServer(serverId)
                     .map(server -> mergedLabels(server, tags))
                     .flatMap(merged -> client.updateServerLabels(serverId, merged));
    }

    private static Map<String, String> mergedLabels(Server server, Map<String, String> tags) {
        var merged = new HashMap<>(safeLabels(server));

        merged.putAll(tags);

        return Map.copyOf(merged);
    }

    private Promise<Server> serverById(long serverId) {
        return client.getServer(serverId);
    }

    private static final CreateServerRequest.PublicNetSpec IPV4_ONLY = new CreateServerRequest.PublicNetSpec(true, false);

    /// Bootstrap uploads operator SSH keys to Hetzner named with the cluster-scoped prefix
    /// `aether-bootstrap-<cluster>` and passes their ids at create time, so bootstrap VMs never get a
    /// root password. The ids live only in the bootstrap CLI process — so a leader provisioning an
    /// auto-heal replacement re-derives them here by listing the account's keys and matching the
    /// prefix scoped to ITS OWN cluster (RFC-0016 W3 §3.2–3.3: no persisted numeric id, self-healing
    /// against deleted/recreated keys, and — unlike the deleted account-wide bare match — bounded to
    /// this cluster's keys at a delimiter boundary (#444: matches `aether-bootstrap-<cluster>-`, so
    /// `prod` no longer matches `production`). NESTED-DELIMITER names (`prod` vs `prod-eu`) still
    /// collide — that is the #444 exact-id remainder, not fixed by prefix matching). Mirrors
    /// `BootstrapPhaseSshKey.HETZNER_KEY_NAME_PREFIX` — the `aether-cli` constant cannot be imported
    /// from this provider module.
    static final String BOOTSTRAP_KEY_NAME_PREFIX = "aether-bootstrap";
    /// #459 — Hetzner's stock boot image, supplied to [ProvisionRequest#resolve] as the provider
    /// [ProviderDefaults#fallbackImage] for the LOUD final image fallback: applied only when neither
    /// the source's role `image` nor the node's `[cloud.compute] image` resolves. Unlike the server
    /// type (which fails loud, because a wrong default caused an over-provisioning death spiral), the
    /// stock OS image is a SAFE default — a VM boots — so it is retained, but resolve() warns, so an
    /// operator who intended a prepared snapshot sees the stock image was used instead.
    private static final String DEFAULT_IMAGE = "ubuntu-22.04";

    private Promise<List<Long>> resolveSshKeyIds(Option<ClusterName> clusterName) {
        if (!config.sshKeyIds().isEmpty()) {
            log.info("Hetzner provision: SSH key ids resolved from node config (branch=config, count={}) — replacement inherits the cluster's keys",
                     config.sshKeyIds().size());

            return Promise.success(config.sshKeyIds());
        }

        return bootstrapKeyPrefix(clusterName).map(this::lookupBootstrapKeyIds)
                                 .or(HetznerComputeProvider::sshKeyScopeUnresolved);
    }

    private Promise<List<Long>> lookupBootstrapKeyIds(String prefix) {
        return client.listSshKeys()
                     .map(keys -> bootstrapKeyIds(keys, prefix))
                     .onSuccess(ids -> logPrefixBranch(ids, prefix))
                     .recover(HetznerComputeProvider::sshKeyLookupUnavailable);
    }

    /// Cluster-scoped ssh-key name prefix `aether-bootstrap-<cluster>` (RFC-0016 W3 §3.2–3.3), or
    /// empty when the cluster is unresolved — the empty case gates the resolver to the loud keyless
    /// branch rather than account-wide guessing. The absence now arrives as [Option#empty] from
    /// [#resolveClusterName] instead of being recovered from a blank/`unknown` string, so the two
    /// former unresolved spellings collapse into the one the type expresses. Derives the identical
    /// scoped prefix as `BootstrapPhaseSshKey.hetznerKeyPrefix`, so the provider's filter and the
    /// CLI's upload name agree.
    private static Option<String> bootstrapKeyPrefix(Option<ClusterName> clusterName) {
        return clusterName.map(name -> BOOTSTRAP_KEY_NAME_PREFIX + "-" + name.value());
    }

    private static List<Long> bootstrapKeyIds(List<SshKey> keys, String prefix) {
        return keys.stream()
                   .filter(key -> isBootstrapKey(key, prefix))
                   .map(SshKey::id)
                   .toList();
    }

    private static boolean isBootstrapKey(SshKey key, String prefix) {
        // #444 — require a delimiter boundary (`prefix + "-"`): a `prod` cluster (prefix
        // `aether-bootstrap-prod`) no longer matches `aether-bootstrap-production-*`. Keys are named
        // `aether-bootstrap-<cluster>-<blob>`, so a same-cluster key always carries the trailing '-'.
        // Nested-delimiter names (`prod` vs `prod-eu`) still collide — the #444 exact-id remainder.
        return key.name() != null && key.name()
                                        .startsWith(prefix + "-");
    }

    /// #442 / RFC-0016 W3 — one operator-diagnosable line naming which branch resolved the ssh-key
    /// ids the replacement was created with. `branch=prefix` when the account carries keys named with
    /// this cluster's scoped `aether-bootstrap-<cluster>*` prefix (the fresh-upload environment),
    /// `branch=none` when it carries none — the exact signal missing from the field run where a
    /// keyless replacement hit the PAM wall and the cause could not be told apart from a lookup
    /// failure ([#sshKeyLookupUnavailable], `branch=failed`) or an unresolved cluster scope
    /// ([#sshKeyScopeUnresolved]).
    private static void logPrefixBranch(List<Long> ids, String prefix) {
        if (ids.isEmpty()) {
            log.warn("Hetzner provision: no SSH keys named '{}*' (cluster-scoped) on the account (branch=none); replacement created without an "
                    + "ssh_keys param (Hetzner sets a root password; key auth via cloud-init still works)",
                     prefix);

            return;
        }

        log.warn("Hetzner provision: SSH key ids resolved by cluster-scoped '{}*' name-prefix match (branch=prefix, count={})",
                 prefix,
                 ids.size());
    }

    /// RFC-0016 W3 §3.3 — the cluster name is unresolved (blank/`unknown`) AND the node config carries
    /// no `ssh_key_ids`, so NO cluster-scoped `aether-bootstrap-<cluster>*` prefix exists to resolve.
    /// Fail-loud posture: rather than fall back to the deleted account-wide bare-prefix guessing (which
    /// could attach another cluster's keys), create the replacement without an `ssh_keys` param — key
    /// auth via cloud-init still works, exactly as the `branch=none` path does, though a root password
    /// will be set.
    private static Promise<List<Long>> sshKeyScopeUnresolved() {
        log.warn("Hetzner provision: cluster name unresolved (blank/unknown) and node config carries no ssh_key_ids "
                + "(branch=none); no cluster-scoped 'aether-bootstrap-<cluster>*' keys could be resolved, so the "
                + "replacement is created without an ssh_keys param (key auth via cloud-init still works, but a root "
                + "password will be set)");

        return Promise.success(List.of());
    }

    private static List<Long> sshKeyLookupUnavailable(Cause cause) {
        log.warn("Hetzner provision: cluster-scoped SSH-key lookup failed (branch=failed: {}); creating the replacement without an ssh_keys param "
                + "(key auth via cloud-init still works, but a root password will be set)",
                 cause.message());

        return List.of();
    }

    /// Both provider-side lookups (cluster-scoped SSH keys, label-resolved firewall) are independent
    /// account queries, so they run concurrently and the create request is assembled from the pair.
    private Promise<CreateServerRequest> buildCreateRequest(ProvisionRequest request,
                                                            OperationId operation,
                                                            Map<String, String> labels) {
        return Promise.all(resolveSshKeyIds(resolveClusterName(request.context())),
                           resolveFirewallIds(request.context()))
                      .map((sshKeyIds, firewallIds) -> createServerRequestFor(request,
                                                                              operation,
                                                                              sshKeyIds,
                                                                              firewallIds,
                                                                              labels));
    }

    private CreateServerRequest createServerRequestFor(ProvisionRequest request,
                                                       OperationId operation,
                                                       List<Long> sshKeyIds,
                                                       List<Long> firewallIds,
                                                       Map<String, String> labels) {
        return CreateServerRequest.createServerRequest(operation.value(),
                                                       request.instanceSize(),
                                                       request.image(),
                                                       sshKeyIds,
                                                       config.networkIds(),
                                                       firewallIds,
                                                       request.zone(),
                                                       request.userData().or(""),
                                                       true,
                                                       IPV4_ONLY,
                                                       labels);
    }

    /// #444 residual — the firewall association for a server being CREATED.
    ///
    /// `config.firewallIds()` is populated on the CLI bootstrap path ONLY (`ProviderResolver`
    /// threads the ids [BootstrapPhaseFirewall] just created into `[cloud.compute] firewall_ids`).
    /// A CTM auto-heal replacement is built from a `SourceProfile`, which persists firewall RULES
    /// but never the created firewall's ID — so this resolved to empty and every replacement was
    /// created with no firewall association at all. Per §6.2 (and [#openIngress] below) a Hetzner
    /// server with no firewall accepts ALL inbound: the window `ProviderResolver` closes for
    /// bootstrap nodes was wide open for every replacement.
    ///
    /// Resolution is BY LABEL, reusing the one-firewall-per-(cluster, source) selector the ingress
    /// path already owns — deliberately not by persisting ids (they go stale the moment a firewall
    /// is recreated out of band, and staleness in a security control is the worst failure mode
    /// available here) and not by re-creating from `SourceProfile.firewallRules` (viable, since
    /// create-or-patch is idempotent, but it turns rule drift into a silent reconciliation).
    private Promise<List<Long>> resolveFirewallIds(ProvisionContext ctx) {
        var configured = config.firewallIds();

        if (!configured.isEmpty()) {
            return Promise.success(configured);
        }

        return resolveClusterName(ctx).fold(HetznerComputeProvider::firewallScopeUnresolved,
                                            cluster -> firewallsFor(cluster, ctx.sourceName()));
    }

    /// A firewall lookup is `(cluster, source)`-scoped, so with no cluster there is no selector to
    /// run — and the create that would follow is refused for the same reason by
    /// [#requireClusterName], which runs FIRST on every production create path. Reaching here means
    /// this method was called outside that path; refusing keeps the two gates from disagreeing.
    private static Promise<List<Long>> firewallScopeUnresolved() {
        return CLUSTER_NAME_UNRESOLVED.promise();
    }

    private Promise<List<Long>> firewallsFor(ClusterName cluster, SourceName source) {
        return client.listFirewalls(firewallSelector(cluster, source))
                     .mapError(cause -> FirewallLookupFailed.firewallLookupFailed(cluster, source, cause))
                     .flatMap(found -> resolvedOrAbsent(found, cluster, source));
    }

    private Promise<List<Long>> resolvedOrAbsent(List<Firewall> found, ClusterName cluster, SourceName source) {
        if (found.isEmpty()) {
            return noFirewallForSource(cluster, source);
        }

        return Promise.success(idsOf(found));
    }

    private static List<Long> idsOf(List<Firewall> firewalls) {
        return firewalls.stream()
                        .map(Firewall::id)
                        .toList();
    }

    /// The per-source selector found nothing. Two very different situations produce that, and they
    /// are indistinguishable from the source-scoped lookup alone:
    ///
    ///  - the source genuinely declares no `allow_ingress` and is not an elected LB, so
    ///    [BootstrapPhaseFirewall] never created a firewall for it. PF-23 explicitly endorses this
    ///    ("manage ingress via your own security groups"). Every BOOTSTRAP node of that source is
    ///    equally unfirewalled, so creating the replacement is PARITY, not new exposure — refusing
    ///    would kill auto-heal permanently for a supported configuration and buy no security.
    ///  - a firewall for this cluster DOES exist but this provision's source name did not select it
    ///    (e.g. the replacement's source name degraded to `default` because
    ///    the persisted cluster config was unparseable or carried no cloud source for the role).
    ///    Here the peers ARE firewalled and proceeding would create exactly the open node #444 is
    ///    about.
    ///
    /// A cluster-scoped list separates them: firewalls exist for this cluster but none for this
    /// source ⇒ the selector missed one, so FAIL. Nothing cluster-wide ⇒ ingress is unmanaged here,
    /// so proceed and say so loudly. The extra call is paid only on the empty path.
    private Promise<List<Long>> noFirewallForSource(ClusterName cluster, SourceName source) {
        return client.listFirewalls(CLUSTER_LABEL + "=" + sanitizeLabelValue(cluster.value()))
                     .mapError(cause -> FirewallLookupFailed.firewallLookupFailed(cluster, source, cause))
                     .flatMap(clusterWide -> unmanagedOrMissed(clusterWide, cluster, source));
    }

    /// #1503: only INGRESS firewalls count as evidence that the selector missed — those Aether created for a
    /// source, which carry [#SOURCE_LABEL] as well as the cluster label ([#createIngressFirewall]). A firewall
    /// that carries only the cluster label (a harness partition firewall, #1500, or one an operator labelled
    /// by hand) says nothing about this source's ingress; counting it turned every replacement into a
    /// fail-closed refusal and disabled auto-heal for the whole cluster.
    private Promise<List<Long>> unmanagedOrMissed(List<Firewall> clusterWide, ClusterName cluster, SourceName source) {
        var ingress = clusterWide.stream().filter(firewall -> isIngressFirewall(firewall, cluster)).count();

        if (ingress == 0) {
            return unlabelledOrUnmanaged(cluster, source);
        }

        return FirewallSelectorMissed.firewallSelectorMissed(cluster, source, (int) ingress).promise();
    }

    /// #3292: nothing the cluster label selects is ingress evidence, but a firewall that LOST the
    /// `aether-cluster` label is invisible to every label selector, so "nothing selected" cannot be taken for
    /// "nothing exists". The unselected listing is searched for the Aether name prefix (the name survives label
    /// edits, #1714); a firewall that still carries a cluster label is another cluster's (or a harness one), so
    /// only the unlabelled ones count. A failed listing is unknown state, so it refuses like the selector lookups.
    private Promise<List<Long>> unlabelledOrUnmanaged(ClusterName cluster, SourceName source) {
        return client.listFirewalls()
                     .mapError(cause -> FirewallLookupFailed.firewallLookupFailed(cluster, source, cause))
                     .flatMap(all -> unmanagedOrUnlabelled(all, cluster, source));
    }

    private static Promise<List<Long>> unmanagedOrUnlabelled(List<Firewall> all,
                                                             ClusterName cluster,
                                                             SourceName source) {
        var unlabelled = all.stream().filter(firewall -> isUnlabelledAetherFirewall(firewall, cluster)).count();

        if (unlabelled == 0) {
            return ingressUnmanaged(cluster, source);
        }

        return FirewallClusterLabelLost.firewallClusterLabelLost(cluster, source, (int) unlabelled).promise();
    }

    private static boolean isUnlabelledAetherFirewall(Firewall firewall, ClusterName cluster) {
        return lacksClusterLabel(firewall) && hasAetherName(firewall, cluster);
    }

    private static boolean lacksClusterLabel(Firewall firewall) {
        return Option.option(firewall.labels())
                     .filter(labels -> labels.containsKey(CLUSTER_LABEL))
                     .isEmpty();
    }

    /// #1714: an ingress firewall is recognised by the [#SOURCE_LABEL] OR by the Aether name prefix
    /// ([FirewallName#forSource] always yields `aether-<cluster>-...`). The name survives a label edit, so an
    /// Aether firewall that lost its source label (manual edit, drift) still counts as evidence and the
    /// provision fails closed instead of creating a server with no firewall. Harness partition firewalls
    /// (#1500) carry neither, so #1503 stays intact.
    private static boolean isIngressFirewall(Firewall firewall, ClusterName cluster) {
        return hasSourceLabel(firewall) || hasAetherName(firewall, cluster);
    }

    /// #3292: the match is [FirewallName#isDerivedFor], the derivation's own answer to "is this a name for this
    /// cluster", so the cut at [FirewallName#MAX_LENGTH] and its hyphen trim are never rebuilt here.
    private static boolean hasAetherName(Firewall firewall, ClusterName cluster) {
        return Option.option(firewall.name())
                     .map(name -> FirewallName.isDerivedFor(name, cluster))
                     .or(false);
    }

    private static boolean hasSourceLabel(Firewall firewall) {
        return Option.option(firewall.labels())
                     .map(labels -> labels.containsKey(SOURCE_LABEL))
                     .or(false);
    }

    private static Promise<List<Long>> ingressUnmanaged(ClusterName cluster, SourceName source) {
        log.warn("Hetzner provision: no Aether-managed firewall exists for cluster '{}' (source '{}') — the server is "
                + "created with NO firewall association and therefore accepts ALL inbound traffic. This matches how the "
                + "bootstrap nodes of this source were created (no `allow_ingress` declared, not an elected LB), so it "
                + "is not a regression for this cluster; declare `[source.{}.firewall] allow_ingress` to scope it.",
                 cluster,
                 source,
                 source);

        return Promise.success(List.of());
    }

    /// FAIL-CLOSED. A missing replacement is a visible, recoverable degradation; a publicly
    /// reachable one is neither, and it would be silent.
    ///
    /// A plain [Cause], not a wrapped exception: a refusal to provision is an expected outcome on
    /// this path, not an exceptional one, and [#toProvisionError] re-wraps whatever arrives here
    /// into `ProvisionFailed` anyway — so a throwable built here would be allocated, stack-filled
    /// and discarded for its message alone.
    /// The component is `sourceName`, NOT `source`: [Cause] already declares `source()` returning
    /// `Option<Cause>` for cause chaining, and a record component named `source` would generate a
    /// clashing `String source()`.
    record FirewallSelectorMissed(ClusterName cluster, SourceName sourceName, int clusterWideCount) implements Cause {
        static FirewallSelectorMissed firewallSelectorMissed(ClusterName cluster,
                                                             SourceName sourceName,
                                                             int clusterWideCount) {
            return new FirewallSelectorMissed(cluster, sourceName, clusterWideCount);
        }

        @Override
        public String message() {
            return """
                   Refusing to provision: cluster '%s' has %d Aether-managed firewall(s), but none labelled \
                   %s=%s. The server would be created with no firewall association and accept ALL inbound \
                   traffic while its peers are firewalled. This usually means the provisioning source name \
                   did not round-trip (a replacement falling back to '%s' because the persisted cluster \
                   config was unparseable or carried no cloud source for the role). Fix the source name or \
                   declare the firewall for this source.""".formatted(cluster,
                                                                      clusterWideCount,
                                                                      SOURCE_LABEL,
                                                                      sanitizeLabelValue(sourceName.value()),
                                                                      ProvisionContext.DEFAULT_SOURCE_NAME);
        }
    }

    /// #3292: no firewall carries this cluster's label, yet unlabelled firewalls bear this cluster's Aether name —
    /// an Aether firewall that lost its `aether-cluster` label. Creating the server would leave it with no firewall
    /// while that firewall's peers are firewalled, so FAIL.
    record FirewallClusterLabelLost(ClusterName cluster, SourceName sourceName, int unlabelledCount) implements Cause {
        static FirewallClusterLabelLost firewallClusterLabelLost(ClusterName cluster,
                                                                 SourceName sourceName,
                                                                 int unlabelledCount) {
            return new FirewallClusterLabelLost(cluster, sourceName, unlabelledCount);
        }

        @Override
        public String message() {
            return """
                   Refusing to provision: no firewall is labelled %s=%s, but %d firewall(s) named for cluster '%s' \
                   carries no cluster label (source '%s'). The label was probably removed from an Aether firewall, \
                   so the server would be created with no firewall association and accept ALL inbound traffic \
                   while its peers are firewalled. Restore the label or remove the firewall.""".formatted(CLUSTER_LABEL,
                                                                                                          sanitizeLabelValue(cluster.value()),
                                                                                                          unlabelledCount,
                                                                                                          cluster,
                                                                                                          sourceName);
        }
    }

    /// Unknown firewall state is not evidence of a safe one. Note the refusal itself is structural —
    /// the failed lookup propagates through the create chain, so no server is built either way; this
    /// cause only makes the operator-facing reason say WHY.
    record FirewallLookupFailed(ClusterName cluster, SourceName sourceName, Cause lookupCause) implements Cause {
        static FirewallLookupFailed firewallLookupFailed(ClusterName cluster,
                                                         SourceName sourceName,
                                                         Cause lookupCause) {
            return new FirewallLookupFailed(cluster, sourceName, lookupCause);
        }

        @Override
        public String message() {
            return describe(lookupCause.message());
        }

        @Override
        public String clientMessage() {
            return describe(lookupCause.clientMessage());
        }

        private String describe(String lookup) {
            return """
                   Refusing to provision: could not determine the firewall association for cluster '%s', \
                   source '%s' (%s). Creating the server on an UNKNOWN firewall state risks a node that \
                   accepts ALL inbound traffic.""".formatted(cluster, sourceName, lookup);
        }
    }

    private Map<String, String> labelsFor(ProvisionContext ctx,
                                          ClusterName clusterLabel,
                                          String nodeId,
                                          OperationId operation) {
        var role = ctx.role().isEmpty()
                   ? "core"
                   : ctx.role();
        var base = buildLabels(clusterLabel, role, ctx.sourceName());
        // Hetzner labels use the hyphenated `aether-node-id` (HCloud key regex disallows
        // bare dots in unprefixed keys), while the Docker provider tags with dotted
        // `aether.node-id`. Both flow from the same ProvisionContext node-id field — the
        // dotted↔hyphenated asymmetry is encoded native-side here and at the listInstances
        // translation site (see translateKeys) so the upper layer (NodeLifecycleManager,
        // NODE_ID_TAG = "aether.node-id") stays provider-agnostic. The provider OWNS the
        // identity: resolveNodeId() honors a caller-supplied id (bootstrap) or self-mints
        // one (CTM auto-heal), then echoes it back into InstanceInfo.nodeId via the label.
        base.put(NODE_ID_LABEL, nodeId);
        // G1-a: `aether.op` carries the cluster-scoped operation id (also the server name); `aether-node-id` keeps the bare node
        // id, the key every lookup already uses.
        base.put(OPERATION_LABEL, operation.value());

        return appendCompatible(base, ctx.extraTags());
    }

    /// Provider-agnostic tag key (matches `NodeLifecycleManager.NODE_ID_TAG`) used by upper
    /// layers — translated here to the Hetzner-native hyphenated form so a terminate-by-NodeId
    /// lookup written as `Map.of("aether.node-id", id)` selects servers whose Hetzner label
    /// was set to `aether-node-id=<id>` in `labelsFor`. Without this rewrite, the dotted upper-
    /// layer key would never match the hyphenated native label and terminate would silently
    /// log "no cloud instance with tag aether.node-id=...".
    static final String UPPER_LAYER_NODE_ID_TAG = "aether.node-id";
    static final String NODE_ID_LABEL = "aether-node-id";
    static final String OPERATION_LABEL = "aether.op";

    static Map<String, String> translateKeys(Map<String, String> tagFilter) {
        if (tagFilter.isEmpty() || !tagFilter.containsKey(UPPER_LAYER_NODE_ID_TAG)) {
            return tagFilter;
        }

        var translated = new HashMap<>(tagFilter);
        var value = translated.remove(UPPER_LAYER_NODE_ID_TAG);

        translated.put(NODE_ID_LABEL, value);

        return translated;
    }

    /// Resolution chain, in precedence order: the provisioning context, then `AETHER_CLUSTER_NAME`
    /// (the pre-bootstrap window where `ClusterConfigValue` is not yet seeded in the KV-Store, so a
    /// CTM-provisioned server would otherwise carry no matching `aether-cluster` label — mirrors
    /// `DockerComputeProvider.clusterOrDefault`), then the provider config.
    ///
    /// Every step is an [Option] and the chain ends EMPTY, never at a placeholder: "no cluster
    /// resolved" is not a name, and encoding it as one made a genuinely-named `unknown` cluster
    /// indistinguishable from an unattributable server. An env var holding something outside the
    /// grammar reads as absent here rather than as a name that would be mangled into a label no
    /// selector finds.
    private Option<ClusterName> resolveClusterName(ProvisionContext ctx) {
        return ctx.clusterName()
                  .orElse(() -> ClusterName.maybeClusterName(System.getenv("AETHER_CLUSTER_NAME")))
                  .orElse(config::clusterName);
    }

    private static Map<String, String> buildLabels(ClusterName clusterLabel, String role, SourceName sourceName) {
        var labels = new HashMap<String, String>();
        // Unconditional and un-mangled: ClusterName is already inside the Hetzner label charset, so
        // the sanitizer is a no-op here and is kept only so every label in this map goes through the
        // one coercion path.
        labels.put(CLUSTER_LABEL, sanitizeLabelValue(clusterLabel.value()));
        labels.put("aether-role", sanitizeLabelValue(role));
        // Unconditional: SourceName cannot be blank, so the historical emptiness guard here was dead.
        labels.put(SOURCE_LABEL, sanitizeLabelValue(sourceName.value()));

        return labels;
    }

    static final String CLUSTER_LABEL = "aether-cluster";
    static final String SOURCE_LABEL = "aether-source";

    /// Ingress (REQ-5.1.8.4), create-or-patch. Per §6.2 Aether creates its rules as a STANDALONE
    /// firewall associated with the source's servers — one firewall per (cluster, source), carrying
    /// every rule that source declares. A `"tcp+udp"` entry arrives here as two calls (REQ-5.1.8.1);
    /// the first creates the firewall, the second patches it and returns the SAME handle.
    ///
    /// The returned id is fed back into server-create (`firewall_ids`), so the rule is in force
    /// before the instance exists. Applying it afterwards would leave a window in which the node is
    /// up and — per §6.2, Hetzner servers with no firewall association accept ALL inbound — fully
    /// open.
    @Override
    public Promise<IngressHandle> openIngress(SourceName source,
                                              int port,
                                              String protocol,
                                              String sourceCidr,
                                              String description) {
        return firewallCluster().async()
                              .flatMap(cluster -> openIngressFor(cluster,
                                                                 source,
                                                                 port,
                                                                 protocol,
                                                                 sourceCidr,
                                                                 description));
    }

    @Override
    public Promise<Unit> closeIngress(SourceName source, int port, String protocol, String sourceCidr) {
        return firewallCluster().async()
                              .flatMap(cluster -> client.listFirewalls(firewallSelector(cluster, source)))
                              .flatMap(found -> withdrawFrom(found, port, protocol, sourceCidr));
    }

    /// An ingress firewall MUST carry `aether-cluster` — the out-of-band reaper
    /// (`tools/cloud-reaper.sh`) enumerates by that label, so an unlabelled firewall is invisible to
    /// every cleanup path and leaks as a paid resource. Refusing loudly beats creating one we cannot
    /// later find; the bootstrap caller always supplies the cluster.
    private Result<ClusterName> firewallCluster() {
        return config.clusterName()
                     .toResult(EnvironmentError.operationNotSupported(NO_CLUSTER_FOR_INGRESS));
    }

    private static final String NO_CLUSTER_FOR_INGRESS = "openIngress/closeIngress (no cluster name resolved for this provider — an ingress firewall "
                                                       + "without the aether-cluster label cannot be reclaimed by cleanup and would leak)";

    private Promise<IngressHandle> openIngressFor(ClusterName cluster,
                                                  SourceName source,
                                                  int port,
                                                  String protocol,
                                                  String sourceCidr,
                                                  String description) {
        var rule = Firewall.Rule.inbound(port, protocol, sourceCidr, description);

        return client.listFirewalls(firewallSelector(cluster, source))
                     .flatMap(found -> openOrPatch(cluster, source, rule, port, protocol, sourceCidr, found));
    }

    private Promise<IngressHandle> openOrPatch(ClusterName cluster,
                                               SourceName source,
                                               Firewall.Rule rule,
                                               int port,
                                               String protocol,
                                               String sourceCidr,
                                               List<Firewall> found) {
        if (found.isEmpty()) {
            return createIngressFirewall(cluster, source, rule);
        }

        return patchIngressFirewall(found.getFirst(), rule, port, protocol, sourceCidr);
    }

    /// The firewall's NAME is [FirewallName#forSource], not a locally assembled string: the derivation
    /// is total (both inputs are RFC-1035 labels) and already truncates to the 63 characters every
    /// supported cloud accepts, so the [#sanitizeLabelValue] that used to wrap it is a provable no-op
    /// here and is gone. The LABELS still go through it — they carry `cluster`/`source` verbatim and
    /// share the sanitizer with the role label, which is not a typed value.
    private Promise<IngressHandle> createIngressFirewall(ClusterName cluster, SourceName source, Firewall.Rule rule) {
        var labels = Map.of(CLUSTER_LABEL,
                            sanitizeLabelValue(cluster.value()),
                            SOURCE_LABEL,
                            sanitizeLabelValue(source.value()));
        var request = CreateFirewallRequest.createFirewallRequest(FirewallName.forSource(cluster, source).value(),
                                                                  List.of(rule),
                                                                  labels);

        return client.createFirewall(request)
                     .onSuccess(firewall -> log.info("Hetzner ingress: created firewall '{}' (id={}) for source '{}' with rule {}/{} from {}",
                                                     firewall.name(),
                                                     firewall.id(),
                                                     source.value(),
                                                     rule.port(),
                                                     rule.protocol(),
                                                     sourceCidr(rule)))
                     .map(firewall -> IngressHandle.ingressHandle(Long.toString(firewall.id())));
    }

    /// Patch = union, never replace. Hetzner exposes no add-one-rule action, so the current rule set
    /// is read and the new rule appended. Sending only the new rule would silently drop every other
    /// rule on the firewall — and REQ-5.1.8.1 requires that rules not listed are not touched.
    private Promise<IngressHandle> patchIngressFirewall(Firewall firewall,
                                                        Firewall.Rule rule,
                                                        int port,
                                                        String protocol,
                                                        String sourceCidr) {
        var current = rulesOf(firewall);
        var handle = IngressHandle.ingressHandle(Long.toString(firewall.id()));

        if (current.stream().anyMatch(existing -> existing.sameTargetAs(port, protocol, sourceCidr))) {
            return Promise.success(handle);
        }

        return client.setFirewallRules(firewall.id(),
                                       Stream.concat(current.stream(),
                                                     Stream.of(rule)).toList())
                     .map(_ -> handle);
    }

    /// Hetzner's API takes a numeric firewall id, so the provider-opaque [FirewallId] is converted at
    /// this edge — and REFUSES rather than guessing when it is not numeric, because an invented id
    /// deletes whatever resource happens to hold it.
    @Override
    public Promise<Unit> disposeIngress(FirewallId ingressId) {
        return ingressId.asNumeric()
                        .async()
                        .flatMap(client::deleteFirewall);
    }

    private Promise<Unit> withdrawFrom(List<Firewall> found, int port, String protocol, String sourceCidr) {
        if (found.isEmpty()) {
            return Promise.success(Unit.unit());
        }

        var firewall = found.getFirst();
        var current = rulesOf(firewall);
        var remaining = current.stream()
                               .filter(existing -> !existing.sameTargetAs(port, protocol, sourceCidr))
                               .toList();

        if (remaining.size() == current.size()) {
            return Promise.success(Unit.unit());
        }

        return remaining.isEmpty()
               ? client.deleteFirewall(firewall.id())
               : client.setFirewallRules(firewall.id(), remaining);
    }

    private static List<Firewall.Rule> rulesOf(Firewall firewall) {
        return option(firewall.rules()).or(List.of());
    }

    private static String sourceCidr(Firewall.Rule rule) {
        var ips = option(rule.sourceIps()).or(List.<String> of());

        return ips.isEmpty()
               ? ""
               : ips.getFirst();
    }

    /// Selects the ONE firewall belonging to this (cluster, source). Scoping by both labels is what
    /// keeps create-or-patch and withdraw from ever touching a firewall Aether did not create —
    /// the 2026-08-03 test-pg incident (#572) is what unscoped cleanup costs.
    private static String firewallSelector(ClusterName cluster, SourceName source) {
        return CLUSTER_LABEL
             + "=" + sanitizeLabelValue(cluster.value())
             + "," + SOURCE_LABEL
             + "=" + sanitizeLabelValue(source.value());
    }

    private static final Pattern LABEL_VALUE_DISALLOWED = Pattern.compile("[^a-zA-Z0-9._-]");
    private static final Pattern LABEL_VALUE_EDGE_TRIM = Pattern.compile("^[._-]+|[._-]+$");
    private static final int HETZNER_LABEL_VALUE_MAX = 63;

    /// #442 v2b — coerce a metadata label VALUE into Hetzner's constraint (max 63 chars,
    /// `[a-zA-Z0-9._-]`, start AND end alphanumeric when non-empty). Disallowed characters collapse
    /// to `-`, the value is truncated to 63 keeping the PREFIX (the harness matches `aether-cluster`
    /// by prefix), then leading/trailing separators are trimmed to satisfy the start/end rule.
    /// Applied to the cluster/role/source labels — which previously bypassed the [#appendCompatible]
    /// check that only guards caller extras — so a cluster name with a stray character can never make
    /// Hetzner reject the whole create (a keyless-looking VM) or drop the label. NOT applied to
    /// `aether-node-id`: that value is the node identity terminate-by-tag matches on and must stay
    /// byte-exact. An empty value passes through unchanged (Hetzner accepts and drops an empty label).
    private static String sanitizeLabelValue(String raw) {
        var mapped = LABEL_VALUE_DISALLOWED.matcher(raw).replaceAll("-");
        var capped = mapped.length() > HETZNER_LABEL_VALUE_MAX
                     ? mapped.substring(0, HETZNER_LABEL_VALUE_MAX)
                     : mapped;

        return LABEL_VALUE_EDGE_TRIM.matcher(capped).replaceAll("");
    }

    private static final java.util.regex.Pattern HETZNER_LABEL_KEY_RX = java.util.regex.Pattern.compile("^[a-zA-Z]([a-zA-Z0-9_.-]*[a-zA-Z0-9])?(/[a-zA-Z0-9_.-]+)?$");

    private static final java.util.regex.Pattern HETZNER_LABEL_VALUE_RX = java.util.regex.Pattern.compile("^[a-zA-Z0-9_.-]*$");

    private static Map<String, String> appendCompatible(Map<String, String> base, Map<String, String> extras) {
        if (extras.isEmpty()) {
            return Map.copyOf(base);
        }

        var merged = new HashMap<>(base);

        for (var entry : extras.entrySet()) {
            var key = entry.getKey();
            var value = entry.getValue();

            if (key == null || value == null || key.length() > 63 || value.length() > 63 || !HETZNER_LABEL_KEY_RX.matcher(key).matches() || !HETZNER_LABEL_VALUE_RX.matcher(value).matches()) {
                log.debug("Dropping non-Hetzner-compatible label {}={} (caller is responsible for delivering this metadata via userData)",
                          key,
                          value);
                continue;
            }

            merged.put(key, value);
        }

        return Map.copyOf(merged);
    }

    private static Result<Long> parseServerId(InstanceId instanceId) {
        return Number.parseLong(instanceId.value());
    }

    static InstanceInfo toInstanceInfo(Server server) {
        var labels = safeLabels(server);

        return new InstanceInfo(new InstanceId(String.valueOf(server.id())),
                                mapStatus(server.status()),
                                collectAddresses(server),
                                InstanceType.ON_DEMAND,
                                labels,
                                Option.option(labels.get(NODE_ID_LABEL)),
                                Option.option(server.location()).flatMap(location -> Option.option(location.name())));
    }

    private static Map<String, String> safeLabels(Server server) {
        return option(server.labels()).or(Map.of());
    }

    static String toLabelSelector(Map<String, String> tagFilter) {
        return tagFilter.entrySet()
                        .stream()
                        .map(HetznerComputeProvider::toLabelEntry)
                        .collect(Collectors.joining(","));
    }

    private static String toLabelEntry(Map.Entry<String, String> entry) {
        return entry.getKey() + "=" + entry.getValue();
    }

    private static List<InstanceInfo> toInstanceInfoList(List<Server> servers) {
        return servers.stream()
                      .map(HetznerComputeProvider::toInstanceInfo)
                      .toList();
    }

    /// Hetzner's documented `server.status` values. `unknown`, and any value not listed here, map to
    /// [InstanceStatus#UNKNOWN] (#1049): reading them as terminated drops an auto-heal replacement that
    /// still exists.
    static InstanceStatus mapStatus(String hetznerStatus) {
        return switch (hetznerStatus) {
            case "initializing", "starting", "rebuilding", "migrating" -> InstanceStatus.PROVISIONING;
            case "running" -> InstanceStatus.RUNNING;
            case "stopping", "off", "deleting" -> InstanceStatus.STOPPING;
            default -> InstanceStatus.UNKNOWN;
        };
    }

    static List<String> collectAddresses(Server server) {
        var publicIp = publicIpv4(server);
        var privateIps = privateIps(server);

        return Stream.concat(publicIp.stream(),
                             privateIps.stream())
                     .toList();
    }

    private static Option<String> publicIpv4(Server server) {
        return option(server.publicNet()).flatMap(HetznerComputeProvider::ipv4FromPublicNet)
                     .map(Server.Ipv4::ip);
    }

    private static Option<Server.Ipv4> ipv4FromPublicNet(Server.PublicNet net) {
        return option(net.ipv4());
    }

    private static List<String> privateIps(Server server) {
        return option(server.privateNet()).map(HetznerComputeProvider::toPrivateIpList)
                     .or(List.of());
    }

    private static List<String> toPrivateIpList(List<Server.PrivateNet> nets) {
        return nets.stream()
                   .map(Server.PrivateNet::ip)
                   .toList();
    }

    private static final String CAPACITY_UNAVAILABLE_CODE = "resource_unavailable";

    /// `attemptedServerType` / `attemptedLocation` are the values actually sent to Hetzner, threaded
    /// through so the failure names them: a `422 (invalid_input): unsupported location for server
    /// type` names NEITHER, and the commonest cause is a server type Hetzner has retired. Both are
    /// blank on the [#instanceStatus] path, which has no requested spec — [EnvironmentError.ProvisionFailed]
    /// then omits the clause rather than printing empty fields.
    private static EnvironmentError toProvisionError(String attemptedServerType,
                                                     String attemptedLocation,
                                                     Cause cause) {
        return switch (cause) {
            // #1111: the server EXISTS (it was created, then failed readiness): the typed cause reaches the caller, never flattened into a rejection.
            case EnvironmentError.ProvisionReadinessTimeout timeout -> timeout;
            // G1-a: typed outcomes of a refused name reach the caller as themselves; flattening them to a text would hide that the create happened.
            case EnvironmentError.AlreadyExists existing -> existing;
            case EnvironmentError.NameHeldByOther held -> held;
            case HetznerError.ApiError apiError when CAPACITY_UNAVAILABLE_CODE.equals(apiError.code()) -> EnvironmentError.capacityUnavailable(attemptedLocation,
                                                                                                                                               new RuntimeException(cause.message()));
            default -> EnvironmentError.provisionFailed(attemptedServerType,
                                                        attemptedLocation,
                                                        new RuntimeException(cause.message()));
        };
    }

    /// A `404 not_found` on delete means the server is ALREADY GONE, which is the outcome terminate
    /// was asked for — so it maps to [EnvironmentError.InstanceNotFound], not a generic failure, and
    /// callers doing idempotent teardown can treat it as success.
    ///
    /// Observed live on 2026-08-05: after a partially-failed `cluster destroy`, every retry re-reported
    /// "Instance termination failed: 404 not_found" for servers that no longer existed, so cleanup could
    /// never reach success and the cluster registry entry stayed KEPT forever.
    private static EnvironmentError toTerminateError(InstanceId instanceId, Cause cause) {
        if (isNotFound(cause)) {
            return EnvironmentError.instanceNotFound(instanceId);
        }

        return EnvironmentError.terminateFailed(instanceId, new RuntimeException(cause.message()));
    }

    /// #3413 P8b hop 1: a `404` on the by-id status lookup means the server is GONE, which is an answer
    /// to "what is this instance's state", not a failure — so it maps to [EnvironmentError.InstanceNotFound]
    /// and the caller can tell "absent" from "the provider could not be asked". Keyed on the status, never
    /// on the code string. Every other failure keeps the [#toProvisionError] mapping.
    private static EnvironmentError toStatusError(InstanceId instanceId, Cause cause) {
        if (isNotFound(cause)) {
            return EnvironmentError.instanceNotFound(instanceId);
        }

        return toProvisionError("", "", cause);
    }

    private static boolean isNotFound(Cause cause) {
        return cause instanceof HetznerError.ApiError apiError && apiError.statusCode() == 404;
    }

    private static EnvironmentError toListInstancesError(Cause cause) {
        return EnvironmentError.listInstancesFailed(new RuntimeException(cause.message()));
    }
}
