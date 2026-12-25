// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.forge;

import java.net.URI;
import java.net.http.HttpRequest;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.IntConsumer;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import org.pragmatica.aether.Main;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.aether.ember.EmberCluster;
import org.pragmatica.aether.ember.EmberCluster.ClusterStatus;
import org.pragmatica.aether.ember.EmberCluster.NodeStatus;
import org.pragmatica.aether.ember.EmberCluster.StartFailure;
import org.pragmatica.aether.ember.EmberConfig;
import org.pragmatica.aether.config.AetherConfig;
import org.pragmatica.aether.config.AppHttpConfig;
import org.pragmatica.aether.config.JvmVulnerabilityGate;
import org.pragmatica.aether.config.SecurityMode;
import org.pragmatica.aether.config.TimeoutsConfig;
import org.pragmatica.config.ConfigurationProvider;
import org.pragmatica.aether.forge.load.ConfigurableLoadRunner;
import org.pragmatica.aether.forge.load.LoadConfigLoader;
import org.pragmatica.aether.forge.simulator.EntryPointMetrics;
import org.pragmatica.http.server.HttpServer;
import org.pragmatica.http.server.HttpServerConfig;
import org.pragmatica.hlc.HlcTimestamp;
import org.pragmatica.http.HttpOperations;
import org.pragmatica.http.JdkHttpOperations;
import org.pragmatica.json.JsonMapper;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.parse.Number;
import org.pragmatica.http.HttpResult;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


@SuppressWarnings({"JBCT-RET-01", "JBCT-EX-01"})
public final class ForgeServer {
    private static final Logger log = LoggerFactory.getLogger(ForgeServer.class);
    private static final int MAX_CONTENT_LENGTH = 65536;

    private final StartupConfig startupConfig;
    private final EmberConfig forgeConfig;
    private volatile Option<EmberCluster> cluster = Option.empty();
    private volatile Option<ConfigurableLoadRunner> configurableLoadRunner = Option.empty();
    private volatile Option<ForgeMetrics> metrics = Option.empty();
    private volatile Option<ForgeApiHandler> apiHandler = Option.empty();

    private static final long EVENT_POLL_WARN_INTERVAL_MS = 60_000;
    private static final Pattern JSON_STRING = Pattern.compile("\"[^\"\\\\]*+(?:\\\\.[^\"\\\\]*+)*+\"");
    private static final Pattern EVENT_TIME = Pattern.compile("\"at\":\\{\"packed\":(\\d+)");
    private static final JsonMapper JSON_MAPPER = JsonMapper.defaultJsonMapper();

    private final java.util.concurrent.atomic.AtomicLong lastEventPollWarnMs = new java.util.concurrent.atomic.AtomicLong();

    private volatile Option<HttpServer> httpServer = Option.empty();
    private volatile Option<ScheduledExecutorService> metricsScheduler = Option.empty();
    private final HttpOperations http;
    /// The credential Forge presents on its OWN control-plane calls (currently the startup blueprint
    /// deploy). Empty when no keys are configured, which is the default and leaves every request
    /// unauthenticated exactly as before.
    ///
    /// Enabling app-HTTP security without this made Forge unable to start at all: the deploy POST to
    /// its own leader came back `401 X-API-Key header required`, and `failStartupDeploy` correctly
    /// exited rather than run an empty cluster that looked healthy. Forge must authenticate to the
    /// cluster it just secured.
    private final AtomicReference<Option<String>> operatorApiKey = new AtomicReference<>(Option.none());
    /// One poller, so one `HttpClient`, for the server's lifetime (v1533 C1); the key is read at request time.
    private final NodeEventPoll nodeEventPoll = NodeEventPoll.nodeEventPoll(operatorApiKey::get);
    private final long startTime = System.currentTimeMillis();
    /// The newest node event this Forge has read; the next poll asks for the events strictly after it (#3733). An `Instant`,
    /// so what is sent is always a value the node accepts.
    private volatile Option<Instant> newestEventAt = Option.empty();

    private ForgeServer(StartupConfig startupConfig, EmberConfig forgeConfig) {
        this(startupConfig, forgeConfig, JdkHttpOperations.jdkHttpOperations());
    }

    /// Package-visible so the startup deploy's CALL SITE is pinnable (#1218): a test drives
    /// [#deployBlueprintFromArtifact] against an injected transport, which a helper test cannot do.
    ForgeServer(StartupConfig startupConfig, EmberConfig forgeConfig, HttpOperations http) {
        this.startupConfig = startupConfig;
        this.forgeConfig = forgeConfig;
        this.http = http;
    }

    private static final String VERSION = "Aether Forge " + resolveVersion();

    /// Resolves the running version from the shaded jar's `Implementation-Version` manifest entry
    /// (set by the shade plugin's ManifestResourceTransformer to `${project.version}`), falling back
    /// to `(dev)` when run outside a packaged jar (IDE / tests, where that manifest is absent).
    private static String resolveVersion() {
        return Option.option(ForgeServer.class.getPackage())
                     .flatMap(pkg -> Option.option(pkg.getImplementationVersion()))
                     .or("(dev)");
    }

