// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.config.cluster;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.pragmatica.aether.environment.BackupPathRule;
import org.pragmatica.aether.environment.SourceName;
import org.pragmatica.config.toml.TomlDocument;
import org.pragmatica.config.toml.TomlError;
import org.pragmatica.config.toml.TomlParser;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.parse.Number;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.option;
import static org.pragmatica.lang.Result.success;
import static org.pragmatica.lang.parse.TimeSpan.timeSpan;


@SuppressWarnings({"JBCT-SEQ-01", "JBCT-UTIL-02"})
public final class ClusterBootstrapConfigParser {
    private static final Logger log = LoggerFactory.getLogger(ClusterBootstrapConfigParser.class);
    /// The left-out runtime sections already reported: the server reads its stored text on every reconcile pass, so each is
    /// reported once per process. New ones cannot be submitted, so the set stays as small as the texts stored before.
    private static final Set<String> REPORTED_RUNTIMES = ConcurrentHashMap.newKeySet();

    private ClusterBootstrapConfigParser() {}

    private static final Pattern TIMEOUT_PATTERN = Pattern.compile("[0-9]+[smh]");
    private static final String REQUIRED_CONFIG_VERSION = "1.0.0";
    private static final String CLUSTER_SECTION = "cluster";
    private static final String CLUSTER_CORE_SECTION = "cluster.core";
    private static final String INFRA_SSH_SECTION = "infrastructure.ssh";
    private static final String OPERATIONS_SECTION = "operations";
    private static final String OPERATIONS_AUTO_HEAL_SECTION = "operations.auto_heal";
    private static final String OPERATIONS_TLS_SECTION = "operations.tls";
    private static final String OPERATIONS_TIMEOUTS_SECTION = "operations.timeouts";
    private static final String OPERATIONS_PORTS_SECTION = "operations.ports";
    /// The one true spelling of a source stanza's section prefix: `[source.<name>]`, SINGULAR. Public
    /// because readers outside the parser also address source stanzas by name — notably the CLI's
    /// bootstrap-time credential mining (`BootstrapPhaseProvision.extractStanza`), which duplicated this
    /// literal as a plural `"sources."` and consequently mined nothing from every real config (#521).
    /// Anything that needs to name a source section MUST derive it from here rather than re-spell it.
    public static final String SOURCE_PREFIX = "source.";
    private static final String RUNTIME_PREFIX = "runtime.";
    private static final String TEMPLATE_PREFIX = "template.";
    private static final String FIREWALL_SUFFIX = ".firewall";
    private static final String DATABASES_PREFIX = "databases.";
    private static final Set<String> ROLE_NAMES = Set.of("core", "worker", "spot");

    /// The parse of a text its reader holds: the CLI bootstrap and the text of an apply request. The log text of a refusal
    /// quotes the value; a text the SERVER holds is read with [#parseStored]. #480 — the
    /// W6 `config_version` gate ([#validateConfigVersion]) runs FIRST, before template inheritance
    /// resolution, so an old/newer-format config surfaces the Q1 named error rather than a
    /// template-resolution error. (A former `parseFile` overload existed but had zero callers, #479 —
    /// deleted.) A runtime section it cannot read is left out: [#parseSubmitted] refuses it, [#parseStored] reports it.
    public static Result<ClusterBootstrapConfig> parse(String content) {
        return resolvedDocument(content).flatMap(ClusterBootstrapConfigParser::fromDocument);
    }

    private static Result<TomlDocument> resolvedDocument(String content) {
        return TomlParser.parse(content)
                         .mapError(ClusterConfigError.ParseFailed::withoutQuote)
                         .flatMap(ClusterBootstrapConfigParser::validateConfigVersion)
                         .flatMap(resolved -> TemplateInheritanceResolver.resolve(resolved).mapError(ClusterBootstrapConfigParser::wrapError));
    }

    /// The parse of a text the server holds (the committed configuration): the same verdict as [#parse], with a refusal that names
    /// `section.key` and the expectation in BOTH texts and never the value, because the server's callers put `message()` into logs,
    /// operator warnings and records. A runtime section that [#parseSubmitted] refuses today may be committed already, and a refusal
    /// here would leave the cluster without its configuration, so it is left out with a warning.
    public static Result<ClusterBootstrapConfig> parseStored(String content) {
        return resolvedDocument(content).flatMap(ClusterBootstrapConfigParser::fromStoredDocument)
                               .mapError(ClusterConfigError.ParseFailed::withoutQuote);
    }

    private static Result<ClusterBootstrapConfig> fromStoredDocument(TomlDocument resolved) {
        return fromDocument(resolved).onSuccess(_ -> reportUnreadRuntimes(resolved));
    }

    @Contract
    private static void reportUnreadRuntimes(TomlDocument resolved) {
        runtimeSections(resolved).flatMap(section -> runtimeRefusal(resolved, section))
                       .map(cause -> ClusterConfigError.ParseFailed.withoutQuote(cause).clientDetail())
                       .filter(REPORTED_RUNTIMES::add)
                       .forEach(detail -> log.warn("Stored cluster configuration: a runtime section is left out, none of its settings apply: {}",
                                                   detail));
    }

    private static Stream<Cause> runtimeRefusal(TomlDocument doc, String section) {
        return parseOneRuntime(doc, section).fold(Stream::of, _ -> Stream.empty());
    }

    /// The parse for a document an operator SUBMITS now: the bootstrap file and `POST /api/v1/cluster/config`. It refuses removed
    /// keys that [#parse] must keep accepting, because clusters already store documents carrying them and re-read them at runtime.
    public static Result<ClusterBootstrapConfig> parseSubmitted(String content) {
        return TomlParser.parse(content)
                         .mapError(ClusterConfigError.ParseFailed::withoutQuote)
                         .flatMap(ClusterBootstrapConfigParser::refuseRemovedCoreKeys)
                         .flatMap(submitted -> parseRefusingUnreadSections(submitted, content));
    }

    /// The parse verdict comes first. A document that passes it can still carry a `firewall` setting [#parseFirewallRules] does
    /// not read or a runtime section without a valid type, which [#parse] ignores: clusters may store such a document, so only a
    /// SUBMITTED one is refused.
    private static Result<ClusterBootstrapConfig> parseRefusingUnreadSections(TomlDocument submitted, String content) {
        return parse(content).flatMap(config -> refuseUnreadSections(submitted, config));
    }

