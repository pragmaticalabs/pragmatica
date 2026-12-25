// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.config;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.pragmatica.config.toml.layer.ConfigKey;
import org.pragmatica.config.toml.layer.ConfigLayer;
import org.pragmatica.config.toml.layer.KeyScope;
import org.pragmatica.config.toml.layer.LayerBuilder;
import org.pragmatica.config.toml.layer.TableKey;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.parse.DataSize;
import org.pragmatica.lang.parse.TimeSpan;


/// The node layer (`aether.toml`) of the config key registry (#3922): which sections and keys a node's
/// TOML accepts. [#table()] is the declarative key table the layer is built from, one [Row] per registered
/// key (or per whole section or free-form map), so tests and docs read the same table the builder consumes.
///
/// `ConfigLoader` opens its document through [#layer()] before any `populate*` step (S1b2). The layer admits an
/// unregistered section as resource-bound unless it is a near-miss of a registered one. The key handles the
/// registration creates are kept in [#REGISTERED] for the readers ([#handle(String, String)],
/// [#tableHandle(String)]); until they migrate (S1b3), the readers still read the raw document.
///
/// The table lists the scopes that carry rows. Their ancestors that carry none (`[timeouts]` above
/// `[timeouts.swim]`) are registered as sections with no keys, because TOML implies them; they are not rows.
/// `[storage]` itself has rows: a slice's content store resource binds it, next to the `[storage.*]` tiers.
public sealed interface NodeLayer {
    /// The layer name a handle or a refusal carries.
    String NAME = "node";
    /// The refusal note of a `[timeouts.*]` key that is parsed and that no node component reads.
    String NO_READER = "no node component reads it";

    /// What a table row says about its scope and key.
    enum Status {
        /// A key a node reads (or that tooling writes for a node to carry); `kind` names its type.
        LIVE,
        /// A key (or, with an empty `key`, a whole section) that was removed; `detail` is the refusal note.
        REMOVED,
        /// A key (or, with an empty `key`, a whole section) that belongs to another layer; `detail` is that layer's name.
        BELONGS_IN,
        /// A free-form map section: every key is accepted, none is typed.
        FREE_MAP
    }

    /// The type a live key is read as.
    enum Kind {
        /// Not a live key (removed, belongs-in, free-form map).
        NONE,
        STRING,
        INT,
        LONG,
        DOUBLE,
        BOOL,
        STRING_LIST,
        /// A duration text such as `30s`.
        TIME_SPAN,
        /// A size text such as `64MB`.
        DATA_SIZE,
        /// A text from a closed set of tokens.
        TOKEN,
        /// A scalar read through its text form, whatever its TOML type.
        RAW
    }

    /// One row of the key table.
    ///
    /// @param scope  a fixed section (`cluster.ports`) or an open-section pattern (`storage.*`)
    /// @param key    the key name; empty for a whole-section or free-form-map row
    /// @param status live, removed, belongs in another layer, or free-form map
    /// @param kind   the type of a live key, else [Kind#NONE]
    /// @param detail the refusal note (removed), the owning layer (belongs in), or the reader (live)
    record Row(String scope, String key, Status status, Kind kind, String detail) {
        public static Row row(String scope, String key, Status status, Kind kind, String detail) {
            return new Row(scope, key, status, kind, detail);
        }
    }

    /// The layer with the handles its registration created: live keys by `scope|key`, tables by scope.
    record Registered(ConfigLayer layer, Map<String, ConfigKey<?>> keys, Map<String, TableKey> tables) {
        public static Registered registered(ConfigLayer layer,
                                            Map<String, ConfigKey<?>> keys,
                                            Map<String, TableKey> tables) {
            return new Registered(layer, Map.copyOf(keys), Map.copyOf(tables));
        }
    }

    /// What registering one scope created: its table handle (none for a removed or belongs-in section) and its live key handles.
    record Scoped(String scope, Option<TableKey> table, Map<String, ConfigKey<?>> keys) {
        public static Scoped scoped(String scope, Option<TableKey> table, Map<String, ConfigKey<?>> keys) {
            return new Scoped(scope, table, keys);
        }
    }

