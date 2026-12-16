// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.config;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

/// The test-side EXPECTED node layer (#3922): which sections and keys a node's `aether.toml` accepts, written as a
/// text block from the enumeration of what `ConfigLoader` reads (S1a2 `raw.tsv`). It is deliberately independent of
/// `NodeLayer.table()`: the registry tests drive documents through `ConfigLoader` against this model, and the table
/// test compares the two, so neither can pass by copying the other.
///
/// DSL, one row per line, `#` starts a comment, columns separated by `|`:
/// `scope | keys | status | kind | detail`
///
///  - `scope`: a fixed section (`cluster.ports`) or an open-section pattern whose instance segment is `*`
///    (`storage.*`); a `*` stands for the instance name [#INSTANCE] when a document is built.
///  - `keys`: comma-separated key names; empty means the row is about the whole section.
///  - `{a,b}` in `scope` or `keys` expands to one row per alternative.
///  - `status`: LIVE, REMOVED, BELONGS_IN or FREE_MAP.
///  - `kind`: the type a LIVE key is read as, else NONE.
///  - `detail`: REMOVED, the refusal note; BELONGS_IN, the owning layer; LIVE TOKEN, a valid TOML literal.
///
/// MARKED GUESSES (not typable from the enumeration; the table test or S1b must settle them): the `[backup]` rows,
/// the `[storage.*]` instance keys (only the four seen in existing tests), the `target_rf` removal note, and the
/// absence of any BELONGS_IN rows and of dead `[timeouts.*]` rows.
final class NodeLayerModel {
    /// The instance name substituted for `*`.
    static final String INSTANCE = "main";

    enum Status {
        LIVE,
        REMOVED,
        BELONGS_IN,
        FREE_MAP
    }

    enum Kind {
        NONE,
        STRING,
        INT,
        LONG,
        DOUBLE,
        BOOL,
        STRING_LIST,
        TIME_SPAN,
        DATA_SIZE,
        TOKEN,
        RAW
    }

    /// One expanded row: one key (or the whole section when `key` is empty).
    record Entry(String scope, String key, Status status, Kind kind, String detail) {
        static Entry entry(String scope, String key, Status status, Kind kind, String detail) {
            return new Entry(scope, key, status, kind, detail);
        }

        /// The scope with `*` replaced by the instance name, as it appears in a document header.
        String concreteScope() {
            return scope.replace("*", INSTANCE);
        }

        boolean isOpenPattern() {
            return scope.contains("*");
        }

        boolean isWholeSection() {
            return key.isEmpty();
        }

        /// A valid TOML value literal for this live key.
        String sample() {
            return switch (kind) {
                case INT, LONG -> "1";
                case DOUBLE -> "0.5";
                case BOOL -> "true";
                case STRING_LIST -> "[\"a\"]";
                case TIME_SPAN -> "\"30s\"";
                case DATA_SIZE -> "\"64MB\"";
                case TOKEN -> detail.isEmpty() ? "\"x\"" : detail;
                case STRING, RAW, NONE -> "\"x\"";
            };
        }

        /// A one-key document holding this entry under its concrete header.
        String document() {
            return "[" + concreteScope() + "]\n" + (isWholeSection() ? "bogus = \"x\"" : key + " = " + sample()) + "\n";
        }
    }