    private static Result<ClusterBootstrapConfig> refuseUnreadSections(TomlDocument submitted,
                                                                       ClusterBootstrapConfig config) {
        return TemplateInheritanceResolver.resolve(submitted).flatMap(resolved -> unreadSectionsVerdict(resolved, config));
    }

    private static Result<ClusterBootstrapConfig> unreadSectionsVerdict(TomlDocument resolved,
                                                                        ClusterBootstrapConfig config) {
        return firewallVerdict(resolved, config).flatMap(_ -> runtimeVerdict(resolved, config));
    }

    private static Result<ClusterBootstrapConfig> runtimeVerdict(TomlDocument resolved, ClusterBootstrapConfig config) {
        return Result.allOf(runtimeSections(resolved).map(section -> parseOneRuntime(resolved, section)).toList()).map(_ -> config);
    }

    private static Result<ClusterBootstrapConfig> firewallVerdict(TomlDocument resolved,
                                                                  ClusterBootstrapConfig config) {
        return unreadFirewall(resolved,
                              config.sources().keySet()).fold(() -> success(config),
                                                              ClusterConfigError.ParseFailed::result);
    }

    private static Option<ClusterConfigError.ParseFailed> unreadFirewall(TomlDocument doc, Set<String> sourceNames) {
        return unreadSourceFirewall(doc, sourceNames).orElse(() -> unreadTemplateFirewall(doc));
    }

    private static Option<ClusterConfigError.ParseFailed> unreadSourceFirewall(TomlDocument doc,
                                                                               Set<String> sourceNames) {
        var unread = sourceNames.stream()
                                .map(name -> SOURCE_PREFIX + name)
                                .filter(section -> hasUnreadFirewall(doc, section))
                                .findFirst();

        return Option.from(unread).map(section -> sourceFirewallRefused(section + FIREWALL_SUFFIX));
    }

    private static boolean hasUnreadFirewall(TomlDocument doc, String sourceSection) {
        var firewallSection = sourceSection + FIREWALL_SUFFIX;
        var ingressKey = firewallSection + ".allow_ingress";

        return doc.keys(sourceSection)
                  .contains("firewall") || doc.hasTableArray(firewallSection) || hasIngressSubTable(doc, ingressKey) || hasUnreadIngressValue(doc,
                                                                                                                                              firewallSection,
                                                                                                                                              ingressKey);
    }

    private static boolean hasUnreadIngressValue(TomlDocument doc, String firewallSection, String ingressKey) {
        var besideTables = doc.hasTableArray(ingressKey);

        return inlineIngress(doc, firewallSection).filter(value -> !isReadIngress(value, besideTables))
                            .isPresent();
    }

    /// `[<ingressKey>]` or anything below it makes `allow_ingress` a table; `[[<ingressKey>]]` itself is the list that is read.
    private static boolean hasIngressSubTable(TomlDocument doc, String ingressKey) {
        var below = ingressKey + ".";

        return doc.sectionNames()
                  .stream()
                  .anyMatch(name -> name.equals(ingressKey) || name.startsWith(below)) || doc.tableArrayNames()
                                                                                             .stream()
                                                                                             .anyMatch(name -> name.startsWith(below));
    }

    /// A list is read, unless it holds rules beside `[[...allow_ingress]]` tables: then only the list is.
    private static boolean isReadIngress(Object value, boolean besideTables) {
        return value instanceof List<?> list && (list.isEmpty() || !besideTables);
    }

    /// Template inheritance carries sections, not arrays of tables, so a `[[template.<name>.firewall...]]` table is never read.
    private static Option<ClusterConfigError.ParseFailed> unreadTemplateFirewall(TomlDocument doc) {
        var unread = doc.tableArrayNames()
                        .stream()
                        .filter(ClusterBootstrapConfigParser::isTemplateFirewallTable)
                        .findFirst();

        return Option.from(unread).map(ClusterBootstrapConfigParser::templateFirewallRefused);
    }

    private static boolean isTemplateFirewallTable(String tableArrayName) {
        return tableArrayName.startsWith(TEMPLATE_PREFIX) && (tableArrayName + ".").lastIndexOf(FIREWALL_SUFFIX + ".") >= TEMPLATE_PREFIX.length();
    }

    private static ClusterConfigError.ParseFailed sourceFirewallRefused(String firewallSection) {
        return parseFailed(unreadFirewallDetail(firewallSection)
                          + ", or [[" + firewallSection
                          + ".allow_ingress]] tables");
    }

    private static ClusterConfigError.ParseFailed templateFirewallRefused(String tableArrayName) {
        var owner = tableArrayName.substring(0, (tableArrayName + ".").lastIndexOf(FIREWALL_SUFFIX + "."));

        return parseFailed(unreadFirewallDetail(owner + FIREWALL_SUFFIX));
    }

    private static String unreadFirewallDetail(String firewallSection) {
        return firewallSection
             + ".allow_ingress: the firewall section has the wrong form. Write allow_ingress = [{ port = 8070 }] in [" + firewallSection
             + "]";
    }

    /// `[cluster.core] max_unavailable` bounded a rolling restart that no command performs (#3925).
    private static Result<TomlDocument> refuseRemovedCoreKeys(TomlDocument doc) {
        return doc.keys(CLUSTER_CORE_SECTION)
                  .contains("max_unavailable")
               ? parseFailed(PreflightRule.INERT_KEY_REFUSED.prefix()
                            + "[cluster.core] max_unavailable was removed: no command ever used it."
                            + " Delete the max_unavailable line (#3925).").result()
               : success(doc);
    }

    /// #1573: the `[rollback]` policy is validated here, typed, so a bad value refuses the apply; the runtime
    /// reads it back through [RollbackPolicyParser#fromClusterToml]. #1564: the `[replication]` defaults the same
    /// way, read back through [ReplicationDefaultsParser#fromClusterToml].
    public static Result<ClusterBootstrapConfig> fromDocument(TomlDocument doc) {
        // #1455: typed reads answer Option and default a present-but-wrong-typed value; the document
        // records those reads and the parse refuses here naming every one.
        return RollbackPolicyParser.parse(doc)
                                   .flatMap(_ -> ReplicationDefaultsParser.parse(doc))
                                   .flatMap(_ -> parseConfigVersion(doc))
                                   .flatMap(_ -> parseClusterIdentity(doc).flatMap(cluster -> buildConfig(doc, cluster)))
                                   .flatMap(config -> doc.requireNoTypeMismatches()
                                                         .mapError(ClusterBootstrapConfigParser::mismatchRefused)
                                                         .map(_ -> config));
    }