    /// The declarative key table of the node layer, one place; [#layer()] is built from it.
    List<Row> TABLE = Stream.of(live("cluster", Kind.STRING, "environment", "name", "genesis_voters"),
                                live("cluster", Kind.INT, "nodes", "core_max", "max_nodes"),
                                live("cluster", Kind.BOOL, "tls"),
                                live("cluster.ports", Kind.INT, "management", "cluster"),
                                live("cluster.ports", Kind.TOKEN, "management_protocol"),
                                live("durable-entity", Kind.TOKEN, "read-linearization"),
                                live("membership", Kind.TIME_SPAN, "split_timeout"),
                                live("streaming",
                                     Kind.TIME_SPAN,
                                     "publish_forward_timeout",
                                     "read_forward_timeout",
                                     "isr_lag_max",
                                     "promotion_escape_after",
                                     "seal_run_age",
                                     "replication_batch_max_delay",
                                     "owner_lease",
                                     "owner_lease_renewal"),
                                live("streaming",
                                     Kind.DATA_SIZE,
                                     "max_read_response_bytes",
                                     "segment_disk_max_bytes",
                                     "dht_segment_max_bytes",
                                     "seal_run_bytes",
                                     "seal_merge_bytes",
                                     "max_memory_bytes",
                                     "seal_pending_cap_bytes"),
                                live("streaming",
                                     Kind.INT,
                                     "reshuffle_concurrency",
                                     "seal_run_events",
                                     "replication_batch_max_events"),
                                live("streaming", Kind.LONG, "caught_up_max_lag_offsets"),
                                live("streaming", Kind.DOUBLE, "clock_drift_bound"),
                                live("node", Kind.STRING, "heap", "gc"),
                                live("tls", Kind.BOOL, "auto_generate"),
                                live("tls", Kind.STRING, "cert_path", "key_path", "ca_path", "cluster_secret"),
                                live("docker", Kind.STRING, "network", "image"),
                                live("kubernetes", Kind.STRING, "namespace", "service_type", "storage_class"),
                                live("slice", Kind.STRING, "artifact_archive_retention"),
                                live("slice", Kind.STRING_LIST, "repositories"),
                                live("slice", Kind.INT, "artifact_max_versions"),
                                live("app-http", Kind.BOOL, "enabled"),
                                live("app-http", Kind.INT, "port"),
                                live("app-http", Kind.DATA_SIZE, "max_request_size", "min_body_rate"),
                                live("app-http",
                                     Kind.STRING,
                                     "security_mode",
                                     "api_version_header",
                                     "jwks_url",
                                     "jwt_algorithm",
                                     "issuer",
                                     "audience",
                                     "role_claim"),
                                live("app-http", Kind.TOKEN, "protocol", "api_versioning_detection"),
                                live("app-http", Kind.TIME_SPAN, "read_timeout"),
                                live("app-http", Kind.LONG, "jwks_cache_ttl_seconds", "clock_skew_seconds"),
                                live("app-http", Kind.STRING_LIST, "auth_schemes", "api_keys"),
                                live("app-http.tls", Kind.STRING, "cert_path", "key_path"),
                                live("management", Kind.STRING, "security_mode"),
                                live("cloud", Kind.STRING, "provider"),
                                live("storage", Kind.INT, "chunk_size_bytes", "write_window", "read_ahead"),
                                live("storage", Kind.TOKEN, "compression"),
                                live("storage", Kind.STRING, "namespace"),
                                live("storage.encryption", Kind.STRING, "active_key_id"),
                                live("storage.encryption", Kind.BOOL, "streams_encrypted"),
                                live("alerts", Kind.BOOL, "enabled"),
                                live("alerts",
                                     Kind.DOUBLE,
                                     "hysteresis_margin",
                                     "entity_checkpoint_lag_warning",
                                     "entity_checkpoint_lag_critical"),
                                live("alerts.webhook", Kind.BOOL, "enabled"),
                                live("alerts.webhook", Kind.STRING_LIST, "urls"),
                                live("alerts.webhook", Kind.INT, "retry_count"),
                                live("alerts.webhook", Kind.TIME_SPAN, "timeout"),
                                live("alerts.events", Kind.BOOL, "enabled"),
                                live("app-http.upload",
                                     Kind.DATA_SIZE,
                                     "max_size_ceiling",
                                     "min_body_rate",
                                     "max_in_flight_size"),
                                live("app-http.upload", Kind.INT, "max_concurrent", "max_concurrent_per_principal"),
                                live("app-http.upload", Kind.TIME_SPAN, "idle_timeout", "unclaimed_ttl"),
                                live("app-http.upload", Kind.BOOL, "streaming_ingest"),
                                live("backup", Kind.RAW, "enabled"),
                                live("backup", Kind.TOKEN, "restore"),
                                live("backup", Kind.STRING, "path", "remote"),
                                live("timeouts.invocation", Kind.TIME_SPAN, "timeout", "invoker_timeout"),
                                live("timeouts.invocation", Kind.INT, "max_retries"),
                                live("timeouts.forwarding",
                                     Kind.TIME_SPAN,
                                     "retry_delay",
                                     "app_timeout",
                                     "management_timeout",
                                     "request_budget",
                                     "management_request_budget"),
                                live("timeouts.forwarding", Kind.INT, "max_retries"),
                                live("timeouts.deployment",
                                     Kind.TIME_SPAN,
                                     "loading",
                                     "activating",
                                     "deactivating",
                                     "unloading",
                                     "activation_chain",
                                     "transition_retry_delay",
                                     "reconciliation_interval",
                                     "apply_deadline",
                                     "apply_schema_pause_max"),
                                live("timeouts.cluster",
                                     Kind.TIME_SPAN,
                                     "hello",
                                     "reconciliation_interval",
                                     "ping_interval",
                                     "core_absence",
                                     "community_absence",
                                     "offline_buffer_cap"),
                                live("timeouts.election", Kind.TIME_SPAN, "base_delay", "per_rank_delay", "retry_delay"),
                                live("timeouts.swim", Kind.TIME_SPAN, "period", "probe_timeout", "suspect_timeout"),
                                live("timeouts.observability",
                                     Kind.TIME_SPAN,
                                     "metrics_sliding_window",
                                     "event_loop_probe",
                                     "invocation_cleanup"),
                                live("timeouts.dht", Kind.TIME_SPAN, "operation", "anti_entropy_interval"),
                                live("timeouts.scaling",
                                     Kind.TIME_SPAN,
                                     "auto_heal_startup_cooldown",
                                     "auto_heal_provisioning_timeout",
                                     "auto_heal_swim_hints_ttl"),
                                live("timeouts.storage_maintenance", Kind.TIME_SPAN, "interval"),
                                live("storage.*",
                                     Kind.STRING,
                                     "disk_path",
                                     "snapshot_path",
                                     "wal_path",
                                     "snapshot_max_interval"),
                                live("storage.*", Kind.LONG, "memory_max_bytes", "disk_max_bytes"),
                                live("storage.*", Kind.INT, "snapshot_mutation_threshold", "snapshot_retention_count"),
                                live("storage.*", Kind.BOOL, "encrypted", "promotion", "prefetch"),
                                live("storage.*",
                                     Kind.TOKEN,
                                     "prefetch_max_in_flight",
                                     "max_block_bytes",
                                     "anchor_retention"),
                                live("storage.*.shared", Kind.TOKEN, "kind", "credentials"),
                                live("storage.*.shared", Kind.STRING, "endpoint", "region", "bucket", "prefix"),
                                live("storage.*.shared", Kind.BOOL, "path_style"),
                                live("storage.*.shared", Kind.INT, "max_inflight"),
                                live("storage.*.shared", Kind.TIME_SPAN, "request_timeout"),
                                live("cloud.sources.*", Kind.STRING, "provider"),
                                live("endpoints.**", Kind.STRING, "host", "username", "password"),
                                live("endpoints.**", Kind.INT, "port"),
                                live("app-http.api-keys.*", Kind.STRING, "name", "authorization_role"),
                                live("app-http.api-keys.*", Kind.STRING_LIST, "roles"),
                                freeMap("cloud.credentials",
                                        "cloud.compute",
                                        "cloud.load_balancer",
                                        "cloud.discovery",
                                        "cloud.secrets",
                                        "cloud.security",
                                        "cloud.sources.*.credentials",
                                        "cloud.sources.*.compute",
                                        "cloud.sources.*.discovery",
                                        "cloud.sources.*.security",
                                        "storage.encryption.keys"),
                                removed("dht.replication",
                                        "the DHT replication factor and confirmation factor come from the cluster's [replication] section "
                                       + "(replication_factor, confirmation_factor)",
                                        "target_rf"),
                                removed("dht.replication",
                                        "the node has no replication cooldown; the period of DHT repair is [timeouts.dht] anti_entropy_interval",
                                        "cooldown_delay",
                                        "cooldown_delay_ms",
                                        "cooldown_rate"),
                                removed("worker", "worker nodes were folded into the node layer"),
                                removed("worker.swim", "worker membership uses the cluster SWIM settings"),
                                removed("timeouts.invocation", NO_READER, "retry_base_delay"),
                                removed("timeouts.deployment",
                                        "the node records a failed slice in at most 6 write cycles, spaced by [timeouts.deployment] "
                                       + "transition_retry_delay",
                                        "max_lifecycle_retries"),
                                removed("timeouts.cluster",
                                        "the protection window of a new connection is three times the hello timeout ([timeouts.cluster] hello)",
                                        "channel_protection"),
                                removed("timeouts.rolling_update",
                                        NO_READER,
                                        "kv_operation",
                                        "terminal_retention",
                                        "cleanup_grace_period"),
                                removed("timeouts.consensus",
                                        NO_READER,
                                        "sync_retry_interval",
                                        "cleanup_interval",
                                        "proposal_timeout",
                                        "phase_stall_check",
                                        "git_persistence"),
                                removed("timeouts.observability",
                                        NO_READER,
                                        "sampler_recalculation",
                                        "trace_store_capacity",
                                        "alert_history_size"),
                                removed("timeouts.observability", "removed with the dashboard", "dashboard_broadcast"),
                                removed("timeouts.worker",
                                        NO_READER,
                                        "heartbeat_interval",
                                        "heartbeat_timeout",
                                        "metrics_aggregation"),
                                removed("timeouts.security",
                                        NO_READER,
                                        "websocket_auth",
                                        "dns_query",
                                        "cert_renewal_retry"),
                                removed("timeouts.repository", NO_READER, "http_timeout", "locate_timeout"),
                                removed("timeouts.scaling",
                                        NO_READER,
                                        "evaluation_interval",
                                        "warmup_period",
                                        "slice_cooldown",
                                        "community_cooldown"),
                                removed("storage.*.shared",
                                        "inline secrets are rejected; set credentials to 'env', 'file:<path>' or 'instance'",
                                        "access_key",
                                        "access_key_id",
                                        "aws_access_key_id",
                                        "secret",
                                        "secret_key",
                                        "secret_access_key",
                                        "aws_secret_access_key",
                                        "session_token",
                                        "aws_session_token",
                                        "password",
                                        "token"),
                                removed("storage.*.shared.*",
                                        "no table or dotted key is accepted under [storage.<name>.shared]; inline secrets are rejected, set credentials to 'env', 'file:<path>' or 'instance'"),
                                belongsIn("worker", "[cluster.ports] cluster", "cluster_port"),
                                belongsIn("worker", "the AETHER_ZONE environment variable", "zone"),
                                belongsIn("worker.swim", "[timeouts.swim]", "period", "probe_timeout", "suspect_timeout"))
                            .flatMap(Function.identity())
                            .toList();

