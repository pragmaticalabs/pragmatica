// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.config.cluster;

/// The one registry of pre-flight check ids (#2107): a `PF-<n>` id is defined here once, and the validator, the CLI
/// pre-flight and the specs refer to it. `PreflightRuleRegistryTest` fails when a `PF-<n>` mentioned in main source is not
/// registered here, when two entries share an id, or when the bootstrap spec's check table (§12.1) lists a different set.
///
/// An id is never reused or renumbered once published: it appears in operator-facing refusals. New checks take the next
/// free id (above the highest here); ids a spec only plans stay out of this registry until the check exists.
public enum PreflightRule {
    SOURCE_TYPE_VALID("PF-01", "Source type valid; `inherit` resolves"),
    RUNTIME_PROFILE_EXISTS("PF-02", "Runtime profile for each sub-table exists"),
    CLOUD_CREDENTIALS_RESOLVE("PF-03", "Cloud credentials valid (provider resolves)"),
    CLOUD_QUOTA("PF-04", "Cloud quota sufficient for all sub-tables on the source (best-effort)"),
    SSH_CONNECTIVITY("PF-05", "SSH connectivity (handshake to each host)"),
    SSH_CONTAINER_RUNTIME_INSTALLED("PF-06", "Docker/ember installed on SSH hosts"),
    DOCKER_DAEMON_RUNNING("PF-07", "Docker daemon running"),
    DOCKER_COMPOSE_AVAILABLE("PF-08", "Docker Compose available"),
    SSH_PORT_CONFLICT("PF-09", "Port conflicts between sub-tables on same SSH host"),
    SSH_HOSTS_REQUIRED("PF-10", "`hosts` field present for SSH sub-tables"),
    COUNT_REQUIRED("PF-11", "`count` field present for cloud/forge sub-tables"),
    FLOATING_IP_PROVIDER("PF-12",
                         "Floating IPs of elected LB sources: provider resolves (ownership by the account is specified, not yet checked)"),
    FLOATING_IP_ZONE("PF-13", "Floating IPs compatible with the source's zone"),
    ELECTED_LB_NEEDS_NON_SPOT("PF-14", "Elected LB source has at least one non-spot sub-table"),
    SPOT_ONLY_ON_CLOUD("PF-15", "`spot` sub-table only allowed on cloud sources"),
    SPOT_PROVIDER_SUPPORT("PF-16", "Cloud provider supports preemptible instances when spot is declared"),
    ELECTED_LB_NOT_ON_SSH("PF-17", "Elected LB not declared on SSH source"),
    FIREWALL_RULE_VALID("PF-18", "Firewall rules have valid port range and CIDR"),
    FORGE_RUNTIME("PF-19", "Forge sub-tables: `runtime` must be `\"ember\"` or omitted"),
    DOCKER_RUNTIME("PF-20", "Docker sub-tables: `runtime` must be `\"docker\"` or omitted"),
    CLOUD_RUNTIME("PF-21", "Cloud sub-tables: `runtime` must be `\"container\"` or `\"jvm\"`"),
    SSH_RUNTIME("PF-22", "SSH sub-tables: `runtime` must be `\"container\"`"),
    INGRESS_PROVIDER_SUPPORT("PF-23", "Provider implements ingress management when `allow_ingress` declared"),
    MANAGEMENT_SECURITY("PF-24",
                        "Management plane not open to the internet without authentication; no unsupported `security_mode`"),
    AUTO_HEAL_DISABLE_REFUSED("PF-25", "`[operations.auto_heal] enabled = false` refused (no runtime effect)"),
    INERT_KEY_REFUSED("PF-26", "A key the runtime never reads is refused instead of silently ignored"),
    SSH_HOST_UNIQUE_ACROSS_SOURCES("PF-27", "A host is declared by at most one SSH source"),
    CLOUD_CREDENTIAL_KEYS("PF-28",
                          "A cloud source carries every credential key its provider requires, with no conflicting location"),
    JWT_NEEDS_JWKS("PF-34", "A jwt app-http source carries a usable `jwks_url`"),
    NODE_CONFIG_LOADS("PF-35", "The composed node config loads under the node's own loader"),
    CLUSTER_NAME_FITS_SERVER_NAME("PF-36", "Cluster name fits the provider's server-name budget"),
    SPOT_COST_CLASS("PF-37", "`cost_class = \"spot\"` only where a spot role is allowed"),
    FLEET_CAP_AT_CLUSTER_LEVEL("PF-38", "The fleet cap is `[cluster] max_nodes`, not a per-source node_config value");
    private final String id;
    private final String description;
    PreflightRule(String id, String description) {
        this.id = id;
        this.description = description;
    }
    /// The check id as operators see it, e.g. `PF-10`.
    public String id() {
        return id;
    }
    /// One-line statement of what the check enforces (the bootstrap spec's §12.1 row, abbreviated).
    public String description() {
        return description;
    }
    /// The prefix every refusal of this check starts with: the id, a colon and a space.
    public String prefix() {
        return id + ": ";
    }
}