    private static Result<ClusterBootstrapConfig> buildConfig(TomlDocument doc, ClusterIdentity cluster) {
        var coreTopology = parseCoreTopology(doc);
        var sources = parseSources(doc);
        var runtimes = parseRuntimes(doc);
        var infrastructure = parseInfrastructure(doc);
        var operations = parseOperations(doc);

        return Result.all(sources,
                          operations,
                          CommunityPolicyParser.parse(doc),
                          parseFleetMaxNodes(doc))
                     .flatMap((s, ops, policy, maxNodes) -> CommunityPlacementParser.parse(doc, s).map(communities -> ClusterBootstrapConfig.clusterBootstrapConfig(cluster,
                                                                                                                                                                    coreTopology,
                                                                                                                                                                    s,
                                                                                                                                                                    runtimes,
                                                                                                                                                                    infrastructure,
                                                                                                                                                                    ops,
                                                                                                                                                                    communities,
                                                                                                                                                                    policy,
                                                                                                                                                                    maxNodes)));
    }

    /// `[cluster] max_nodes` — the fleet-wide node cap, a first-class cluster field (rc6 spec §8.1).
    /// Absent → unbounded; present → at least 1 (the node-side `0` "unset" sentinel is not an operator value here).
    private static Result<Option<Integer>> parseFleetMaxNodes(TomlDocument doc) {
        return doc.getInt(CLUSTER_SECTION, MAX_NODES_KEY)
                  .fold(() -> success(none()),
                        value -> requirePositiveMaxNodes(CLUSTER_SECTION + "." + MAX_NODES_KEY, value));
    }

    /// W6 — document-level format gate (RFC-0016 §3.5). `config_version` is the version of the whole
    /// persisted cluster-TOML format; every read (bootstrap parse AND the KV-persisted re-parse the
    /// leader/CTM does) requires an EXACT match with this build's [#REQUIRED_CONFIG_VERSION]. Absent or
    /// older → re-bootstrap; NEWER → refuse loudly (binary-rollback-after-migration: restore the
    /// pre-upgrade persisted state). There is no `absent = legacy-baseline` and no migration ladder in
    /// rc3 (designed in RFC-0016 §3.5, built only when the first real rung exists); a persisted config
    /// whose format changes (e.g. W3's SourceProfile) bumps this constant.
    private static Result<String> parseConfigVersion(TomlDocument doc) {
        return doc.getString("", "config_version")
                  .toResult(parseFailed("Persisted config has no config_version (document format version); this build requires " + REQUIRED_CONFIG_VERSION
                                       + " — re-bootstrap the cluster."))
                  .flatMap(ClusterBootstrapConfigParser::validateVersionValue);
    }

    private static Result<String> validateVersionValue(String version) {
        if (REQUIRED_CONFIG_VERSION.equals(version)) {
            return success(version);
        }

        return isNewerThanRequired(version)
               ? versionRefused(version,
                                " is NEWER than this build supports (" + REQUIRED_CONFIG_VERSION
                               + "); restore the pre-upgrade persisted state — this build "
                               + "cannot read a forward-versioned config.").result()
               : versionRefused(version,
                                " is not supported by this build (requires " + REQUIRED_CONFIG_VERSION
                               + ") — re-bootstrap the cluster.").result();
    }

    private static ClusterConfigError.ParseFailed versionRefused(String version, String verdict) {
        return new ClusterConfigError.ParseFailed("Persisted config_version '" + version + "'" + verdict,
                                                  "Persisted config_version" + verdict);
    }

    private static boolean isNewerThanRequired(String version) {
        return compareConfigVersion(version, REQUIRED_CONFIG_VERSION) > 0;
    }

    private static int compareConfigVersion(String left, String right) {
        var leftParts = versionParts(left);
        var rightParts = versionParts(right);

        return IntStream.range(0,
                               Math.max(leftParts.size(),
                                        rightParts.size()))
                        .map(i -> Integer.compare(partOrZero(leftParts, i),
                                                  partOrZero(rightParts, i)))
                        .filter(cmp -> cmp != 0)
                        .findFirst()
                        .orElse(0);
    }

    private static List<Integer> versionParts(String version) {
        return Arrays.stream(version.split("\\."))
                     .map(part -> Number.parseInt(part).or(0))
                     .toList();
    }

    private static int partOrZero(List<Integer> parts, int index) {
        return index < parts.size()
               ? parts.get(index)
               : 0;
    }

    private static Result<TomlDocument> validateConfigVersion(TomlDocument doc) {
        return parseConfigVersion(doc).map(_ -> doc);
    }

    private static Result<ClusterIdentity> parseClusterIdentity(TomlDocument doc) {
        var name = doc.getString(CLUSTER_SECTION, "name").toResult(parseFailed("Missing required field: cluster.name"));
        var version = doc.getString(CLUSTER_SECTION, "version")
                         .toResult(parseFailed("Missing required field: cluster.version"));

        return Result.all(name, version).flatMap(ClusterIdentity::clusterIdentity);
    }

    private static CoreTopology parseCoreTopology(TomlDocument doc) {
        if (!doc.hasSection(CLUSTER_CORE_SECTION)) {
            return CoreTopology.defaultCoreTopology();
        }

        var min = doc.getInt(CLUSTER_CORE_SECTION, "min");
        var max = doc.getInt(CLUSTER_CORE_SECTION, "max");

        return CoreTopology.coreTopology(min, max);
    }

    private static Result<Map<String, SourceProfile>> parseSources(TomlDocument doc) {
        var sourceNames = collectSourceNames(doc.sectionNames());
        var sources = new LinkedHashMap<String, SourceProfile>();

        for (var name : sourceNames) {
            var result = parseOneSource(doc, name);

            if (result.isFailure()) {
                return result.map(_ -> sources);
            }

            result.onSuccess(profile -> sources.put(name, profile));
        }

        return success(sources);
    }

    private static Set<String> collectSourceNames(Set<String> sectionNames) {
        var names = new LinkedHashMap<String, Boolean>();

        for (var section : sectionNames) {
            if (!section.startsWith(SOURCE_PREFIX)) {
                continue;
            }

            var rest = section.substring(SOURCE_PREFIX.length());
            var dotIndex = rest.indexOf('.');

            if (dotIndex < 0) {
                names.put(rest, true);
            } else {
                names.put(rest.substring(0, dotIndex), true);
            }
        }

        return names.keySet();
    }