    /// The registration of [#TABLE], built once; the handles it created live here.
    Registered REGISTERED = register(TABLE);

    static List<Row> table() {
        return TABLE;
    }

    /// The node layer, built from [#table()].
    static ConfigLayer layer() {
        return REGISTERED.layer();
    }

    /// The handle of a live key of the table, by its scope and key name.
    static Option<ConfigKey<?>> handle(String scope, String key) {
        return Option.option(REGISTERED.keys().get(identity(scope, key)));
    }

    /// The handle of a section, open section or free-form map, by its scope.
    static Option<TableKey> tableHandle(String scope) {
        return Option.option(REGISTERED.tables().get(scope));
    }

    private static Stream<Row> live(String scope, Kind kind, String... keys) {
        return rows(scope, Status.LIVE, kind, "", keys);
    }

    /// Removed keys of a section or, with no key, the whole section.
    private static Stream<Row> removed(String scope, String note, String... keys) {
        return rows(scope, Status.REMOVED, Kind.NONE, note, keys);
    }

    /// Keys of a section that belong to another layer or, with no key, the whole section.
    private static Stream<Row> belongsIn(String scope, String owner, String... keys) {
        return rows(scope, Status.BELONGS_IN, Kind.NONE, owner, keys);
    }

    private static Stream<Row> freeMap(String... scopes) {
        return Stream.of(scopes).flatMap(scope -> rows(scope, Status.FREE_MAP, Kind.NONE, ""));
    }