    public static void main(String[] args) {
        // KVStore dispatcher design 8.1 / #2652: first statement, so an Error escaping a continuation anywhere in this JVM
        // stops it (flush, then halt) exactly as an OOM does.
        Main.installHostFatalEscapeRelay(Runtime.getRuntime()::halt).expect("unreachable: the Forge launcher installs the fatal-escape hook first");
        if (hasFlag(args, "--help", "-h")) {
            printHelp();

            return;
        }

        if (hasFlag(args, "--version", "-V")) {
            System.out.println(VERSION);

            return;
        }
        // #3806 (CVE-2026-114938): refused before the config is read and before any listener binds, as the node's Main does.
        JvmVulnerabilityGate.enforceForThisProcess();
        var startupConfigResult = StartupConfig.startupConfig(args);

        startupConfigResult.onFailure(cause -> {
            log.error("Configuration error: {}", cause.message());
            System.exit(1);
        });
        if (startupConfigResult.isFailure()) {
            return;
        }

        var startupConfig = startupConfigResult.unwrap();
        // #909 - an aether.toml that exists and does not load is refused before anything is created, not dropped to the NONE defaults.
        ForgeAppConfig.loadOrRefuse(startupConfig.forgeConfig(), System::exit);
        var forgeConfig = loadForgeConfig(startupConfig, System::exit);

        printBanner(forgeConfig, startupConfig);
        // #1008 — checked before anything is created, for the whole port range at once. Since #1719 a taken
        // port also fails the QUIC bind itself (BindFailed), but only part-way through the cluster start.
        var quicPortCheck = ForgePortPreflight.ensureQuicPortsFree(forgeConfig.basePort(), forgeConfig.nodes());

        quicPortCheck.onFailure(cause -> log.error("{}", cause.message()));
        if (quicPortCheck.isFailure()) {
            System.exit(1);

            return;
        }
        // #718 - resolved and checked BEFORE anything is created, so a refusal cannot have written or
        // deleted anything. A run that cannot prove it owns populated durable state stops here rather
        // than silently sharing an unrelated project's cluster state.
        var dataDirCheck = ForgeDataDir.inspect(ForgeDataDir.location(startupConfig.forgeConfig()));

        dataDirCheck.onFailure(cause -> log.error("{}",
                                                  cause.message()))
                    .onSuccess(verdict -> log.info("{}",
                                                   verdict.description()));
        if (dataDirCheck.isFailure()) {
            System.exit(1);

            return;
        }

        var server = new ForgeServer(startupConfig, forgeConfig);

        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            log.info("Shutting down...");
            server.stop();
        }));
        try {
            server.start();
        } catch (Exception e) {
            log.error("Failed to start Forge server", e);
            System.exit(1);
        }
    }

    @SuppressWarnings("JBCT-SEQ-01")
    private static boolean hasFlag(String[] args, String longFlag, String shortFlag) {
        for (var arg : args) {
            if (arg.equals(longFlag) || arg.equals(shortFlag)) {
                return true;
            }
        }

        return false;
    }

    private static void printHelp() {
        System.out.println(VERSION);
        System.out.println();
        System.out.println("Start a local Aether Forge development cluster.");
        System.out.println();
        System.out.println("Usage: aether-forge [options]");
        System.out.println();
        System.out.println("Options:");
        System.out.println("  --config <forge.toml>       Forge cluster configuration");
        System.out.println("  --blueprint <coords>        Artifact coordinates (groupId:artifactId:version)");
        System.out.println("                              Cluster resolves JAR via configured Repository chain");
        System.out.println("  --load-config <file.toml>   Load test configuration");
        System.out.println("  --auto-start                Start load generation after config loaded");
        System.out.println("  -h, --help                  Show this help message");
        System.out.println("  -V, --version               Print version");
        System.out.println();
        System.out.println("Environment variables:");
        System.out.println("  FORGE_CONFIG        Path to forge.toml");
        System.out.println("  FORGE_BLUEPRINT     Artifact coordinates (groupId:artifactId:version)");
        System.out.println("  FORGE_LOAD_CONFIG   Path to load config file");
        System.out.println("  FORGE_AUTO_START    Set to \"true\" to auto-start load");
        System.out.println("  FORGE_PORT          Forge API port (default: 8888)");
        System.out.println("  CLUSTER_SIZE        Number of nodes (default: " + StartupConfig.DEFAULT_CLUSTER_SIZE
                          + ", minimum: " + EmberConfig.MINIMUM_NODES
                          + ")");
    }

    /// #2385 - a `--config` file that does not load is refused (ERROR, then `exit` with 1), never replaced by
    /// [EmberConfig#DEFAULT]: that fallback ran Forge on the default ports with every setting of the file dropped,
    /// which turned a refusal (a renamed key, a malformed value) into a silent default. Without `--config`, Forge
    /// runs on the defaults built from its startup flags. The exit is injected so the refusal is verified rather
    /// than asserted; `main` passes `System::exit`, so the `DEFAULT` after a refusal is never used there.
    static EmberConfig loadForgeConfig(StartupConfig startupConfig, IntConsumer exit) {
        return startupConfig.forgeConfig()
                            .map(path -> loadOrRefuse(path, exit))
                            .or(() -> defaultOrRefuse(startupConfig, exit));
    }

    private static EmberConfig loadOrRefuse(Path path, IntConsumer exit) {
        return EmberConfig.load(path)
                          .onFailure(cause -> ForgeAppConfig.refuse("refusing to start: " + path
                                                                   + " could not be loaded: " + cause.message(),
                                                                    exit))
                          .or(EmberConfig.DEFAULT);
    }

    /// #3299 — a startup flag that does not form a valid config (a `CLUSTER_SIZE` below the minimum) is refused, not
    /// replaced by `EmberConfig.DEFAULT`: the default would start a different cluster than the one asked for.
    private static EmberConfig defaultOrRefuse(StartupConfig startupConfig, IntConsumer exit) {
        return EmberConfig.emberConfig(startupConfig.clusterSize(),
                                       EmberConfig.DEFAULT_MANAGEMENT_PORT,
                                       startupConfig.port())
                          .onFailure(cause -> ForgeAppConfig.refuse("refusing to start: " + cause.message(),
                                                                    exit))
                          .or(EmberConfig.DEFAULT);
    }

    private static void printBanner(EmberConfig forgeConfig, StartupConfig startupConfig) {
        log.info("=".repeat(60));
        log.info("    AETHER FORGE");
        log.info("=".repeat(60));
        log.info("  Forge API: http://localhost:{}", forgeConfig.forgePort());
        log.info("  Cluster size: {} nodes", forgeConfig.nodes());
        log.info("  Cluster QUIC ports: {}-{} (UDP, consensus)",
                 forgeConfig.basePort(),
                 forgeConfig.basePort() + forgeConfig.nodes() - 1);
        log.info("  App HTTP port: {} (load target)", forgeConfig.appHttpPort());
        if (forgeConfig.lbEnabled()) {
            log.info("  Load balancer: http://localhost:{}", forgeConfig.lbPort());
        }

        startupConfig.blueprint().onPresent(coords -> log.info("  Blueprint: {}", coords));
        startupConfig.loadConfig().onPresent(p -> log.info("  Load config: {}", p));
        if (startupConfig.autoStart()) {
            log.info("  Auto-start: enabled");
        }

        log.info("=".repeat(60));
    }

    public void start() {
        log.info("Starting Forge server...");
        var configProvider = buildConfigurationProvider();

        initializeComponents(configProvider);
        startCluster();
        startMetricsCollection();
        deployAndStartLoad();
        apiHandler.onPresent(h -> h.addEvent("CLUSTER_STARTED",
                                             "Forge cluster started with " + forgeConfig.nodes() + " nodes"));
        startHttpServer();
        log.info("Forge server running. Press Ctrl+C to stop.");
        joinMainThread();
    }

    private void initializeComponents(Option<ConfigurationProvider> configProvider) {
        var metricsInstance = ForgeMetrics.forgeMetrics();
        var clusterInstance = EmberCluster.emberCluster(forgeConfig.nodes(),
                                                        forgeConfig.basePort(),
                                                        forgeConfig.managementPort(),
                                                        forgeConfig.appHttpPort(),
                                                        "node",
                                                        configProvider,
                                                        forgeConfig.observability(),
                                                        forgeConfig.coreMax());

        applyApiVersioning(clusterInstance);
        applyTimeouts(clusterInstance, System::exit);
        applyAppHttpSecurity(clusterInstance);
        applyForgeDataDir(clusterInstance);
        var entryPointMetrics = EntryPointMetrics.entryPointMetrics();
        Supplier<List<Integer>> portSupplier = forgeConfig.lbEnabled()
                                               ? () -> List.of(forgeConfig.lbPort())
                                               : clusterInstance::getAvailableAppHttpPorts;
        var configurableLoadRunnerInstance = ConfigurableLoadRunner.configurableLoadRunner(portSupplier,
                                                                                           metricsInstance,
                                                                                           entryPointMetrics);
        var apiHandlerInstance = ForgeApiHandler.forgeApiHandler(clusterInstance,
                                                                 metricsInstance,
                                                                 configurableLoadRunnerInstance,
                                                                 operatorApiKey::get);

        metrics = Option.some(metricsInstance);
        cluster = Option.some(clusterInstance);
        configurableLoadRunner = Option.some(configurableLoadRunnerInstance);
        apiHandler = Option.some(apiHandlerInstance);
    }

    /// #198 §7 — make `forge run` honor `[app-http] api_versioning_detection` (+ `api_version_header`)
    /// from the sibling `aether.toml` (the same file [#buildConfigurationProvider] layers in). The
    /// detection mode is a cluster-level [EmberCluster] seam that defaults to PATH; production nodes
    /// already read it via [ConfigLoader], so here we reuse the very same parser for identical
    /// semantics. When no `aether.toml` is present (or it fails to parse) the cluster keeps its PATH
    /// + [AppHttpConfig#DEFAULT_API_VERSION_HEADER] defaults — existing path-mode forge runs are
    /// byte-for-byte unchanged.
    private void applyApiVersioning(EmberCluster clusterInstance) {
        applyApiVersioning(clusterInstance, System::exit);
    }

    /// Package-visible with the exit injected so the call site of the sibling-config refusal is pinnable (#909).
    void applyApiVersioning(EmberCluster clusterInstance, IntConsumer exit) {
        siblingAppConfig(exit).map(AetherConfig::appHttp)
                        .onPresent(appHttp -> clusterInstance.withApiVersioningDetection(appHttp.apiVersioningDetection(),
                                                                                         appHttp.apiVersionHeaderName()));
    }

    /// #4685 — `forge run` honours `[timeouts]` from the sibling `aether.toml`, through the same record a production node gets.
    /// A file that sets no timeout away from its default leaves the harness values (a 1 s topology reconciliation) alone.
    void applyTimeouts(EmberCluster clusterInstance, IntConsumer exit) {
        siblingAppConfig(exit).map(AetherConfig::timeouts)
                        .filter(timeouts -> !timeouts.equals(TimeoutsConfig.timeoutsConfig()))
                        .onPresent(clusterInstance::withTimeouts);
    }

    /// The sibling `aether.toml`, or none when there is no such file. One that exists and does not load is refused (#909): the cause is logged
    /// at ERROR and Forge stops, because falling back to NONE would run an unauthenticated cluster for a user who configured authentication.
    private Option<AetherConfig> siblingAppConfig(IntConsumer exit) {
        return ForgeAppConfig.loadOrRefuse(startupConfig.forgeConfig(), exit);
    }

    /// #573 — make `forge run` honor `[app-http] security_mode` and `[app-http.api-keys.<key>]` from the
    /// sibling `aether.toml`, the same file [#applyApiVersioning] reads and via the same
    /// [ConfigLoader] parser, so Forge and a production node agree on what a credential is.
    ///
    /// Without this an embedded cluster took [EmberCluster]'s hard-coded [SecurityMode#NONE] and empty
    /// key map, so `securityEnabled()` was false, every node installed `denyUnlessPublicValidator`, and
    /// an application declaring `role:admin` or `authenticated` routes had all of them refused with no
    /// credential able to satisfy them and no config or environment path able to reach the node —
    /// Aether's own local simulator could not demonstrate the access-control model applications are
    /// expected to declare.
    ///
    /// When no `aether.toml` is present (or it fails to parse) the mode stays NONE and the cluster is
    /// byte-for-byte unchanged. The same holds when the file declares no keys: `ConfigLoader` defaults
    /// `security_mode` to API_KEY per #290 whether or not an `[app-http]` section exists, so applying
    /// it unconditionally would flip EVERY existing Forge run from `denyUnlessPublicValidator` to
    /// `apiKeyValidator({})` — both refuse gated routes, but the failure changes from
    /// NO_VALIDATOR_CONFIGURED to MISSING_API_KEY and the startup warning disappears. Gating on a
    /// non-empty key map keeps the no-credential path exactly as it was and changes behaviour only for
    /// a run that actually supplies a credential. `security_mode = "jwt"` is the other way to supply one (#2983): the
    /// mode and its JWT config (HS256 secret or JWKS URL, schemes, issuer) go to every node with no key declared,
    /// as on a production node. JWT mode does not give Forge's own calls a credential; set `[management] security_mode`
    /// (`none`) or declare a key for the management plane.
    ///
    /// `ConfigLoader` resolves keys from `AETHER_API_KEYS` before any TOML, so a credential need never
    /// be written into committed config.
    private void applyAppHttpSecurity(EmberCluster clusterInstance) {
        applyAppHttpSecurity(clusterInstance, System::exit);
    }

    /// Package-visible with the exit injected (see [#applyApiVersioning]).
    void applyAppHttpSecurity(EmberCluster clusterInstance, IntConsumer exit) {
        var appHttp = siblingAppConfig(exit).map(AetherConfig::appHttp);

        appHttp.filter(ForgeServer::declaresCredentials)
               .onPresent(config -> {
                              clusterInstance.withAppHttpSecurity(config.securityMode(),
                                                                  config.apiKeys(),
                                                                  config.jwtConfig());
                              operatorApiKey.set(adminCapableKey(config));
                          });
        applyManagementSecurityMode(clusterInstance, appHttp, exit);
    }

    /// #2983 — what makes a sibling `[app-http]` a request for security: a declared API key, or `security_mode = "jwt"`. The
    /// JWT mode is never a loader default, so naming it is the credential declaration; the api-key default is, hence the key test.
    private static boolean declaresCredentials(AppHttpConfig config) {
        return ! config.apiKeys()
                       .isEmpty() || config.securityMode() == SecurityMode.JWT;
    }

    /// #962 — `forge run` honours `[management] security_mode` from the sibling `aether.toml`, independently of the
    /// key gate above: the management plane's own mode is not a credential. Absent, the embedded nodes inherit the
    /// app-HTTP mode as before. The app-HTTP mode itself stays NONE for a run that declares no keys (see above), so
    /// an explicit `api-key` management mode with no key declared would leave Forge's own control calls refused
    /// (401) by the fail-closed plane: that is a refusal to start, never a cluster Forge cannot drive.
    @Contract
    private void applyManagementSecurityMode(EmberCluster clusterInstance,
                                             Option<AppHttpConfig> appHttp,
                                             IntConsumer exit) {
        appHttp.onPresent(config -> config.managementSecurityMode()
                                          .onPresent(mode -> applyManagementMode(clusterInstance, config, mode, exit)));
    }

    @Contract
    private void applyManagementMode(EmberCluster clusterInstance,
                                     AppHttpConfig config,
                                     SecurityMode mode,
                                     IntConsumer exit) {
        if (mode != SecurityMode.NONE && config.apiKeys().isEmpty()) {
            ForgeAppConfig.refuse(ForgeAppConfig.keylessManagementRefusal(siblingConfigName()), exit);

            return;
        }

        clusterInstance.withManagementSecurityMode(Option.some(mode));
    }

    private String siblingConfigName() {
        return startupConfig.forgeConfig()
                            .map(path -> path.resolveSibling("aether.toml")
                                             .toString())
                            .or("aether.toml");
    }

    /// Pick the credential Forge itself will present. An ADMIN-roled key is preferred because the
    /// control-plane routes Forge calls require it; falling back to any configured key keeps the
    /// failure informative — a VIEWER-only configuration then fails authorization with a role error
    /// rather than a missing-header error, which names the actual problem.
    private static Option<String> adminCapableKey(AppHttpConfig appHttp) {
        return appHttp.apiKeys()
                      .entrySet()
                      .stream()
                      .filter(entry -> "ADMIN".equalsIgnoreCase(entry.getValue().authorizationRole()))
                      .map(Map.Entry::getKey)
                      .findFirst()
                      .map(Option::some)
                      .orElseGet(() -> appHttp.apiKeys()
                                              .keySet()
                                              .stream()
                                              .findFirst()
                                              .map(Option::some)
                                              .orElseGet(Option::none));
    }

    /// #515 — a local-dev Forge simulator must not inherit the production `/data/aether` storage
    /// default (read-only on a laptop → a per-node "Stream WAL disabled" WARN wall + non-crash-durable
    /// streaming). Point every embedded node at a writable, restart-stable base dir, which turns the
    /// artifact disk tier and the per-partition stream WAL writable so Forge streaming is crash-durable
    /// by default. Production nodes never take this path — they keep the `/data/aether` default from
    /// `StorageConfig` / `ConfigLoader`. The single loud line (info on success, error on failure)
    /// replaces the silent per-node WARN wall for the operator.
    ///
    /// #718 — the dir is no longer machine-wide. [ForgeDataDir] scopes it to the project owning the
    /// `--config` file, and `claim` records this project as its owner so a later run can tell whether
    /// state it finds is its own. [ForgeServer#main] has already refused the run if it could not.
    private void applyForgeDataDir(EmberCluster clusterInstance) {
        var location = ForgeDataDir.location(startupConfig.forgeConfig());
        var baseDir = location.dataDir();

        ForgeDataDir.claim(location)
                    .onSuccess(_ -> log.info("Forge data dir: {} (stream WAL crash-durable)",
                                             baseDir))
                    .onFailure(cause -> log.error("Forge data dir {} not writable: {} — streaming will run "
                                                 + "non-crash-durable (in-memory tail only)",
                                                  baseDir,
                                                  cause.message()));
        clusterInstance.withDataBaseDir(baseDir);
    }

    private void startCluster() {
        log.info("Starting {} node cluster (start budget {}s)...",
                 forgeConfig.nodes(),
                 forgeConfig.startTimeoutSeconds());
        cluster.onPresent(this::awaitClusterStart);
        TimeSpan.timeSpan(2).seconds().sleep();
    }

    private void awaitClusterStart(EmberCluster emberCluster) {
        emberCluster.start()
                    .await(TimeSpan.timeSpan(forgeConfig.startTimeoutSeconds()).seconds())
                    .onFailure(cause -> failClusterStart(emberCluster, cause));
    }

    private void failClusterStart(EmberCluster emberCluster, Cause cause) {
        throw new IllegalStateException(clusterStartFailureMessage(forgeConfig,
                                                                   emberCluster.status(),
                                                                   nodeFailuresOf(emberCluster),
                                                                   cause.message()));
    }

    private static Map<String, String> nodeFailuresOf(EmberCluster emberCluster) {
        return emberCluster.lastStartFailure()
                           .map(StartFailure::nodeFailures)
                           .or(Map.of());
    }

    /// The message this failure carries (#718 shape 4).
    ///
    /// It used to be `"Failed to start cluster: " + cause.message()`, which on the timeout path
    /// surfaces as `Promise is not resolved within specified timeout` — a sentence naming no phase,
    /// no peer and no port, and IDENTICAL whether nothing formed at all or four of five nodes were
    /// consensus-active. The reader of a formation stall learned only that something did not finish.
    ///
    /// Every value below is read from the cluster at the deadline; none is inferred. `state` comes
    /// from [EmberCluster#observedState], which is deliberately named for what it measures — a
    /// diagnostic that fabricates a field is worse than one that omits it (#727). The message states
    /// the one thing Forge DID verify (the QUIC range was free at startup, via the #1008 preflight)
    /// and then lists the candidates it did not probe, without ranking them.
    static String clusterStartFailureMessage(EmberConfig config,
                                             ClusterStatus status,
                                             Map<String, String> nodeFailures,
                                             String detail) {
        return "Cluster did not finish forming within the " + config.startTimeoutSeconds()
             + "s start budget (cluster.start_timeout_seconds): " + detail
             + " — exiting rather than leaving a cluster that never formed looking healthy. "
             + "Reached at the deadline: " + activeCount(status)
             + " of " + config.nodes()
             + " node(s) consensus-active, leader=" + status.leaderId()
             + ". " + describeNodes(status) + describeNodeFailures(nodeFailures)
             + "'consensus-active' is AetherNode.isReady(), NOT a general health verdict. "
             + "Forge's startup preflight verified UDP " + config.basePort()
             + "-" + (config.basePort() + config.nodes() - 1)
             + " was free immediately before this start, so a QUIC port collision at that moment is "
             + "ruled out. Forge did NOT check, and any of these is consistent with what is reported "
             + "above: stale per-node state in this run's forge-data dir, whose path is logged at "
             + "startup (a retry/backpressure storm "
             + "during formation can consume this whole budget); host load; or a genuine consensus "
             + "fault. If formation on this host is merely slow, raise cluster.start_timeout_seconds.";
    }

    private static long activeCount(ClusterStatus status) {
        return status.nodes()
                     .stream()
                     .filter(node -> EmberCluster.STATE_ACTIVE.equals(node.state()))
                     .count();
    }

    private static String describeNodes(ClusterStatus status) {
        return status.nodes()
                     .isEmpty()
               ? "No node reached the point of being registered. "
               : "Per node: " + status.nodes()
                                      .stream()
                                      .map(ForgeServer::describeNode)
                                      .collect(Collectors.joining(", "))
                + ". ";
    }

    private static String describeNode(NodeStatus node) {
        return node.id() + "=" + node.state() + "(quic " + node.port() + ")";
    }

    private static String describeNodeFailures(Map<String, String> nodeFailures) {
        return nodeFailures.isEmpty()
               ? "No node reported a start failure, so the budget expired with the start still in "
                + "progress rather than with a node erroring out. "
               : "Node start failures: " + nodeFailures.entrySet()
                                                       .stream()
                                                       .map(entry -> entry.getKey() + ": " + entry.getValue())
                                                       .collect(Collectors.joining("; "))
                + ". ";
    }

    private void startMetricsCollection() {
        var scheduler = Executors.newSingleThreadScheduledExecutor();

        metrics.onPresent(m -> scheduler.scheduleAtFixedRate(m::snapshot, 500, 500, TimeUnit.MILLISECONDS));
        scheduler.scheduleAtFixedRate(this::pollNodeEvents, 2, 2, TimeUnit.SECONDS);
        metricsScheduler = Option.some(scheduler);
    }

    /// Package-visible so a test can drive consecutive polls against a stub node (#3733).
    @Contract
    void pollNodeEvents() {
        try {
            var port = cluster.flatMap(EmberCluster::getLeaderManagementPort).or(forgeConfig.managementPort());

            nodeEventPoll.fetch(port,
                                newestEventAt.map(Instant::toString).or(""))
                         .onSuccess(this::parseAndMergeEvents)
                         .onFailure(this::warnEventPollFailed);
        } catch (Exception e) {
            warnEventPollFailed(Causes.fromThrowable(e));
        }
    }

    /// A failed poll is no longer swallowed at TRACE: an empty timeline must be explainable. Rate-limited to one WARN
    /// per minute, because the poll runs every 2 s.
    private void warnEventPollFailed(Cause cause) {
        var now = System.currentTimeMillis();
        var last = lastEventPollWarnMs.get();

        if (now - last >= EVENT_POLL_WARN_INTERVAL_MS && lastEventPollWarnMs.compareAndSet(last, now)) {
            log.warn("Forge event poll of the cluster failed (the Forge event timeline served at /api/events will be empty): {}",
                     cause.message());
        }
    }

    private void parseAndMergeEvents(String json) {
        var text = Option.option(json).or("");

        if (text.length() < 3 || !text.startsWith("[")) {
            return;
        }

        var content = text.substring(1, text.length() - 1).trim();

        if (content.isEmpty()) {
            return;
        }

        var events = splitJsonObjects(content);

        for (var eventJson : events) {
            mergeEvent(eventJson);
        }
    }

    private void mergeEvent(String eventJson) {
        eventTime(eventJson).onPresent(at -> extractJsonString(eventJson, "type").onPresent(type -> addNodeEvent(at,
                                                                                                                 type,
                                                                                                                 eventJson)));
    }

    /// Forge keeps no record of the events it has shown: the node answers strictly after [#newestEventAt], so a redelivered
    /// copy, which carries the same `at`, is not returned again and adds no second timeline row. It does not overlap its
    /// polls, so two kinds of event never reach the timeline: one that lands in the log later than a newer one already
    /// read, and one that shares the newest millisecond and arrives after the poll.
    @Contract
    private void addNodeEvent(Instant at, String type, String eventJson) {
        var severity = extractJsonString(eventJson, "severity").or("INFO");
        var summary = extractJsonString(eventJson, "summary").or("");

        apiHandler.onPresent(h -> h.addNodeEvent(at.toString(), type, severity, summary));
        newestEventAt = Option.some(newestEventAt.filter(newest -> newest.isAfter(at)).or(at));
    }

    /// A node event carries its time in `at` only. `details` is a map of strings, where a quote is escaped, so nothing in
    /// it can match; an injected alert's or trace's `details.timestamp` is not the event's time.
    private static Option<Instant> eventTime(String eventJson) {
        return Option.option(EVENT_TIME.matcher(eventJson))
                     .filter(Matcher::find)
                     .flatMap(found -> Number.parseLong(found.group(1)).option())
                     .map(HlcTimestamp::physicalMillis)
                     .map(Instant::ofEpochMilli);
    }

    /// Braces are counted outside string literals only: an alert message is free text, and one unbalanced brace in it
    /// would otherwise swallow the rest of the batch and hold the poll at the same `since` for good (#3733).
    private static List<String> splitJsonObjects(String content) {
        var structure = JSON_STRING.matcher(content).replaceAll(found -> "_".repeat(found.end() - found.start()));
        var objects = new ArrayList<String>();
        var depth = 0;
        var start = -1;

        for (int i = 0; i < content.length(); i++) {
            var ch = structure.charAt(i);

            if (ch == '{') {
                if (depth == 0) {
                    start = i;
                }

                depth++;
            } else if (ch == '}') {
                depth--;
                if (depth == 0 && start >= 0) {
                    objects.add(content.substring(start, i + 1));
                    start = -1;
                }
            }
        }

        return objects;
    }

    /// The value is matched as a whole JSON string literal and decoded by the codec, so an escaped quote does not end it
    /// and the timeline shows the text the node holds.
    private static Option<String> extractJsonString(String json, String key) {
        var field = Pattern.compile("\"" + key + "\":(" + JSON_STRING.pattern() + ")").matcher(json);

        return Option.option(field)
                     .filter(Matcher::find)
                     .flatMap(found -> JSON_MAPPER.readString(found.group(1),
                                                              String.class)
                                                  .option());
    }

    private void deployAndStartLoad() {
        startupConfig.blueprint().onPresent(this::deployBlueprintFromArtifact);
        startupConfig.loadConfig().onPresent(this::loadLoadConfig);
        if (startupConfig.autoStart() && startupConfig.loadConfig().isPresent()) {
            log.info("Auto-starting load generation...");
            configurableLoadRunner.onPresent(ConfigurableLoadRunner::start);
            apiHandler.onPresent(h -> h.addEvent("LOAD_STARTED", "Load generation auto-started"));
        }
    }

    private static void joinMainThread() {
        try {
            Thread.currentThread().join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    void deployBlueprintFromArtifact(String artifactCoords) {
        log.info("Deploying blueprint artifact: {}...", artifactCoords);
        var leaderPort = cluster.flatMap(EmberCluster::getLeaderManagementPort).or(forgeConfig.managementPort());
        var body = "{\"artifact\":\"" + artifactCoords + "\"}";
        var builder = HttpRequest.newBuilder()
                                 .uri(URI.create("http://localhost:" + leaderPort + "/api/v1/blueprints/deploy"))
                                 .header("Content-Type", "application/json");

        operatorApiKey.get().onPresent(key -> builder.header("X-API-Key", key));
        var request = builder.POST(HttpRequest.BodyPublishers.ofString(body)).build();

        log.info("Deploying blueprint by coordinates: POST /api/v1/blueprints/deploy — {}", artifactCoords);
        awaitStartupDeploy(http, forgeConfig, request).onSuccess(result -> handleDeployResponse(result, artifactCoords))
                          .onFailure(cause -> failStartupDeploy(artifactCoords,
                                                                startupDeployTimeoutDetail(forgeConfig,
                                                                                           cause.message())));
    }

    /// The one place the startup deploy is awaited, so a test can drive the real wait against a slow
    /// transport and observe which budget it honours (#1218).
    static Result<HttpResult<String>> awaitStartupDeploy(HttpOperations http, EmberConfig config, HttpRequest request) {
        return http.sendString(request)
                   .await(startupDeployTimeout(config));
    }

    /// #1218 — the startup deploy shares the cluster-start budget. It used to carry its own hardcoded
    /// 10 s, which `startTimeoutSeconds` did not cover: an operator on a slow host who raised the
    /// documented knob changed the formation wait and left the step that actually timed out alone.
    static TimeSpan startupDeployTimeout(EmberConfig config) {
        return TimeSpan.timeSpan(config.startTimeoutSeconds()).seconds();
    }

    /// Names the budget and its setting, so a timeout is not mistaken for a rejected deploy.
    static String startupDeployTimeoutDetail(EmberConfig config, String detail) {
        return detail + " (deploy budget " + config.startTimeoutSeconds() + "s, set by cluster.start_timeout_seconds)";
    }

    private void handleDeployResponse(HttpResult<String> result, String artifactCoords) {
        if (result.isSuccess()) {
            log.info("Blueprint deployed from artifact: {}", artifactCoords);
            apiHandler.onPresent(h -> h.addEvent("BLUEPRINT_DEPLOYED",
                                                 "Blueprint deployed from artifact " + artifactCoords));
            TimeSpan.timeSpan(1).seconds().sleep();
        } else {
            failStartupDeploy(artifactCoords,
                              "HTTP " + result.statusCode() + ": " + result.body());
        }
    }

    /// A `--blueprint` was supplied, so the whole point of this Forge run is to serve that slice. If
    /// the startup deploy fails we must NOT keep running an empty cluster that looks healthy (banner up,
    /// but every request 404s) — that stranded a cold user in the #513 getting-started
    /// dry-run. Fail loud: the thrown exception propagates out of [#start] to [#main], which logs it
    /// and exits non-zero. Runs without `--blueprint` never reach this path and are unchanged.
    private void failStartupDeploy(String artifactCoords, String detail) {
        log.error("Startup blueprint deploy failed for '{}': {}", artifactCoords, detail);

        throw new IllegalStateException(startupDeployFailureMessage(artifactCoords, detail));
    }

    /// The message this failure carries (#952).
    ///
    /// It used to end by telling the reader to check that the artifacts were installed
    /// (`mvn install`). Forge never checks that. On the clean-room run that found the bug every
    /// Maven artifact was present and correct, and the real cause was a database container that had
    /// been dead for ten seconds — so the error pointed AWAY from the defect and the next reader
    /// spent the effort proving a healthy component healthy.
    ///
    /// Naming one unverified cause is worse than naming none, because it reads as a diagnosis. This
    /// states only what the deploy actually observed, says outright that the cause was not
    /// determined, and lists the candidates without ranking them.
    static String startupDeployFailureMessage(String artifactCoords, String detail) {
        return "Startup blueprint deploy failed for '" + artifactCoords
             + "': " + detail
             + " — exiting so the cluster does not run empty while appearing healthy. "
             + "Forge checked exactly one thing: it POSTed these coordinates to "
             + "/api/v1/blueprints/deploy and recorded the response quoted above. It did NOT "
             + "establish why that failed. Any of these is consistent with what was observed: the "
             + "coordinates (groupId:artifactId:version:blueprint) are wrong; the artifact is not in "
             + "the resolvable repository; or a resource the slice needs at startup — a database, "
             + "for instance — is unavailable. Forge probes none of them.";
    }

    private void loadLoadConfig(Path loadConfigPath) {
        log.info("Loading load configuration from {}...", loadConfigPath);
        LoadConfigLoader.load(loadConfigPath)
                        .onSuccess(config -> {
                                       configurableLoadRunner.onPresent(r -> r.applyConfig(config));
                                       log.info("Load configuration loaded: {} targets",
                                                config.targets().size());
                                       apiHandler.onPresent(h -> h.addEvent("LOAD_CONFIG_LOADED",
                                                                            "Loaded " + config.targets()
                                                                                              .size()
                                                                           + " targets from " + loadConfigPath.getFileName()));
                                   })
                        .onFailure(cause -> log.error("Failed to load configuration: {}",
                                                      cause.message()));
    }

    public void stop() {
        log.info("Stopping Forge server...");
        metricsScheduler.onPresent(ScheduledExecutorService::shutdownNow);
        httpServer.onPresent(server -> server.stop()
                                             .await(TimeSpan.timeSpan(10).seconds())
                                             .onFailure(cause -> log.warn("Error stopping HTTP server: {}",
                                                                          cause.message())));
        cluster.onPresent(c -> c.stop()
                                .await(TimeSpan.timeSpan(30).seconds())
                                .onFailure(cause -> log.warn("Error stopping cluster: {}",
                                                             cause.message())));
        log.info("Forge server stopped.");
    }

    private Option<ConfigurationProvider> buildConfigurationProvider() {
        var builder = ConfigurationProvider.builder();

        startupConfig.forgeConfig()
                     .map(path -> path.resolveSibling("aether.toml"))
                     .filter(path -> path.toFile()
                                         .exists())
                     .onPresent(builder::withTomlFile);
        startupConfig.forgeConfig().onPresent(builder::withTomlFile);
        builder.withSystemProperties("aether.").withEnvironment("AETHER_");

        return Option.some(builder.build());
    }

    private void startHttpServer() {
        apiHandler.map(ForgeRequestHandler::forgeRequestHandler).onPresent(this::launchHttpServer);
    }

    private void launchHttpServer(ForgeRequestHandler requestHandler) {
        var config = HttpServerConfig.httpServerConfig("forge",
                                                       forgeConfig.forgePort())
                                     .withMaxContentLength(MAX_CONTENT_LENGTH)
                                     .withChunkedWrite();

        HttpServer.httpServer(config, requestHandler::handle)
                  .await(TimeSpan.timeSpan(10).seconds())
                  .onSuccess(server -> {
                                 httpServer = Option.some(server);
                                 log.info("HTTP server started on port {}",
                                          server.port());
                             })
                  .onFailure(cause -> {
                                 throw new IllegalStateException("Failed to start HTTP server: " + cause.message());
                             });
    }
}