    /// The parse boundary for a source's NAME. A section key is raw input — `[source.]` yields a blank
    /// one — and a blank name makes the `aether-source` label selector match everything or nothing, so
    /// it is rejected here rather than carried as a `String` to the provider edge.
    private static Result<SourceProfile> parseOneSource(TomlDocument doc, String name) {
        var parentSection = SOURCE_PREFIX + name;

        return Result.all(parseSourceName(name, parentSection), parseSourceType(doc, parentSection)).flatMap((sourceName, type) -> buildSourceProfile(doc,
                                                                                                                                                      sourceName,
                                                                                                                                                      parentSection,
                                                                                                                                                      type));
    }

    private static Result<SourceName> parseSourceName(String name, String section) {
        return SourceName.sourceName(name).mapError(cause -> framing(cause,
                                                                     text -> "Invalid source name in [" + section
                                                                            + "]: " + text));
    }

    private static Result<SourceType> parseSourceType(TomlDocument doc, String section) {
        return doc.getString(section, "type")
                  .toResult(parseFailed("Missing required field: " + section + ".type"))
                  .flatMap(SourceType::sourceType)
                  .mapError(cause -> sourceTypeRefused(section, cause));
    }

    private static ClusterConfigError.ParseFailed sourceTypeRefused(String section, Cause cause) {
        return new ClusterConfigError.ParseFailed(cause.message(), section + ".type: " + wrapError(cause).clientDetail());
    }

    private static Result<SourceProfile> buildSourceProfile(TomlDocument doc,
                                                            SourceName name,
                                                            String section,
                                                            SourceType type) {
        return Result.all(parseProvider(doc, section),
                          parseReplacementCeiling(doc, section),
                          parseCapacityProfile(doc, section),
                          parseFirewallRules(doc,
                                             name.value()))
                     .map((provider, ceiling, capacity, firewallRules) -> assembleSourceProfile(doc,
                                                                                                name,
                                                                                                section,
                                                                                                type,
                                                                                                provider,
                                                                                                ceiling,
                                                                                                capacity,
                                                                                                firewallRules))
                     .flatMap(profile -> validateBackupPath(section, profile));
    }

    /// #1968: the repository path a source's `node_config` `[backup]` names is mounted into the node's container (or created on its
    /// host), so it must be absolute: a relative one renders a mount Docker refuses. A **Docker** source's node has no host directory:
    /// its repository lives on a per-node named volume, which Docker creates root-owned for any mount point except under `/data`
    /// (where the image's `aether` user owns it), so there the path must also be under `/data`. Refused at load, not at first write.
    private static Result<SourceProfile> validateBackupPath(String section, SourceProfile profile) {
        var path = profile.nodeConfig().flatMap(NodeUserDataRenderer::backupPath);

        return path.map(value -> backupPathVerdict(section,
                                                   profile.type(),
                                                   value.strip()).map(_ -> profile))
                   .or(Result.success(profile));
    }

    private static Result<String> backupPathVerdict(String section, SourceType type, String path) {
        return BackupPathRule.refusal(path, type == SourceType.DOCKER).fold(() -> Result.success(path),
                                                                            reason -> backupPathRefused(section
                                                                                                       + ".node_config.backup.path",
                                                                                                        type,
                                                                                                        reason).<String> result());
    }

    /// The rule's reason quotes the path, so the client text states the expectation itself.
    private static ClusterConfigError.ParseFailed backupPathRefused(String key, SourceType type, String reason) {
        var expectation = type == SourceType.DOCKER
                          ? " must be an absolute path under /data"
                          : " must be an absolute path";

        return new ClusterConfigError.ParseFailed(key + " " + reason, key + expectation);
    }

    /// #1049 — `replacement_ceiling` is optional (absent → the runtime's ten-minute default), but a
    /// present value that is not a positive duration must fail loudly: a typo silently falling back to the
    /// default would leave an operator believing a ceiling is in force that is not, and a zero ceiling
    /// would re-dispatch every replacement the moment it was minted.
    private static Result<Option<TimeSpan>> parseReplacementCeiling(TomlDocument doc, String section) {
        return doc.getString(section, REPLACEMENT_CEILING_KEY)
                  .fold(() -> success(none()),
                        raw -> resolveReplacementCeiling(section, raw));
    }

    private static Result<Option<TimeSpan>> resolveReplacementCeiling(String section, String raw) {
        return timeSpan(raw).mapError(cause -> ClusterConfigError.ParseFailed.duration(section
                                                                                      + "." + REPLACEMENT_CEILING_KEY,
                                                                                       cause,
                                                                                       raw))
                       .map(parsed -> TimeSpan.fromDuration(parsed.duration()))
                       .flatMap(ceiling -> requirePositiveCeiling(section, raw, ceiling))
                       .flatMap(ceiling -> requireCeilingAboveMinimum(section, raw, ceiling))
                       .map(Option::some);
    }

    private static Result<TimeSpan> requirePositiveCeiling(String section, String raw, TimeSpan ceiling) {
        if (ceiling.nanos() <= 0) {
            return ClusterConfigError.ParseFailed.quoting(section
                                                         + "." + REPLACEMENT_CEILING_KEY
                                                         + " must be a positive duration, e.g. \"10m\"",
                                                          raw).result();
        }

        return success(ceiling);
    }

    /// #1049 — refuse, at load, a ceiling that cannot outlast the first-listing floor plus a join allowance
    /// ([SourceProfile#MINIMUM_REPLACEMENT_CEILING]); never clamp it, so the operator sees the value that
    /// is in force.
    private static Result<TimeSpan> requireCeilingAboveMinimum(String section, String raw, TimeSpan ceiling) {
        if (ceiling.nanos() <= SourceProfile.MINIMUM_REPLACEMENT_CEILING.nanos()) {
            return ClusterConfigError.ParseFailed.quoting(section
                                                         + "." + REPLACEMENT_CEILING_KEY
                                                         + " must exceed " + SourceProfile.MINIMUM_REPLACEMENT_CEILING.duration().toMinutes()
                                                         + "m: the " + SourceProfile.REPLACEMENT_FIRST_LISTING_FLOOR.duration().toMinutes()
                                                         + "m an absent replacement is watched for plus a " + SourceProfile.REPLACEMENT_JOIN_ALLOWANCE.duration().toMinutes()
                                                         + "m join allowance; a shorter ceiling re-dispatches replacements that are still booting",
                                                          raw)
                                                 .result();
        }

        return success(ceiling);
    }

