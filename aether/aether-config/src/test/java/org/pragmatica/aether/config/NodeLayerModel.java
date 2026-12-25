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
///  - `detail`: REMOVED, the refusal note; BELONGS_IN, the owning layer; LIVE TOKEN or RAW, a valid TOML literal.
///
/// MARKED GUESSES (the table test or S1b must settle them): the `[backup]` kinds (the keys are read through their text
/// form with an environment override), the `getParsed` keys typed TOKEN with a sample (`anchor_retention`,
/// `max_block_bytes`, `prefetch_max_in_flight`), the `target_rf` removal note, the REMOVED note of the dead
/// `[timeouts.*]` keys and of the shared-tier secret keys, and the BELONGS_IN detail text.
///
/// Precedence: a key row beats the whole-section row of the same scope (`[worker] zone` belongs in the environment
/// variable; any other `[worker]` key is refused as part of the removed section).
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
                case TOKEN, RAW -> detail.isEmpty() ? "\"x\"" : detail;
                case STRING, NONE -> "\"x\"";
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
        # Written by BootstrapOverlayGenerator into every bootstrapped node TOML; read through ConfigurationProvider, not ConfigLoader.
        cluster|{name,genesis_voters}|LIVE|STRING|
        cluster.ports|{management,cluster}|LIVE|INT|
        cluster.ports|management_protocol|LIVE|TOKEN|"h1"
        durable-entity|read-linearization|LIVE|TOKEN|"no-op-round"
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
        app-http|protocol|LIVE|TOKEN|"h1"
        app-http|api_versioning_detection|LIVE|TOKEN|"path"
        app-http|read_timeout|LIVE|TIME_SPAN|
        app-http|{jwks_cache_ttl_seconds,clock_skew_seconds}|LIVE|LONG|
        app-http|{auth_schemes,api_keys}|LIVE|STRING_LIST|
        app-http.tls|{cert_path,key_path}|LIVE|STRING|
        management|security_mode|LIVE|STRING|
        cloud|provider|LIVE|STRING|
        storage|{chunk_size_bytes,write_window,read_ahead}|LIVE|INT|
        storage|compression|LIVE|TOKEN|"none"
        storage|namespace|LIVE|STRING|
        storage.encryption|active_key_id|LIVE|STRING|
        storage.encryption|streams_encrypted|LIVE|BOOL|
        alerts|enabled|LIVE|BOOL|
        alerts|{hysteresis_margin,entity_checkpoint_lag_warning,entity_checkpoint_lag_critical}|LIVE|DOUBLE|
        alerts.webhook|enabled|LIVE|BOOL|
        alerts.webhook|urls|LIVE|STRING_LIST|
        alerts.webhook|retry_count|LIVE|INT|
        alerts.webhook|timeout|LIVE|TIME_SPAN|
        alerts.events|enabled|LIVE|BOOL|
        app-http.upload|{max_size_ceiling,min_body_rate,max_in_flight_size}|LIVE|DATA_SIZE|
        app-http.upload|{max_concurrent,max_concurrent_per_principal}|LIVE|INT|
        app-http.upload|{idle_timeout,unclaimed_ttl}|LIVE|TIME_SPAN|
        app-http.upload|streaming_ingest|LIVE|BOOL|
        # GUESS: [backup] kinds. ConfigLoader.backupKey reads every key through getString (text form, environment override).
        backup|enabled|LIVE|RAW|true
        backup|restore|LIVE|TOKEN|"auto"
        backup|{path,remote}|LIVE|STRING|
        # --- live, [timeouts.*]: the keys some main consumer reads ---
        timeouts.invocation|{timeout,invoker_timeout}|LIVE|TIME_SPAN|
        timeouts.invocation|max_retries|LIVE|INT|
        timeouts.forwarding|{retry_delay,app_timeout,management_timeout,request_budget,management_request_budget}|LIVE|TIME_SPAN|
        timeouts.forwarding|max_retries|LIVE|INT|
        timeouts.deployment|{loading,activating,deactivating,unloading,activation_chain,transition_retry_delay}|LIVE|TIME_SPAN|
        timeouts.deployment|{reconciliation_interval,apply_deadline,apply_schema_pause_max}|LIVE|TIME_SPAN|
        timeouts.cluster|{hello,reconciliation_interval,ping_interval}|LIVE|TIME_SPAN|
        timeouts.cluster|{core_absence,community_absence,offline_buffer_cap}|LIVE|TIME_SPAN|
        timeouts.election|{base_delay,per_rank_delay,retry_delay}|LIVE|TIME_SPAN|
        timeouts.swim|{period,probe_timeout,suspect_timeout}|LIVE|TIME_SPAN|
        timeouts.observability|{metrics_sliding_window,event_loop_probe,invocation_cleanup}|LIVE|TIME_SPAN|
        timeouts.dht|{operation,anti_entropy_interval}|LIVE|TIME_SPAN|
        timeouts.scaling|{auto_heal_startup_cooldown,auto_heal_provisioning_timeout,auto_heal_swim_hints_ttl}|LIVE|TIME_SPAN|
        timeouts.storage_maintenance|interval|LIVE|TIME_SPAN|
        # --- live, open-pattern sections (instance name = *) ---
        # [storage.<instance>]: ConfigLoader.storageFromSection (14 keys).
        storage.*|{disk_path,snapshot_path,wal_path,snapshot_max_interval}|LIVE|STRING|
        storage.*|{memory_max_bytes,disk_max_bytes}|LIVE|LONG|
        storage.*|{snapshot_mutation_threshold,snapshot_retention_count}|LIVE|INT|
        storage.*|{encrypted,promotion,prefetch}|LIVE|BOOL|
        storage.*|{prefetch_max_in_flight,max_block_bytes}|LIVE|TOKEN|1
        storage.*|anchor_retention|LIVE|TOKEN|2
        # [storage.<instance>.shared]: SharedTierConfig (9 keys; any key other than `kind` needs kind = "s3").
        storage.*.shared|kind|LIVE|TOKEN|"dht"
        storage.*.shared|{endpoint,region,bucket,prefix}|LIVE|STRING|
        storage.*.shared|path_style|LIVE|BOOL|
        storage.*.shared|credentials|LIVE|TOKEN|"env"
        storage.*.shared|max_inflight|LIVE|INT|
        storage.*.shared|request_timeout|LIVE|TIME_SPAN|
        # [cloud.sources.<source>]: written per cloud source into a CORE node's TOML by SourceCloudBindings.putSource, read by SourceCloudBindings.read.
        cloud.sources.*|provider|LIVE|STRING|
        app-http.api-keys.*|name|LIVE|STRING|
        app-http.api-keys.*|authorization_role|LIVE|STRING|
        app-http.api-keys.*|roles|LIVE|STRING_LIST|
        # --- free-form maps: every key accepted, none typed ---
        {cloud.credentials,cloud.compute,cloud.load_balancer,cloud.discovery,cloud.secrets,cloud.security}||FREE_MAP|NONE|
        # The per-source sub-tables SourceCloudBindings writes and reads (credentials, compute, discovery, security): operator-supplied keys, untyped.
        {cloud.sources.*.credentials,cloud.sources.*.compute,cloud.sources.*.discovery,cloud.sources.*.security}||FREE_MAP|NONE|
        storage.encryption.keys||FREE_MAP|NONE|
        # --- removed ---
        # GUESS: note text for target_rf (names the cluster's [replication] section; ConfigLoaderTest pins it).
        dht.replication|target_rf|REMOVED|NONE|the DHT replication factor and confirmation factor come from the cluster's [replication] section (replication_factor, confirmation_factor)
        # #4685: no reader.
        dht.replication|{cooldown_delay,cooldown_delay_ms,cooldown_rate}|REMOVED|NONE|the node has no replication cooldown; the period of DHT repair is [timeouts.dht] anti_entropy_interval
        worker||REMOVED|NONE|worker nodes were folded into the node layer
        worker.swim||REMOVED|NONE|worker membership uses the cluster SWIM settings
        # The 24 [timeouts.*] keys that ConfigLoader parses and no main code reads (re-verified S1a4).
        timeouts.invocation|retry_base_delay|REMOVED|NONE|no node component reads it
        # #4685: no reader; the notes say what applies instead (NodeFsmTimings.FAILED_CYCLES, QuicClusterNetwork.disconnect).
        timeouts.deployment|max_lifecycle_retries|REMOVED|NONE|the node records a failed slice in at most 6 write cycles, spaced by [timeouts.deployment] transition_retry_delay
        timeouts.cluster|channel_protection|REMOVED|NONE|the protection window of a new connection is three times the hello timeout ([timeouts.cluster] hello)
        timeouts.rolling_update|{kv_operation,terminal_retention,cleanup_grace_period}|REMOVED|NONE|no node component reads it
        timeouts.consensus|{sync_retry_interval,cleanup_interval,proposal_timeout,phase_stall_check,git_persistence}|REMOVED|NONE|no node component reads it
        timeouts.observability|{sampler_recalculation,trace_store_capacity,alert_history_size}|REMOVED|NONE|no node component reads it
        timeouts.observability|dashboard_broadcast|REMOVED|NONE|removed with the dashboard
        timeouts.worker|{heartbeat_interval,heartbeat_timeout,metrics_aggregation}|REMOVED|NONE|no node component reads it
        timeouts.security|{websocket_auth,dns_query,cert_renewal_retry}|REMOVED|NONE|no node component reads it
        timeouts.repository|{http_timeout,locate_timeout}|REMOVED|NONE|no node component reads it
        timeouts.scaling|{evaluation_interval,warmup_period,slice_cooldown,community_cooldown}|REMOVED|NONE|no node component reads it
        # GUESS: note text. SharedTierConfig.SECRET_KEYS: inline secrets are rejected; the note names the credential sources SharedTierConfig names.
        storage.*.shared|{access_key,access_key_id,aws_access_key_id,secret,secret_key,secret_access_key,aws_secret_access_key,session_token,aws_session_token,password,token}|REMOVED|NONE|inline secrets are rejected; set credentials to 'env', 'file:<path>' or 'instance'
        # GUESS: note text. A sub-table or dotted key under a shared tier would carry a nested secret; the registry judges sections, so the whole nested section is refused with the same credential sources.
        storage.*.shared.*||REMOVED|NONE|no table or dotted key is accepted under [storage.<name>.shared]; inline secrets are rejected, set credentials to 'env', 'file:<path>' or 'instance'
        # [endpoints.<name>]: ConfigLoader.endpointFromSection.
        endpoints.**|{host,username,password}|LIVE|STRING|
        endpoints.**|port|LIVE|INT|
        # --- belongs in another place (facts-tl66-a batch 6; [timeouts.worker] twins are dead, so heartbeat_* and metrics_aggregation carry no key row) ---
        worker|cluster_port|BELONGS_IN|NONE|[cluster.ports] cluster
        worker|zone|BELONGS_IN|NONE|the AETHER_ZONE environment variable
        worker.swim|{period,probe_timeout,suspect_timeout}|BELONGS_IN|NONE|[timeouts.swim]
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