    private static final String TEXT = """
        # --- live, fixed sections (ConfigLoader read sites) ---
        cluster|environment|LIVE|STRING|
        cluster|{nodes,core_max,max_nodes}|LIVE|INT|
        cluster|tls|LIVE|BOOL|
        cluster.ports|{management,cluster}|LIVE|INT|
        cluster.ports|management_protocol|LIVE|TOKEN|
        dht.replication|cooldown_delay|LIVE|TIME_SPAN|
        dht.replication|cooldown_delay_ms|LIVE|LONG|
        dht.replication|cooldown_rate|LIVE|INT|
        durable-entity|read-linearization|LIVE|TOKEN|
        membership|split_timeout|LIVE|TIME_SPAN|
        streaming|{publish_forward_timeout,read_forward_timeout,isr_lag_max,promotion_escape_after}|LIVE|TIME_SPAN|
        streaming|{seal_run_age,replication_batch_max_delay,owner_lease,owner_lease_renewal}|LIVE|TIME_SPAN|
        streaming|{max_read_response_bytes,segment_disk_max_bytes,dht_segment_max_bytes,seal_run_bytes}|LIVE|DATA_SIZE|
        streaming|{seal_merge_bytes,max_memory_bytes,seal_pending_cap_bytes}|LIVE|DATA_SIZE|
        streaming|{reshuffle_concurrency,seal_run_events,replication_batch_max_events}|LIVE|INT|
        streaming|caught_up_max_lag_offsets|LIVE|LONG|
        streaming|clock_drift_bound|LIVE|DOUBLE|
        node|{heap,gc}|LIVE|STRING|
        tls|auto_generate|LIVE|BOOL|
        tls|{cert_path,key_path,ca_path,cluster_secret}|LIVE|STRING|
        docker|{network,image}|LIVE|STRING|
        kubernetes|{namespace,service_type,storage_class}|LIVE|STRING|
        slice|artifact_archive_retention|LIVE|STRING|
        slice|repositories|LIVE|STRING_LIST|
        slice|artifact_max_versions|LIVE|INT|
        app-http|enabled|LIVE|BOOL|
        app-http|port|LIVE|INT|
        app-http|{max_request_size,min_body_rate}|LIVE|DATA_SIZE|
        app-http|{security_mode,api_version_header,jwks_url,jwt_algorithm,issuer,audience,role_claim}|LIVE|STRING|
        app-http|{protocol,api_versioning_detection}|LIVE|TOKEN|
        app-http|read_timeout|LIVE|TIME_SPAN|
        app-http|{jwks_cache_ttl_seconds,clock_skew_seconds}|LIVE|LONG|
        app-http|{auth_schemes,api_keys}|LIVE|STRING_LIST|
        app-http.tls|{cert_path,key_path}|LIVE|STRING|
        management|security_mode|LIVE|STRING|
        cloud|provider|LIVE|STRING|
        storage.encryption|active_key_id|LIVE|STRING|
        storage.encryption|streams_encrypted|LIVE|BOOL|
        alerts|enabled|LIVE|BOOL|
        alerts|{hysteresis_margin,entity_checkpoint_lag_warning,entity_checkpoint_lag_critical}|LIVE|DOUBLE|
        alerts.webhook|enabled|LIVE|BOOL|
        alerts.webhook|urls|LIVE|STRING_LIST|
        alerts.webhook|retry_count|LIVE|INT|
        alerts.webhook|timeout|LIVE|TIME_SPAN|
        alerts.events|enabled|LIVE|BOOL|
        # GUESS: [backup] keys come from the S1a2 note, not from a read site in the enumeration.
        backup|{enabled,restore}|LIVE|BOOL|
        backup|{path,remote}|LIVE|STRING|
        # --- live, [timeouts.*] (the dead ones among them are not identifiable from raw.tsv; all listed live) ---
        timeouts.invocation|{timeout,invoker_timeout,retry_base_delay}|LIVE|TIME_SPAN|
        timeouts.invocation|max_retries|LIVE|INT|
        timeouts.forwarding|{retry_delay,app_timeout,management_timeout,request_budget,management_request_budget}|LIVE|TIME_SPAN|
        timeouts.forwarding|max_retries|LIVE|INT|
        timeouts.deployment|{loading,activating,deactivating,unloading,activation_chain,transition_retry_delay}|LIVE|TIME_SPAN|
        timeouts.deployment|{reconciliation_interval,apply_deadline,apply_schema_pause_max}|LIVE|TIME_SPAN|
        timeouts.deployment|max_lifecycle_retries|LIVE|INT|
        timeouts.rolling_update|{kv_operation,terminal_retention,cleanup_grace_period}|LIVE|TIME_SPAN|
        timeouts.cluster|{hello,reconciliation_interval,ping_interval,channel_protection}|LIVE|TIME_SPAN|
        timeouts.cluster|{core_absence,community_absence,offline_buffer_cap}|LIVE|TIME_SPAN|
        timeouts.consensus|{sync_retry_interval,cleanup_interval,proposal_timeout,phase_stall_check,git_persistence}|LIVE|TIME_SPAN|
        timeouts.election|{base_delay,per_rank_delay,retry_delay}|LIVE|TIME_SPAN|
        timeouts.swim|{period,probe_timeout,suspect_timeout}|LIVE|TIME_SPAN|
        timeouts.observability|{metrics_sliding_window,event_loop_probe,sampler_recalculation,invocation_cleanup}|LIVE|TIME_SPAN|
        timeouts.observability|{trace_store_capacity,alert_history_size}|LIVE|INT|
        timeouts.dht|{operation,anti_entropy_interval}|LIVE|TIME_SPAN|
        timeouts.worker|{heartbeat_interval,heartbeat_timeout,metrics_aggregation}|LIVE|TIME_SPAN|
        timeouts.security|{websocket_auth,dns_query,cert_renewal_retry}|LIVE|TIME_SPAN|
        timeouts.repository|{http_timeout,locate_timeout}|LIVE|TIME_SPAN|
        timeouts.scaling|{evaluation_interval,warmup_period,slice_cooldown,community_cooldown}|LIVE|TIME_SPAN|
        timeouts.scaling|{auto_heal_startup_cooldown,auto_heal_provisioning_timeout,auto_heal_swim_hints_ttl}|LIVE|TIME_SPAN|
        timeouts.storage_maintenance|interval|LIVE|TIME_SPAN|
        # --- live, open-pattern sections (instance name = *) ---
        # GUESS: only the four [storage.*] instance keys seen in existing tests; S1a2 counted 14 instance + 9 shared.
        storage.*|{wal_path,disk_path,snapshot_path}|LIVE|STRING|
        storage.*|encrypted|LIVE|BOOL|
        app-http.api-keys.*|name|LIVE|STRING|
        app-http.api-keys.*|authorization_role|LIVE|STRING|
        app-http.api-keys.*|roles|LIVE|STRING_LIST|
        # --- free-form maps: every key accepted, none typed ---
        {cloud.credentials,cloud.compute,cloud.load_balancer,cloud.discovery,cloud.secrets}||FREE_MAP|NONE|
        storage.encryption.keys||FREE_MAP|NONE|
        # --- removed ---
        # GUESS: note text for target_rf.
        dht.replication|target_rf|REMOVED|NONE|replication factor is derived from the cluster size
        worker||REMOVED|NONE|worker nodes were folded into the node layer
        worker.swim||REMOVED|NONE|worker membership uses the cluster SWIM settings
        """;