    /// rc6 spec §8.1 [P-SRC1] — the source capacity profile: `lead_time` (a duration per role, in the
    /// `[source.<name>.lead_time]` sub-table keyed by role name), `max_nodes`, `preference`, `cost_class`,
    /// `fallback`. Every key is optional and takes its default when absent; a present key that is
    /// malformed is refused at load, naming the key, never defaulted: a typo silently falling back would
    /// leave an operator believing a limit or ranking is in force that is not.
    private record CapacityProfile(Map<NodeRole, TimeSpan> leadTime,
                                   Option<Integer> maxNodes,
                                   int preference,
                                   CostClass costClass,
                                   SourceFallback fallback) {}

    private static Result<CapacityProfile> parseCapacityProfile(TomlDocument doc, String section) {
        return Result.all(parseLeadTimes(doc, section),
                          parseSourceMaxNodes(doc, section),
                          parseCostClass(doc, section),
                          parseSourceFallback(doc, section)).map((leadTime, maxNodes, costClass, fallback) -> new CapacityProfile(leadTime,
                                                                                                                                  maxNodes,
                                                                                                                                  doc.getInt(section,
                                                                                                                                             PREFERENCE_KEY)
                                                                                                                                     .or(SourceProfile.DEFAULT_PREFERENCE),
                                                                                                                                  costClass,
                                                                                                                                  fallback));
    }

    private static Result<Map<NodeRole, TimeSpan>> parseLeadTimes(TomlDocument doc, String section) {
        return doc.hasKey(section, LEAD_TIME_KEY)
               ? parseFailed(section
                            + "." + LEAD_TIME_KEY
                            + " must be a per-role sub-table [" + section
                            + "." + LEAD_TIME_KEY
                            + "] with one duration per role, e.g. core = \"65s\"; a scalar or inline-table value is not accepted").result()
               : parseLeadTimeSubTable(doc, section);
    }

    private static Result<Map<NodeRole, TimeSpan>> parseLeadTimeSubTable(TomlDocument doc, String section) {
        var leadTimeSection = section + "." + LEAD_TIME_KEY;
        var leadTimes = new LinkedHashMap<NodeRole, TimeSpan>();

        for (var roleName : doc.keys(leadTimeSection)) {
            var parsed = parseLeadTimeEntry(doc, leadTimeSection, roleName);

            if (parsed.isFailure()) {
                return parsed.map(_ -> leadTimes);
            }

            parsed.onSuccess(entry -> leadTimes.put(entry.getKey(), entry.getValue()));
        }

        return success(leadTimes);
    }

    private static Result<Map.Entry<NodeRole, TimeSpan>> parseLeadTimeEntry(TomlDocument doc,
                                                                            String leadTimeSection,
                                                                            String roleName) {
        return NodeRole.nodeRole(roleName)
                       .mapError(cause -> framing(cause, text -> leadTimeSection + "." + roleName + ": " + text))
                       .flatMap(role -> doc.getString(leadTimeSection, roleName)
                                           .toResult(parseFailed(leadTimeSection
                                                                + "." + roleName
                                                                + " must be a duration string, e.g. \"65s\""))
                                           .flatMap(raw -> parseLeadTime(leadTimeSection + "." + roleName, raw))
                                           .map(leadTime -> Map.entry(role, leadTime)));
    }

    private static Result<TimeSpan> parseLeadTime(String path, String raw) {
        return timeSpan(raw).mapError(cause -> ClusterConfigError.ParseFailed.duration(path, cause, raw))
                       .map(parsed -> TimeSpan.fromDuration(parsed.duration()))
                       .flatMap(leadTime -> requirePositiveLeadTime(path, raw, leadTime));
    }

    private static Result<TimeSpan> requirePositiveLeadTime(String path, String raw, TimeSpan leadTime) {
        return leadTime.nanos() > 0
               ? success(leadTime)
               : ClusterConfigError.ParseFailed.quoting(path + " must be a positive duration, e.g. \"65s\"", raw).result();
    }

    private static Result<Option<Integer>> parseSourceMaxNodes(TomlDocument doc, String section) {
        return doc.getInt(section, MAX_NODES_KEY)
                  .fold(() -> success(none()),
                        value -> requirePositiveMaxNodes(section + "." + MAX_NODES_KEY, value));
    }

    private static Result<Option<Integer>> requirePositiveMaxNodes(String path, int value) {
        return value >= 1
               ? success(Option.some(value))
               : new ClusterConfigError.ParseFailed(path + " must be >= 1 (was " + value + ")", path + " must be >= 1").result();
    }

    private static Result<CostClass> parseCostClass(TomlDocument doc, String section) {
        return doc.getString(section, COST_CLASS_KEY)
                  .fold(() -> success(CostClass.ONDEMAND),
                        raw -> CostClass.costClass(raw).mapError(cause -> notListed(section + "." + COST_CLASS_KEY,
                                                                                    cause,
                                                                                    raw)));
    }

    private static Result<SourceFallback> parseSourceFallback(TomlDocument doc, String section) {
        return doc.getString(section, FALLBACK_KEY)
                  .fold(() -> success(SourceFallback.ALLOW),
                        raw -> SourceFallback.sourceFallback(raw).mapError(cause -> notListed(section
                                                                                             + "." + FALLBACK_KEY,
                                                                                              cause,
                                                                                              raw)));
    }

    private static final String LEAD_TIME_KEY = "lead_time";
    private static final String MAX_NODES_KEY = "max_nodes";
    private static final String PREFERENCE_KEY = "preference";
    private static final String COST_CLASS_KEY = "cost_class";
    private static final String FALLBACK_KEY = "fallback";
    private static final String REPLACEMENT_CEILING_KEY = "replacement_ceiling";

    /// `provider` is optional (SSH / forge / docker sources have none) but must NOT be silently
    /// dropped on a typo. Absent → `Success(None)`; present + valid → `Success(Some)`; present +
    /// invalid → a loud `ParseFailed` naming the bad value and the valid provider names, matching
    /// how `type` fails loudly at [#parseSourceType]. Before this, an invalid provider resolved to
    /// `Option.empty()`, dropping cloud-provider identity from the source profile without a word.
    private static Result<Option<CloudProviderName>> parseProvider(TomlDocument doc, String section) {
        return doc.getString(section, "provider")
                  .fold(() -> success(none()),
                        raw -> resolveProvider(section, raw));
    }

    private static Result<Option<CloudProviderName>> resolveProvider(String section, String raw) {
        return CloudProviderName.cloudProviderName(raw)
                                .map(Option::some)
                                .mapError(cause -> notListed(section + ".provider", cause, raw));
    }