    private static Stream<Row> rows(String scope, Status status, Kind kind, String detail, String... keys) {
        return keys.length == 0
               ? Stream.of(Row.row(scope, "", status, kind, detail))
               : Stream.of(keys).map(key -> Row.row(scope, key, status, kind, detail));
    }

    private static Registered register(List<Row> rows) {
        var builder = ConfigLayer.builder(NAME).admitResourceBound();
        var scopes = rows.stream().collect(Collectors.groupingBy(Row::scope, LinkedHashMap::new, Collectors.toList()));
        var registered = Stream.concat(scopes.entrySet()
                                             .stream()
                                             .map(scope -> registerScope(builder,
                                                                         scope.getKey(),
                                                                         scope.getValue())),
                                       impliedAncestors(scopes.keySet()).map(ancestor -> registerImplied(builder,
                                                                                                         ancestor)))
                               .toList();

        return Registered.registered(builder.build(), keyHandles(registered), tableHandles(registered));
    }

    private static Scoped registerScope(LayerBuilder builder, String scope, List<Row> rows) {
        return rows.stream()
                   .anyMatch(row -> row.status() == Status.FREE_MAP)
               ? Scoped.scoped(scope,
                               Option.some(builder.freeMap(scope)),
                               Map.of())
               : registerTable(builder, scope, rows);
    }