    private static final List<Entry> ENTRIES = parse(TEXT);

    private NodeLayerModel() {}

    /// Every expanded row of the model.
    static List<Entry> entries() {
        return ENTRIES;
    }

    /// The fixed (non-pattern) sections that carry live keys, in declaration order.
    static List<String> sections() {
        return entries().stream()
                        .filter(e -> e.status() == Status.LIVE && !e.isOpenPattern())
                        .map(Entry::scope)
                        .distinct()
                        .toList();
    }

    /// The open-section patterns that carry live keys.
    static List<String> patterns() {
        return entries().stream()
                        .filter(e -> e.status() == Status.LIVE && e.isOpenPattern())
                        .map(Entry::scope)
                        .distinct()
                        .toList();
    }

    /// Every live key.
    static List<Entry> liveKeys() {
        return withStatus(Status.LIVE).toList();
    }

    /// Every removed key or whole section; `detail` is the refusal note.
    static List<Entry> removed() {
        return withStatus(Status.REMOVED).toList();
    }

    /// Every key or whole section that belongs to another layer; `detail` is that layer.
    static List<Entry> belongsIn() {
        return withStatus(Status.BELONGS_IN).toList();
    }

    /// The free-form map sections.
    static List<String> freeMaps() {
        return withStatus(Status.FREE_MAP).map(Entry::scope).toList();
    }

    /// The first live key of a section or pattern, for building a valid document body.
    static Entry firstLive(String scope) {
        return liveKeys().stream()
                         .filter(e -> e.scope().equals(scope))
                         .findFirst()
                         .orElseThrow();
    }

    private static Stream<Entry> withStatus(Status status) {
        return entries().stream()
                        .filter(e -> e.status() == status);
    }

    private static List<Entry> parse(String text) {
        return text.lines()
                   .map(String::strip)
                   .filter(line -> !line.isEmpty() && !line.startsWith("#"))
                   .flatMap(NodeLayerModel::parseLine)
                   .toList();
    }

    private static Stream<Entry> parseLine(String line) {
        var columns = line.split("\\|", -1);
        var status = Status.valueOf(columns[2]);
        var kind = Kind.valueOf(columns[3]);
        var detail = columns.length > 4
                     ? columns[4]
                     : "";

        return expand(columns[0]).stream()
                                 .flatMap(scope -> expandKeys(columns[1]).map(key -> Entry.entry(scope,
                                                                                                  key,
                                                                                                  status,
                                                                                                  kind,
                                                                                                  detail)));
    }

    private static Stream<String> expandKeys(String keys) {
        return keys.isEmpty()
               ? Stream.of("")
               : expand(keys).stream()
                             .flatMap(k -> Stream.of(k.split(",")));
    }

    /// Expands the first `{a,b}` group, recursively, into one text per alternative.
    private static List<String> expand(String text) {
        var open = text.indexOf('{');

        if (open < 0) {
            return List.of(text);
        }

        var close = text.indexOf('}', open);
        var result = new ArrayList<String>();

        for (var alternative : text.substring(open + 1, close)
                                   .split(",")) {
            result.addAll(expand(text.substring(0, open) + alternative + text.substring(close + 1)));
        }
        return result;
    }
}