    private static SourceProfile assembleSourceProfile(TomlDocument doc,
                                                       SourceName name,
                                                       String section,
                                                       SourceType type,
                                                       Option<CloudProviderName> provider,
                                                       Option<TimeSpan> replacementCeiling,
                                                       CapacityProfile capacity,
                                                       List<FirewallRule> firewallRules) {
        var credentials = doc.getString(section, "credentials");
        var region = doc.getString(section, "region");
        var zone = doc.getString(section, "zone");
        var zones = doc.getStringList(section, "zones").or(List.of());
        var user = doc.getString(section, "user");
        var key = doc.getString(section, "key");
        var sshPort = doc.getInt(section, "ssh_port");
        var loadBalancer = parseLoadBalancerMode(doc, section, type);
        var loadBalancerIps = doc.getStringList(section, "load_balancer_ips").or(List.of());
        var loadBalancerEndpoint = doc.getString(section, "load_balancer_endpoint");
        var databases = parseDatabases(doc, section);
        var roles = parseRoles(doc, name.value(), type);
        var nodeConfig = parseNodeConfig(doc, name.value());

        return SourceProfile.sourceProfile(name,
                                           type,
                                           provider,
                                           credentials,
                                           region,
                                           zone,
                                           zones,
                                           user,
                                           key,
                                           sshPort,
                                           loadBalancer,
                                           loadBalancerIps,
                                           loadBalancerEndpoint,
                                           databases,
                                           roles,
                                           firewallRules,
                                           nodeConfig,
                                           replacementCeiling,
                                           capacity.leadTime(),
                                           capacity.maxNodes(),
                                           capacity.preference(),
                                           capacity.costClass(),
                                           capacity.fallback());
    }

    private static Option<TomlDocument> parseNodeConfig(TomlDocument doc, String sourceName) {
        var prefix = SOURCE_PREFIX + sourceName + ".node_config";
        var prefixWithDot = prefix + ".";
        var sections = new LinkedHashMap<String, Map<String, Object>>();

        for (var section : doc.sectionNames()) {
            if (section.equals(prefix)) {
                sections.put("",
                             Map.copyOf(doc.sections().get(section)));
                continue;
            }

            if (section.startsWith(prefixWithDot)) {
                var innerName = section.substring(prefixWithDot.length());

                sections.put(innerName,
                             Map.copyOf(doc.sections().get(section)));
            }
        }

        if (sections.isEmpty()) {
            return Option.empty();
        }

        return Option.some(new TomlDocument(Map.copyOf(sections), Map.of()));
    }

    private static LoadBalancerMode parseLoadBalancerMode(TomlDocument doc, String section, SourceType type) {
        return doc.getParsed(section,
                             "load_balancer",
                             "one of: none, external, elected",
                             raw -> LoadBalancerMode.loadBalancerMode(raw).option())
                  .or(defaultLoadBalancerMode(type));
    }

    private static LoadBalancerMode defaultLoadBalancerMode(SourceType type) {
        return type == SourceType.FORGE
               ? LoadBalancerMode.ELECTED
               : LoadBalancerMode.NONE;
    }

    private static Map<String, String> parseDatabases(TomlDocument doc, String section) {
        var databases = new LinkedHashMap<String, String>();
        var dbSection = section + ".databases";

        if (doc.hasSection(dbSection)) {
            doc.getSection(dbSection).forEach(databases::put);

            return databases;
        }

        option(doc.sections().get(section)).onPresent(data -> extractInlineDatabases(data, databases));

        return databases;
    }

    private static void extractInlineDatabases(Map<String, Object> sectionData, Map<String, String> databases) {
        sectionData.entrySet()
                   .stream()
                   .filter(entry -> entry.getKey()
                                         .startsWith(DATABASES_PREFIX))
                   .forEach(entry -> databases.put(entry.getKey().substring(DATABASES_PREFIX.length()),
                                                   entry.getValue().toString()));
    }

    private static Map<NodeRole, RoleSubTable> parseRoles(TomlDocument doc, String sourceName, SourceType type) {
        var roles = new LinkedHashMap<NodeRole, RoleSubTable>();

        for (var roleName : ROLE_NAMES) {
            var roleSection = SOURCE_PREFIX + sourceName + "." + roleName;

            if (!doc.hasSection(roleSection)) {
                continue;
            }

            NodeRole.nodeRole(roleName).onSuccess(role -> roles.put(role, parseRoleSubTable(doc, roleSection, type)));
        }

        return roles;
    }

    private static RoleSubTable parseRoleSubTable(TomlDocument doc, String section, SourceType type) {
        var count = doc.getInt(section, "count");
        var hosts = doc.getStringList(section, "hosts");
        var instanceType = doc.getString(section, "instance_type");
        var image = doc.getString(section, "image");
        var runtimeRef = doc.getString(section, "runtime").or(defaultRuntimeRef(type));

        return RoleSubTable.roleSubTable(count, hosts, instanceType, image, runtimeRef);
    }

    private static String defaultRuntimeRef(SourceType type) {
        return switch (type) {
            case FORGE -> "ember";
            case DOCKER -> "docker";
            default -> "default";
        };
    }

    /// Both TOML spellings of `allow_ingress` must parse:
    ///
    /// - inline array under an explicit `[source.X.firewall]` section, and
    /// - a bare array-of-tables `[[source.X.firewall.allow_ingress]]`, which needs NO
    ///   `[source.X.firewall]` header — and is exactly what `aether cluster init` writes.
    ///
    /// Gating the whole lookup on `hasSection(source.X.firewall)` dropped the second shape silently,
    /// so every wizard-generated firewall block parsed to zero rules while the file plainly contained
    /// them. That is a second inertness layer beneath #574: even once the rules were applied, the
    /// ones the wizard produced never reached [SourceProfile].
    private static Result<List<FirewallRule>> parseFirewallRules(TomlDocument doc, String sourceName) {
        var firewallSection = SOURCE_PREFIX + sourceName + FIREWALL_SUFFIX;
        var ingressKey = firewallSection + ".allow_ingress";
        var inline = inlineFirewallTables(doc, firewallSection);

        return parseFirewallList(ingressKey,
                                 inline.isEmpty()
                                 ? doc.getTableArray(ingressKey).or(List.of())
                                 : inline);
    }

    private static List<?> inlineFirewallTables(TomlDocument doc, String firewallSection) {
        return listOrEmpty(inlineIngress(doc, firewallSection).or(List.of()));
    }