    private static Scoped registerTable(LayerBuilder builder, String scope, List<Row> rows) {
        return rows.stream()
                   .filter(NodeLayer::isWholeSection)
                   .findFirst()
                   .map(whole -> registerWholeSection(builder, whole, rows))
                   .orElseGet(() -> registerKeys(openedScope(builder, scope),
                                                 scope,
                                                 rows));
    }

    private static boolean isWholeSection(Row row) {
        return row.key()
                  .isEmpty();
    }

    private static KeyScope openedScope(LayerBuilder builder, String scope) {
        return scope.contains("*")
               ? builder.openSection(scope)
               : builder.section(scope);
    }

    /// A removed section keeps the rules of the keys that carry their own (a key that moved elsewhere says where);
    /// a belongs-in section has no key rows.
    private static Scoped registerWholeSection(LayerBuilder builder, Row whole, List<Row> rows) {
        return whole.status() == Status.REMOVED
               ? Scoped.scoped(whole.scope(),
                               Option.none(),
                               liveHandles(withRules(builder.removedSectionExcept(whole.scope(), whole.detail()),
                                                     rows),
                                           rows))
               : whenRegistered(builder.belongsInSection(whole.scope(), whole.detail()),
                                whole.scope());
    }

    private static Scoped whenRegistered(LayerBuilder registered, String scope) {
        return Scoped.scoped(scope, Option.none(), Map.of());
    }