    private static Option<Object> inlineIngress(TomlDocument doc, String firewallSection) {
        return option(doc.sections().get(firewallSection)).flatMap(section -> option(section.get("allow_ingress")));
    }

    private static List<?> listOrEmpty(Object value) {
        return value instanceof List<?> list
               ? list
               : List.of();
    }

    private static Result<List<FirewallRule>> parseFirewallList(String ingressKey, List<?> entries) {
        return Result.allOf(entries.stream().map(entry -> parseFirewallEntry(ingressKey, entry)).toList());
    }

    private static Result<FirewallRule> parseFirewallEntry(String ingressKey, Object entry) {
        return entry instanceof Map<?, ?> table
               ? parseOneFirewallRule(ingressKey, table)
               : parseFailed(ingressKey + " entries must be tables, e.g. { port = 8070 }").result();
    }

    private static Result<FirewallRule> parseOneFirewallRule(String ingressKey, Map<?, ?> table) {
        var protocol = option(table.get("protocol")).map(String::valueOf).or("tcp");
        var sourceCidr = option(table.get("source_cidr")).map(String::valueOf).or("0.0.0.0/0");
        var description = option(table.get("description")).map(String::valueOf);

        return firewallPort(ingressKey + ".port", option(table.get("port"))).map(port -> FirewallRule.firewallRule(port,
                                                                                                                   protocol,
                                                                                                                   sourceCidr,
                                                                                                                   description));
    }

    private static Result<Integer> firewallPort(String key, Option<?> value) {
        return value.fold(() -> parseFailed(key + " is required").result(),
                          present -> firewallPortNumber(key, present));
    }

    /// The number parser's text quotes the value, so the refusal states the expectation itself. A number outside the `int` range is
    /// refused here, because narrowing it could give a valid port; [ClusterBootstrapConfigValidator] checks the port range.
    private static Result<Integer> firewallPortNumber(String key, Object value) {
        return switch (value) {
            case Integer i -> success(i);
            case Long l when l == l.intValue() -> success(l.intValue());
            case Long _ -> parseFailed(key + " must be between 1 and 65535").result();
            case String s -> Number.parseInt(s).mapError(_ -> ClusterConfigError.ParseFailed.quoting(key
                                                                                                    + " must be an integer",
                                                                                                     s));
            default -> parseFailed(key + " must be an integer").result();
        };
    }

    /// A section without a valid type is left out here; who reads the text decides whether that is refused or reported.
    private static Map<String, RuntimeProfile> parseRuntimes(TomlDocument doc) {
        var runtimes = new LinkedHashMap<String, RuntimeProfile>();

        runtimeSections(doc).forEach(section -> parseOneRuntime(doc, section).onSuccess(profile -> runtimes.put(runtimeName(section),
                                                                                                                profile)));

        return runtimes;
    }

    private static Stream<String> runtimeSections(TomlDocument doc) {
        return doc.sectionNames()
                  .stream()
                  .filter(ClusterBootstrapConfigParser::isRuntimeSection);
    }

    private static boolean isRuntimeSection(String section) {
        return section.startsWith(RUNTIME_PREFIX) && !runtimeName(section).contains(".");
    }

    private static String runtimeName(String section) {
        return section.substring(RUNTIME_PREFIX.length());
    }

    private static Result<RuntimeProfile> parseOneRuntime(TomlDocument doc, String section) {
        return doc.getString(section, "type")
                  .toResult(parseFailed("Missing required field: " + section + ".type"))
                  .flatMap(raw -> parseRuntimeType(section, raw))
                  .map(type -> buildRuntimeProfile(doc, section, type));
    }

    private static Result<RuntimeType> parseRuntimeType(String section, String raw) {
        return RuntimeType.runtimeType(raw).mapError(cause -> notListed(section + ".type", cause, raw));
    }

    private static RuntimeProfile buildRuntimeProfile(TomlDocument doc, String section, RuntimeType type) {
        var image = doc.getString(section, "image");
        var jvmArgs = doc.getString(section, "jvm_args");
        var jarUrl = doc.getString(section, "jar_url");
        var jarSha256 = doc.getString(section, "jar_sha256");

        return RuntimeProfile.runtimeProfile(type, image, jvmArgs, jarUrl, jarSha256);
    }

    private static InfrastructureConfig parseInfrastructure(TomlDocument doc) {
        return InfrastructureConfig.infrastructureConfig(parseSshConfig(doc));
    }

    private static Option<SshDeploymentConfig> parseSshConfig(TomlDocument doc) {
        if (!doc.hasSection(INFRA_SSH_SECTION)) {
            return Option.empty();
        }

        var keyFiles = collectSshKeyFiles(doc);
        var authorizedKeys = doc.getStringList(INFRA_SSH_SECTION, "authorized_keys").or(List.of());

        return Option.some(SshDeploymentConfig.sshDeploymentConfig(keyFiles, authorizedKeys));
    }

    private static List<String> collectSshKeyFiles(TomlDocument doc) {
        var single = doc.getString(INFRA_SSH_SECTION, "public_key_file").map(s -> List.of(s)).or(List.of());
        var multiple = doc.getStringList(INFRA_SSH_SECTION, "public_key_files").or(List.of());

        if (multiple.isEmpty()) {
            return single;
        }

        return multiple;
    }

    private static Result<OperationsConfig> parseOperations(TomlDocument doc) {
        if (!doc.hasSection(OPERATIONS_SECTION) && !doc.hasSection(OPERATIONS_AUTO_HEAL_SECTION) && !doc.hasSection(OPERATIONS_TLS_SECTION) && !doc.hasSection(OPERATIONS_TIMEOUTS_SECTION) && !doc.hasSection(OPERATIONS_PORTS_SECTION)) {
            return success(OperationsConfig.defaultOperationsConfig());
        }

        return parseAutoHealSpec(doc).map(autoHeal -> OperationsConfig.operationsConfig(autoHeal,
                                                                                        parseTlsConfig(doc),
                                                                                        parseTimeoutsConfig(doc),
                                                                                        parsePortMapping(doc)));
    }

    /// #675: every `[operations.auto_heal]` key other than `enabled` parsed into `AutoHealSpec` and
    /// reached no node — the runtime's `AutoHealConfig` is built from the NODE config (`[cluster]
    /// max_nodes`, `[timeouts.scaling] auto_heal_*`), never from this document. A tunable that changes
    /// nothing is refused loudly, mirroring PF-25 (`enabled = false`) and PF-23, and the refusal names
    /// EVERY stale key at once so one bootstrap attempt reports them all.
    private static final List<String> REMOVED_AUTO_HEAL_KEYS = List.of("retry_interval",
                                                                       "startup_cooldown",
                                                                       "stale_observation_ttl",
                                                                       "quic_miss_promotion_threshold",
                                                                       "provisioning_timeout",
                                                                       "provision_stability_window",
                                                                       "decommissioned_retention",
                                                                       "swim_hints_ttl");

    /// The three removed keys that named a timing the runtime DOES read, and the node-config key
    /// (`[timeouts.scaling]`) that sets it now. The other five named nothing that is read anywhere.
    private static final Map<String, String> AUTO_HEAL_NODE_KEYS = Map.of("startup_cooldown",
                                                                          "auto_heal_startup_cooldown",
                                                                          "provisioning_timeout",
                                                                          "auto_heal_provisioning_timeout",
                                                                          "swim_hints_ttl",
                                                                          "auto_heal_swim_hints_ttl");

    private static Result<AutoHealSpec> parseAutoHealSpec(TomlDocument doc) {
        if (doc.hasSection(OPERATIONS_AUTO_HEAL_SECTION)) {
            var enabled = doc.getBoolean(OPERATIONS_AUTO_HEAL_SECTION, "enabled").or(true);

            return refuseRemovedAutoHealKeys(doc).map(_ -> AutoHealSpec.autoHealSpec(enabled));
        }

        return success(doc.getBoolean(OPERATIONS_SECTION, "auto_heal")
                          .map(AutoHealSpec::autoHealSpec)
                          .or(AutoHealSpec.defaultAutoHealSpec()));
    }

    private static Result<Unit> refuseRemovedAutoHealKeys(TomlDocument doc) {
        var present = doc.keys(OPERATIONS_AUTO_HEAL_SECTION);
        var removed = REMOVED_AUTO_HEAL_KEYS.stream().filter(present::contains).toList();

        return removed.isEmpty()
               ? Result.unitResult()
               : removedAutoHealKeys(removed);
    }

    private static Result<Unit> removedAutoHealKeys(List<String> keys) {
        var them = keys.size() == 1
                   ? "it"
                   : "them";

        return parseFailed(PreflightRule.INERT_KEY_REFUSED.prefix()
                          + "[operations.auto_heal] " + String.join(", ", keys)
                          + " never took effect — the node builds its auto-heal settings from its own aether.toml"
                          + " and never reads this document. Remove " + them
                          + " (#675)." + relocatedAutoHealKeys(keys)).result();
    }

    /// Where each live timing is set now, so the refusal is not a dead end for an operator who tuned one.
    private static String relocatedAutoHealKeys(List<String> keys) {
        var relocated = keys.stream()
                            .filter(AUTO_HEAL_NODE_KEYS::containsKey)
                            .map(key -> key + " -> [timeouts.scaling] " + AUTO_HEAL_NODE_KEYS.get(key))
                            .collect(Collectors.joining(", "));

        return relocated.isEmpty()
               ? ""
               : " Set the live timing in the NODE config instead: " + relocated
                + " (from this file: [source.<name>.node_config.timeouts.scaling]).";
    }

    private static TlsDeploymentConfig parseTlsConfig(TomlDocument doc) {
        if (!doc.hasSection(OPERATIONS_TLS_SECTION)) {
            return TlsDeploymentConfig.defaultTlsConfig();
        }

        var autoGenerate = doc.getBoolean(OPERATIONS_TLS_SECTION, "auto_generate").or(true);

        return TlsDeploymentConfig.tlsDeploymentConfig(autoGenerate);
    }

    /// #1455: the bootstrap orchestrator reads these as a whole number with an `s`, `m` or `h` suffix and takes its default
    /// for anything else, so `"soon"` or `"10d"` was accepted here and silently replaced by the default there.
    private static Option<String> timeout(TomlDocument doc, String key) {
        return doc.getParsed(OPERATIONS_TIMEOUTS_SECTION,
                             key,
                             "a whole number with an s, m or h suffix, such as 300s, 5m or 1h",
                             raw -> option(raw).filter(TIMEOUT_PATTERN.asMatchPredicate()));
    }

    private static TimeoutsConfig parseTimeoutsConfig(TomlDocument doc) {
        if (!doc.hasSection(OPERATIONS_TIMEOUTS_SECTION)) {
            return TimeoutsConfig.defaultTimeoutsConfig();
        }

        var healthCheck = timeout(doc, "health_check").or("300s");
        var quorumFormation = timeout(doc, "quorum_formation").or("600s");

        return TimeoutsConfig.timeoutsConfig(healthCheck, quorumFormation);
    }

    private static PortMapping parsePortMapping(TomlDocument doc) {
        if (!doc.hasSection(OPERATIONS_PORTS_SECTION)) {
            return PortMapping.defaultPortMapping();
        }

        var cluster = doc.getInt(OPERATIONS_PORTS_SECTION, "cluster").or(8090);
        var management = doc.getInt(OPERATIONS_PORTS_SECTION, "management").or(8080);
        var appHttp = doc.getInt(OPERATIONS_PORTS_SECTION, "app_http").or(8070);
        var swim = doc.getInt(OPERATIONS_PORTS_SECTION, "swim").or(8190);

        return PortMapping.portMapping(cluster, management, appHttp, swim);
    }

    private static ClusterConfigError.ParseFailed parseFailed(String detail) {
        return new ClusterConfigError.ParseFailed(detail);
    }

    private static ClusterConfigError.ParseFailed framing(Cause cause, Fn1<String, String> frame) {
        return ClusterConfigError.ParseFailed.framing(cause, frame);
    }

    private static ClusterConfigError.ParseFailed wrapError(Cause cause) {
        return framing(cause, text -> text);
    }

    /// The operator needs `section.key` to find a wrong-typed value, so the client text keeps the section, never the value.
    private static ClusterConfigError.ParseFailed mismatchRefused(Cause cause) {
        return cause instanceof TomlError.TypeMismatches refused
               ? new ClusterConfigError.ParseFailed(refused.message(),
                                                    refused.describing(ClusterBootstrapConfigValidator::expectationInSection))
               : wrapError(cause);
    }

    /// The refusal of a value outside a fixed list: `cause` states the list and never the value.
    private static ClusterConfigError.ParseFailed notListed(String key, Cause cause, String raw) {
        return ClusterConfigError.ParseFailed.quoting(key + ": " + cause.message(), raw);
    }
}