    private static Scoped registerKeys(KeyScope opened, String scope, List<Row> rows) {
        var ruled = withRules(opened, rows);

        return Scoped.scoped(scope,
                             Option.some(ruled.handle()),
                             liveHandles(ruled, rows));
    }

    /// The scope after its removed and belongs-in key rows are registered on it.
    private static KeyScope withRules(KeyScope scope, List<Row> rows) {
        return rows.stream()
                   .filter(row -> !isWholeSection(row))
                   .reduce(scope,
                           NodeLayer::withRule,
                           (first, _) -> first);
    }

    private static KeyScope withRule(KeyScope scope, Row row) {
        return switch (row.status()) {
            case REMOVED -> scope.removed(row.key(), row.detail());
            case BELONGS_IN -> scope.belongsIn(row.key(), row.detail());
            case LIVE, FREE_MAP -> scope;
        };
    }

    private static Map<String, ConfigKey<?>> liveHandles(KeyScope scope, List<Row> rows) {
        return rows.stream()
                   .filter(row -> row.status() == Status.LIVE)
                   .collect(Collectors.<Row, String, ConfigKey<?>> toMap(Row::key,
                                                                         row -> handleOf(scope, row)));
    }

    private static ConfigKey<?> handleOf(KeyScope scope, Row row) {
        return switch (row.kind()) {
            case STRING -> scope.string(row.key());
            case INT -> scope.integer(row.key());
            case LONG -> scope.longValue(row.key());
            case DOUBLE -> scope.decimal(row.key());
            case BOOL -> scope.bool(row.key());
            case STRING_LIST -> scope.stringList(row.key());
            case TIME_SPAN -> timeSpanKey(scope, row.key());
            case DATA_SIZE -> dataSizeKey(scope, row.key());
            case TOKEN, RAW, NONE -> scope.raw(row.key());
        };
    }

    private static ConfigKey<TimeSpan> timeSpanKey(KeyScope scope, String name) {
        return scope.parsed(name,
                            "a duration such as 30s",
                            text -> TimeSpan.timeSpan(text).option());
    }

    private static ConfigKey<DataSize> dataSizeKey(KeyScope scope, String name) {
        return scope.parsed(name,
                            "a size such as 64MB",
                            text -> DataSize.dataSize(text).option());
    }

    /// The fixed ancestors of the scopes that carry no row themselves; a pattern prefix is never one.
    private static Stream<String> impliedAncestors(Set<String> scopes) {
        return scopes.stream()
                     .flatMap(NodeLayer::prefixes)
                     .distinct()
                     .filter(prefix -> !scopes.contains(prefix));
    }

    private static Stream<String> prefixes(String scope) {
        var segments = List.of(scope.split("\\."));

        return IntStream.range(1,
                               segments.size())
                        .mapToObj(count -> String.join(".",
                                                       segments.subList(0, count)))
                        .filter(prefix -> !prefix.contains("*"));
    }

    private static Scoped registerImplied(LayerBuilder builder, String ancestor) {
        return Scoped.scoped(ancestor,
                             Option.some(builder.section(ancestor).handle()),
                             Map.of());
    }

    private static Map<String, ConfigKey<?>> keyHandles(List<Scoped> registered) {
        return registered.stream()
                         .flatMap(scoped -> scoped.keys()
                                                  .entrySet()
                                                  .stream()
                                                  .map(key -> Map.<String, ConfigKey<?>> entry(identity(scoped.scope(),
                                                                                                        key.getKey()),
                                                                                               key.getValue())))
                         .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
    }

    private static Map<String, TableKey> tableHandles(List<Scoped> registered) {
        return registered.stream()
                         .flatMap(scoped -> scoped.table()
                                                  .fold(Stream::<Map.Entry<String, TableKey>> empty,
                                                        table -> Stream.of(Map.entry(scoped.scope(),
                                                                                     table))))
                         .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
    }

    private static String identity(String scope, String key) {
        return scope + "|" + key;
    }

    record unused() implements NodeLayer {}
}
