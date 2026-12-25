// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.config;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.regex.Pattern;

import org.pragmatica.consensus.net.ReadmitGrace;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.io.FileOps;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.Causes;

import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.pragmatica.lang.Result.success;


public final class ConfigValidator {
    /// STRUCTURAL floor — below three no majority quorum exists. Deliberately NOT the supported
    /// minimum of 5 from the 2026-09-12 ruling. The policy minimum is enforced where configs are
    /// CREATED — `CoreWorkerSplit`, reached from `aether cluster init` and `scaffold`.
    ///
    /// WHAT A FAILURE HERE ACTUALLY DOES (#1019 round-1 review S1, corrected by #2052): `ConfigLoader.load` calls [#validate] and `Main`
    /// loads a GIVEN `--config=` file through it, so this runs on every such node boot, and a validation failure REFUSES the boot:
    /// `Main#resolveConfig` fails and `Main#refuseConfig` exits 65 with a FATAL line on stderr naming the file and the cause. (Before
    /// #2052 the failure was logged and discarded and the node booted on defaults without the file's TLS, port and secret settings.)
    ///
    /// That makes raising this floor as consequential as raising [ClusterSizeGate]'s: a 3-node cluster whose config stopped validating
    /// could no longer restart. With NO config file given nothing here runs, and [ClusterSizeGate] is the only floor on that boot.
    private static final int MINIMUM_CLUSTER_SIZE = 3;
    private static final TimeSpan OFFLINE_BUFFER_CAP_FLOOR = timeSpan(5).seconds();
    /// Upper bound on the CONSENSUS tier, not on the fleet. `[cluster] nodes` is the quorum basis
    /// (`TopologyConfig#clusterSize`) and every consensus round is broadcast across it. Fleet size is
    /// bounded separately by `ClusterConfig#maxNodes`, which #298 deliberately leaves UNBOUNDED, so
    /// capacity beyond this limit is added as workers rather than refused. Raised 7 -> 9 by #1019.
    ///
    /// This replaces a `VALID_NODE_COUNTS = Set.of(3, 5, 7)` constant that was DEAD — it had exactly
    /// one occurrence in the tree, its own declaration, while the live rule was the literal chain in
    /// [#nodeCountErrors]. Updating it would have changed no behaviour AND left a plausible-looking
    /// constant for the next reader to believe, which is worse than deleting it.
    ///
    /// The figure is [ConsensusTierBounds#MAXIMUM_CORE_NODES] rather than a local literal so that this
    /// bound, `ClusterBootstrapConfigValidator`'s and `ClusterTopologyManager#setDesiredCount`'s cannot
    /// drift apart — the exact failure the dead constant above demonstrates. Note this is a bound that
    /// was already here and is RAISED (it refused above 7 before); the ruling adds no NEW boot-path
    /// enforcement, and per the note on [#MINIMUM_CLUSTER_SIZE] a failure here does not refuse a boot.
    private static final int MAXIMUM_CLUSTER_SIZE = ConsensusTierBounds.MAXIMUM_CORE_NODES;
    private static final Pattern HEAP_PATTERN = Pattern.compile("^\\d+[mMgG]$");
    private static final Set<String> VALID_GC = Set.of("zgc", "g1");
    /// #250 review: floor below which a storage-maintenance pass (walks every lifecycle in every
    /// local tier) is more likely to be re-scheduled on top of itself than to finish and idle. Chosen
    /// two orders of magnitude below the 5-minute production default, not derived from a measured
    /// worst-case pass duration.
    private static final TimeSpan MIN_STORAGE_MAINTENANCE_INTERVAL = timeSpan(1).seconds();
    /// `[streaming] seal_merge_bytes` upper bound (know 73fd8d9759: below 2 GiB). [guess: 256 MiB, 64 times the default]
    private static final long MAX_SEAL_MERGE_BYTES = 256L * 1024 * 1024;
    /// `[streaming] seal_run_age` upper bound, far below the overflow of the age timer's deadline. [guess: one day]
    private static final TimeSpan MAX_SEAL_RUN_AGE = timeSpan(1).days();

    private ConfigValidator() {}

    public static Result<AetherConfig> validate(AetherConfig config) {
        return validate(config, FileOps::exists);
    }

    /// Validation with the host filesystem supplied: the node passes the real one; cluster bootstrap's pre-flight passes
    /// a probe that finds every file, because the certificate, key and CA paths name files on the NODE, not on the
    /// operator's machine (#1455).
    public static Result<AetherConfig> validate(AetherConfig config, Predicate<Path> fileExists) {
        var security = securityMisconfiguration(config.appHttp());

        if (security.isPresent()) {
            return security.unwrap()
                           .result();
        }

        var errors = new ArrayList<String>();

        clusterErrors(config.cluster(), errors);
        nodeErrors(config.node(), errors);
        zeroTimeoutErrors(config.timeouts(), errors);
        activationChainErrors(config.timeouts().deployment(),
                              errors);
        pingIntervalErrors(config.timeouts().cluster(),
                           errors);
        absenceWindowErrors(config.timeouts().cluster(),
                            errors);
        readmissionErrors(config.timeouts().cluster(),
                          errors);
        offlineBufferCapErrors(config.timeouts().cluster(),
                               errors);
        storageMaintenanceErrors(config.timeouts().storageMaintenance(),
                                 errors);
        applyDeadlineErrors(config.timeouts().deployment(),
                            errors);
        streamingErrors(config.streaming(), errors);
        promotionEscapeErrors(config.streaming(),
                              config.timeouts().swim().suspectTimeout(),
                              errors);
        ownerLeaseErrors(config.streaming(),
                         config.timeouts().swim().suspectTimeout(),
                         errors);
        archiveRetentionErrors(config.slice(), errors);
        uploadErrors(config.appHttp().upload(),
                     errors);
        if (config.tlsEnabled()) {
            config.tls().onPresent(tls -> tlsErrors(tls, fileExists, errors));
        }

        return toResult(config, errors);
    }

    /// #909 — `security_mode = "jwt"` on a server that will serve, with nothing to verify a token against.
    /// The factory and `ConfigLoader` accept it (`jwtConfig` exists only when `jwks_url` is present), and
    /// the request-time deny floor from #888 only turns every non-public route into a `401`. A declared
    /// contradiction is refused here, as a typed [ConfigError.SecurityMisconfigured] that names the missing
    /// setting. A given `--config=` that fails validation refuses the boot (exit 65, #2052), so this is
    /// what stops the node. A disabled server refuses nothing, so it is not refused.
    private static Option<ConfigError> securityMisconfiguration(AppHttpConfig appHttp) {
        if (!appHttp.enabled() || appHttp.securityMode() != SecurityMode.JWT) {
            return Option.empty();
        }

        return appHttp.jwtConfig()
                      .fold(() -> Option.some(ConfigError.securityMisconfigured(JWT_WITHOUT_JWKS_REASON)),
                            ConfigValidator::unusableJwtKeySource);
    }

    /// #2880: HS256 mode has no JWKS to check; its secret was checked when the config was built (length) and by the
    /// node start-up (presence), because pre-flight cannot see the environment that supplies it.
    private static Option<ConfigError> unusableJwtKeySource(JwtConfig jwt) {
        return jwt.keyMode() == JwtKeyMode.HS256
               ? Option.empty()
               : unusableJwksUrl(jwt.jwksUrl());
    }

    private static Option<ConfigError> unusableJwksUrl(String jwksUrl) {
        return JwksUrl.jwksUrl(jwksUrl).fold(cause -> Option.some(ConfigError.securityMisconfigured("[app-http] security_mode = \"jwt\" but " + cause.clientMessage()
                                                                                                   + ". " + JWKS_URL_RULE)),
                                             _ -> Option.empty());
    }

    static final String JWKS_URL_RULE = "jwks_url must be an absolute https URL (http only to a loopback host).";

    static final String JWT_WITHOUT_JWKS_REASON = "[app-http] security_mode = \"jwt\" but [app-http] jwks_url is missing:"
                                                + " there is nothing to verify tokens against. jwks_url is required"
                                                + " (issuer/audience optional): set [app-http] jwks_url, or change security_mode.";

    /// #590 — the two absence windows are the two halves of one mechanism and their ORDER is a
    /// correctness property, not a preference. A community must stop serving before the core hands its
    /// slices to other nodes; inverted (or equal) windows put both live on the same slices at once.
    ///
    /// Reported rather than clamped: substituting a working pair would hide that the operator asked
    /// for something whose failure mode is two live writers. Reported here rather than thrown from a
    /// factory so it joins every other config problem in one collected report.
    /// #1996: the cap bounds how long ANY frame may wait in an offline buffer, including a request whose caller waits
    /// longer. A cap below the shortest caller wait the cluster ships with (the 5s replication ack) silently shortens
    /// that wait to the cap, and a zero or negative one expires every buffered frame. The 5s floor is a guess matching
    /// that wait, not a measured value.
    private static void offlineBufferCapErrors(TimeoutsConfig.ClusterTimeouts cluster, List<String> errors) {
        if (cluster.offlineBufferCap().nanos() < OFFLINE_BUFFER_CAP_FLOOR.nanos()) {
            errors.add("timeouts.cluster.offline_buffer_cap (%s) must be at least %s: a smaller cap cuts the wait of every buffered request".formatted(cluster.offlineBufferCap(),
                                                                                                                                                       OFFLINE_BUFFER_CAP_FLOOR));
        }
    }

    /// #4685: a zero duration makes the runtime expire, poll or fence at once, so every `[timeouts]` duration must be at least one
    /// millisecond (a shorter one reads as zero). Checked elsewhere: `offline_buffer_cap`, `apply_deadline` and `storage_maintenance.interval`
    /// by their own rules below. Zero stays legal for `deployment.apply_schema_pause_max` (no pause) and the retry counts are not durations.
    private static void zeroTimeoutErrors(TimeoutsConfig timeouts, List<String> errors) {
        zeroRequestTimeoutErrors(timeouts.invocation(), timeouts.forwarding(), errors);
        zeroDeploymentTimeoutErrors(timeouts.deployment(), errors);
        zeroClusterTimeoutErrors(timeouts.cluster(), timeouts.election(), timeouts.swim(), errors);
        zeroBackgroundTimeoutErrors(timeouts.observability(), timeouts.dht(), timeouts.scaling(), errors);
    }

    private static void zeroRequestTimeoutErrors(TimeoutsConfig.InvocationTimeouts invocation,
                                                 TimeoutsConfig.ForwardingTimeouts forwarding,
                                                 List<String> errors) {
        positiveTimeSpanError(invocation.timeout(), "timeouts.invocation.timeout", errors);
        positiveTimeSpanError(invocation.invokerTimeout(), "timeouts.invocation.invoker_timeout", errors);
        positiveTimeSpanError(forwarding.retryDelay(), "timeouts.forwarding.retry_delay", errors);
        positiveTimeSpanError(forwarding.appTimeout(), "timeouts.forwarding.app_timeout", errors);
        positiveTimeSpanError(forwarding.managementTimeout(), "timeouts.forwarding.management_timeout", errors);
        positiveTimeSpanError(forwarding.requestBudget(), "timeouts.forwarding.request_budget", errors);
        positiveTimeSpanError(forwarding.managementRequestBudget(),
                              "timeouts.forwarding.management_request_budget",
                              errors);
    }

    private static void zeroDeploymentTimeoutErrors(TimeoutsConfig.DeploymentTimeouts deployment, List<String> errors) {
        positiveTimeSpanError(deployment.loading(), "timeouts.deployment.loading", errors);
        positiveTimeSpanError(deployment.activating(), "timeouts.deployment.activating", errors);
        positiveTimeSpanError(deployment.deactivating(), "timeouts.deployment.deactivating", errors);
        positiveTimeSpanError(deployment.unloading(), "timeouts.deployment.unloading", errors);
        positiveTimeSpanError(deployment.activationChain(), "timeouts.deployment.activation_chain", errors);
        positiveTimeSpanError(deployment.transitionRetryDelay(), "timeouts.deployment.transition_retry_delay", errors);
        positiveTimeSpanError(deployment.reconciliationInterval(), "timeouts.deployment.reconciliation_interval", errors);
    }

    /// #4685: the chain bound runs over the activation step, so a chain shorter than `activating` cuts the step before its own timeout
    /// is reached. Compares the effective values, so a default on either side counts. Equal values pass.
    private static void activationChainErrors(TimeoutsConfig.DeploymentTimeouts deployment, List<String> errors) {
        if (deployment.activationChain().nanos() < deployment.activating().nanos()) {
            errors.add(("timeouts.deployment.activation_chain (%dms) must be at least timeouts.deployment.activating (%dms): "
                       + "the chain bound would end an activation before its own timeout").formatted(deployment.activationChain()
                                                                                                               .millis(),
                                                                                                     deployment.activating()
                                                                                                               .millis()));
        }
    }

    private static void zeroClusterTimeoutErrors(TimeoutsConfig.ClusterTimeouts cluster,
                                                 TimeoutsConfig.ElectionTimeouts election,
                                                 TimeoutsConfig.SwimTimeouts swim,
                                                 List<String> errors) {
        positiveTimeSpanError(cluster.hello(), "timeouts.cluster.hello", errors);
        positiveTimeSpanError(cluster.reconciliationInterval(), "timeouts.cluster.reconciliation_interval", errors);
        positiveTimeSpanError(cluster.pingInterval(), "timeouts.cluster.ping_interval", errors);
        positiveTimeSpanError(cluster.coreAbsence(), "timeouts.cluster.core_absence", errors);
        positiveTimeSpanError(cluster.communityAbsence(), "timeouts.cluster.community_absence", errors);
        positiveTimeSpanError(election.baseDelay(), "timeouts.election.base_delay", errors);
        positiveTimeSpanError(election.perRankDelay(), "timeouts.election.per_rank_delay", errors);
        positiveTimeSpanError(election.retryDelay(), "timeouts.election.retry_delay", errors);
        positiveTimeSpanError(swim.period(), "timeouts.swim.period", errors);
        positiveTimeSpanError(swim.probeTimeout(), "timeouts.swim.probe_timeout", errors);
        positiveTimeSpanError(swim.suspectTimeout(), "timeouts.swim.suspect_timeout", errors);
    }

    private static void zeroBackgroundTimeoutErrors(TimeoutsConfig.ObservabilityTimeouts observability,
                                                    TimeoutsConfig.DhtTimeouts dht,
                                                    TimeoutsConfig.ScalingTimeouts scaling,
                                                    List<String> errors) {
        positiveTimeSpanError(observability.metricsSlidingWindow(),
                              "timeouts.observability.metrics_sliding_window",
                              errors);
        positiveTimeSpanError(observability.eventLoopProbe(), "timeouts.observability.event_loop_probe", errors);
        positiveTimeSpanError(observability.invocationCleanup(), "timeouts.observability.invocation_cleanup", errors);
        positiveTimeSpanError(dht.operation(), "timeouts.dht.operation", errors);
        positiveTimeSpanError(dht.antiEntropyInterval(), "timeouts.dht.anti_entropy_interval", errors);
        positiveTimeSpanError(scaling.autoHealStartupCooldown(), "timeouts.scaling.auto_heal_startup_cooldown", errors);
        positiveTimeSpanError(scaling.autoHealProvisioningTimeout(),
                              "timeouts.scaling.auto_heal_provisioning_timeout",
                              errors);
        positiveTimeSpanError(scaling.autoHealSwimHintsTtl(), "timeouts.scaling.auto_heal_swim_hints_ttl", errors);
    }

    /// #4685: both absence windows count the silence between two pings of the leader, so a window no longer than the ping interval runs out
    /// in a healthy cluster: every node fences itself, or the core reads every node as absent. Strictly less: equal timers race.
    private static void pingIntervalErrors(TimeoutsConfig.ClusterTimeouts cluster, List<String> errors) {
        pingWindowError(cluster.pingInterval(),
                        cluster.coreAbsence(),
                        "timeouts.cluster.core_absence",
                        "every node would fence itself between two pings",
                        errors);
        pingWindowError(cluster.pingInterval(),
                        cluster.communityAbsence(),
                        "timeouts.cluster.community_absence",
                        "the core would read every node as absent between two pings",
                        errors);
    }

    private static void pingWindowError(TimeSpan pingInterval,
                                        TimeSpan window,
                                        String windowKey,
                                        String consequence,
                                        List<String> errors) {
        if (pingInterval.nanos() >= window.nanos()) {
            errors.add("timeouts.cluster.ping_interval (%s) must be strictly less than %s (%s): otherwise %s".formatted(pingInterval,
                                                                                                                        windowKey,
                                                                                                                        window,
                                                                                                                        consequence));
        }
    }

    private static void absenceWindowErrors(TimeoutsConfig.ClusterTimeouts cluster, List<String> errors) {
        if (!cluster.absenceWindowsOrdered()) {
            errors.add(("the worker stop bound (%s) must be strictly less than timeouts.cluster.community_absence (%s): a community has to stop "
                       + "serving before the core re-places its slices, or both run at once. The bound is timeouts.cluster.core_absence (%s) + "
                       + "2 x timeouts.cluster.ping_interval (%s) + a drain grace of %s").formatted(cluster.workerStopBound(),
                                                                                                    cluster.communityAbsence(),
                                                                                                    cluster.coreAbsence(),
                                                                                                    cluster.pingInterval(),
                                                                                                    TimeoutsConfig.ClusterTimeouts.CORE_ABSENCE_DRAIN_GRACE));
        }
    }

    /// #3374: a worker declared Dead that is still running must fence itself before a core accepts its connection again.
    private static void readmissionErrors(TimeoutsConfig.ClusterTimeouts cluster, List<String> errors) {
        if (!cluster.fencedBeforeReadmission()) {
            errors.add(("timeouts.cluster.core_absence (%s) + 2 x timeouts.cluster.ping_interval (%s) is %s and must be strictly less than %s, "
                       + "the time after which a core accepts the connection of a removed node again: a worker declared dead has to stop "
                       + "before that, or it keeps running beside its replacement").formatted(cluster.coreAbsence(),
                                                                                              cluster.pingInterval(),
                                                                                              cluster.latestFence(),
                                                                                              ReadmitGrace.FLOOR));
        }
    }

    /// #970 (R-4.1.7): a zero apply deadline would abandon every apply at once (or, read as unusable, never end one); it is reported rather than
    /// floored. A negative duration never reaches here (the parser refuses it), so the schema pause cap, which may be zero, needs no check.
    private static void applyDeadlineErrors(TimeoutsConfig.DeploymentTimeouts deployment, List<String> errors) {
        positiveTimeSpanError(deployment.applyDeadline(), "timeouts.deployment.apply_deadline", errors);
    }

    /// #250 review: `StorageMaintenanceDriver` schedules `demote()`+`collectGarbage()` on this interval
    /// unconditionally; a non-positive value would either fail scheduler wiring or spin the tick with
    /// no pacing, so it is rejected here rather than discovered at startup, joining the collected report
    /// with every other config problem.
    ///
    /// #250 review (round 2): positivity alone let 1ms through. A pass that iterates every lifecycle in
    /// every local tier must not run back to back with itself, so a positive-but-below-floor interval is
    /// reported as its own error rather than folded into the existing positivity message.
    private static void storageMaintenanceErrors(TimeoutsConfig.StorageMaintenanceTimeouts storageMaintenance,
                                                 List<String> errors) {
        var interval = storageMaintenance.interval();

        positiveTimeSpanError(interval, "timeouts.storage_maintenance.interval", errors);
        if (interval.millis() > 0 && interval.millis() < MIN_STORAGE_MAINTENANCE_INTERVAL.millis()) {
            errors.add("timeouts.storage_maintenance.interval must be at least " + MIN_STORAGE_MAINTENANCE_INTERVAL.millis()
                      + "ms (a pass that iterates all lifecycles must not run back to back). Got: " + interval.millis()
                      + "ms");
        }
    }

    /// `[slice] artifact_archive_retention` is the minimum age before a version may be archived (#1778). Zero or
    /// negative would let a version be archived the moment it is stored, and an unparseable value is carried here
    /// as a negative sentinel, so both are reported rather than defaulted.
    /// `[app-http.upload]`: a zero or negative bound would admit no upload at all (a cap) or none ever (a timeout), or never
    /// refuse one (a ceiling), so each is refused here rather than floored.
    private static void uploadErrors(UploadConfig upload, List<String> errors) {
        if (upload.maxSizeCeiling() < 1) {
            errors.add("[app-http.upload] max_size_ceiling must be a positive size such as \"256MB\". Got: " + upload.maxSizeCeiling());
        }

        if (upload.maxConcurrent() < 1) {
            errors.add("[app-http.upload] max_concurrent must be at least 1. Got: " + upload.maxConcurrent());
        }

        if (upload.maxConcurrentPerPrincipal() < 1) {
            errors.add("[app-http.upload] max_concurrent_per_principal must be at least 1. Got: " + upload.maxConcurrentPerPrincipal());
        }

        if (upload.idleTimeout().millis() <= 0) {
            errors.add("[app-http.upload] idle_timeout must be a positive duration such as \"30s\"");
        }

        if (upload.minBodyRate() < 1) {
            errors.add("[app-http.upload] min_body_rate must be a positive size such as \"1KB\". Got: " + upload.minBodyRate());
        }

        if (upload.maxInFlightBytes() < 1) {
            errors.add("[app-http.upload] max_in_flight_size must be a positive size such as \"512MB\". Got: " + upload.maxInFlightBytes());
        }

        if (upload.unclaimedTtl().millis() <= 0) {
            errors.add("[app-http.upload] unclaimed_ttl must be a positive duration such as \"24h\"");
        }
    }

    private static void archiveRetentionErrors(SliceConfig slice, List<String> errors) {
        if (slice.artifactArchiveRetention().millis() <= 0) {
            errors.add("slice.artifact_archive_retention must be a positive duration such as \"7d\" or \"36h\"");
        }

        if (slice.artifactMaxVersions() < 1) {
            errors.add("slice.artifact_max_versions must be at least 1. Got: " + slice.artifactMaxVersions());
        }
    }

    /// `reshuffle_concurrency` bounds how many partitions one node materializes+backfills at once. Zero or
    /// negative would stall every REPLICA materialization permanently — the exact starvation the bound
    /// exists to pace — so it is rejected here rather than silently floored, and joins the collected report
    /// with every other config problem.
    private static void streamingErrors(StreamingConfig streaming, List<String> errors) {
        if (streaming.reshuffleConcurrency() < 1) {
            errors.add("streaming.reshuffle_concurrency must be >= 1 (0 would stall every replica backfill). Got: " + streaming.reshuffleConcurrency());
        }
        // A negative bound would reject every peer including a perfectly in-sync one, so reads would stop
        // being served from replicas and the ring-release catch-up gate could never be satisfied. Zero is
        // ALLOWED and means "exact watermark parity", which is legitimate though very strict: replication
        // is asynchronous, so a healthy peer is transiently behind on every write.
        if (streaming.caughtUpMaxLagOffsets() < 0) {
            errors.add("streaming.caught_up_max_lag_offsets must be >= 0 (a negative bound rejects every replica, "
                      + "stopping replica-served reads and blocking the ring-release catch-up gate). Got: " + streaming.caughtUpMaxLagOffsets());
        }
        // #263: a batch of zero events can never fill, and a non-positive window would flush every event on its own.
        if (streaming.replicationBatchMaxEvents() < 1) {
            errors.add("streaming.replication_batch_max_events must be >= 1. Got: " + streaming.replicationBatchMaxEvents());
        }

        if (streaming.replicationBatchMaxDelay().nanos() <= 0) {
            errors.add("streaming.replication_batch_max_delay must be > 0. Got: " + streaming.replicationBatchMaxDelay());
        }
        // #1604: 0 means "derive from the filesystem"; a negative cap has no meaning.
        if (streaming.segmentDiskMaxBytes() < 0) {
            errors.add("streaming.segment_disk_max_bytes must be >= 0 (0 derives the cap from the filesystem). Got: " + streaming.segmentDiskMaxBytes());
        }
        // #2258: 0 means "derive from the heap"; a negative cap has no meaning.
        if (streaming.dhtSegmentMaxBytes() < 0) {
            errors.add("streaming.dht_segment_max_bytes must be >= 0 (0 derives the cap from the maximum heap). Got: " + streaming.dhtSegmentMaxBytes());
        }
        // #2201 C-02 (spec 4.2), know 73fd8d9759: a merged block is ONE array whose length the sealer sums as an int, so its cap
        // stays far below 2 GiB. The other three thresholds size nothing: `seal_run_bytes` and `seal_run_events` are only compared
        // against the run's long counters, and a zero or negative value only makes every run ready at once.
        if (streaming.sealMergeBytes() > MAX_SEAL_MERGE_BYTES) {
            errors.add("streaming.seal_merge_bytes must be <= " + MAX_SEAL_MERGE_BYTES
                      + " (256 MiB: a merged block is one array, so the cap stays far below 2 GiB). Got: " + streaming.sealMergeBytes());
        }
        // #2201 C-02: the age timer's deadline is the oldest entry's monotonic nanosecond time plus `seal_run_age`; near
        // Long.MAX_VALUE nanoseconds (about 106,000 days) that sum overflows into a zero delay, and the timer re-fires at once.
        if (streaming.sealRunAge().nanos() > MAX_SEAL_RUN_AGE.nanos()) {
            errors.add("streaming.seal_run_age must be at most one day (it is how long a run may wait, and without a WAL how much "
                      + "longer an acknowledged event can be lost to a crash). Got: " + streaming.sealRunAge().millis()
                      + "ms");
        }
    }

    /// `promotion_escape_after` (#2080) may not be below the alarm bounds it follows: the owner gate's (two SWIM suspect windows) and the
    /// replica contest's (`backfillSourceWaitBound`). An escape earlier than the alarm would go ahead before the operator was told anything
    /// was wrong, and earlier than a slow boot completes.
    private static void promotionEscapeErrors(StreamingConfig streaming, TimeSpan suspectTimeout, List<String> errors) {
        var alarm = StreamingConfig.ownerPromotionAlarmWindow(suspectTimeout);
        var contest = streaming.backfillSourceWaitBound();
        var floor = alarm.millis() >= contest.millis()
                    ? alarm
                    : contest;

        if (streaming.promotionEscapeAfter().millis() < floor.millis()) {
            errors.add("streaming.promotion_escape_after (%dms) must be at least %dms (the larger of two swim suspect_timeout windows and the replica contest's source-wait bound): an escape earlier than the alarm goes ahead before the operator is told".formatted(streaming.promotionEscapeAfter()
                                                                                                                                                                                                                                                                                .millis(),
                                                                                                                                                                                                                                                                       floor.millis()));
        }
    }

    /// #2981 owner lease (fence-lease design 7, step 4): `R < T` so a renewal lands before the lease it renews lapses;
    /// `clock_drift_bound` in `[1e-3, 1)` (the wait `W = T (1 + rho) / (1 - rho) + 50 ms` is meaningless at or above 1, and a
    /// NaN fails the range test); `T + W < suspect_timeout` keeps the lease wait inside the detection time a crash already
    /// costs. The suspect-timeout bound is checked only when the drift bound is valid, since `W` is undefined otherwise.
    private static void ownerLeaseErrors(StreamingConfig streaming, TimeSpan suspectTimeout, List<String> errors) {
        var rho = streaming.clockDriftBound();

        if (streaming.ownerLeaseRenewal().nanos() >= streaming.ownerLease().nanos()) {
            errors.add("streaming.owner_lease_renewal (%dms) must be less than streaming.owner_lease (%dms)".formatted(streaming.ownerLeaseRenewal()
                                                                                                                                .millis(),
                                                                                                                       streaming.ownerLease()
                                                                                                                                .millis()));
        }

        if (! (rho >= StreamingConfig.MIN_CLOCK_DRIFT_BOUND && rho < 1)) {
            errors.add("streaming.clock_drift_bound must be >= %s and < 1. Got: %s".formatted(StreamingConfig.MIN_CLOCK_DRIFT_BOUND,
                                                                                              rho));

            return;
        }

        var lease = streaming.ownerLease().nanos();
        var wait = streaming.ownerLeaseWait().nanos();

        if (lease + wait >= suspectTimeout.nanos()) {
            errors.add("streaming.owner_lease (%dms) plus the new owner's lease wait (%dms, owner_lease * (1 + clock_drift_bound) / (1 - clock_drift_bound) + 50ms) must be less than timeouts.swim.suspect_timeout (%dms)".formatted(streaming.ownerLease()
                                                                                                                                                                                                                                               .millis(),
                                                                                                                                                                                                                                      streaming.ownerLeaseWait()
                                                                                                                                                                                                                                               .millis(),
                                                                                                                                                                                                                                      suspectTimeout.millis()));
        }
    }

    private static Result<AetherConfig> toResult(AetherConfig config, List<String> errors) {
        return errors.size() == 0
               ? success(config)
               : ConfigError.validationFailed(errors).result();
    }

    private static void clusterErrors(ClusterConfig cluster, List<String> errors) {
        nodeCountErrors(cluster, errors);
        portErrors(cluster, errors);
    }

    private static void nodeCountErrors(ClusterConfig cluster, List<String> errors) {
        int nodes = cluster.nodes();

        if (nodes < MINIMUM_CLUSTER_SIZE) {
            errors.add("cluster.nodes is " + nodes
                      + ", below the structural minimum of " + MINIMUM_CLUSTER_SIZE
                      + ": fewer than three nodes have no majority quorum at all. Note the supported "
                      + "minimum for NEW clusters is 5 — a 3-node cluster has no fault budget during "
                      + "maintenance, since a rolling restart leaves 2 of 3 and any further fault "
                      + "loses quorum.");
        } else if (nodes % 2 == 0) {
            errors.add("cluster.nodes is " + nodes
                      + ", which is even. Quorum needs an odd count so that no split is a tie. Use 5, "
                      + "7 (recommended) or " + MAXIMUM_CLUSTER_SIZE
                      + ".");
        } else if (nodes > MAXIMUM_CLUSTER_SIZE) {
            errors.add("cluster.nodes is " + nodes
                      + ", above the maximum consensus tier of " + MAXIMUM_CLUSTER_SIZE
                      + ". cluster.nodes sizes the CONSENSUS tier, which every consensus round is "
                      + "broadcast across — it is not the fleet size, which cluster.max_nodes leaves "
                      + "unbounded. Keep it at " + MAXIMUM_CLUSTER_SIZE
                      + " or below and add further capacity as workers.");
        }
    }

    private static void portErrors(ClusterConfig cluster, List<String> errors) {
        var ports = cluster.ports();

        if (ports.management() == ports.cluster()) {
            errors.add("Management port and cluster port must be different. Both are: " + ports.management());
        }

        if (ports.management() < 1 || ports.management() > 65535) {
            errors.add("Management port must be between 1 and 65535. Got: " + ports.management());
        }

        if (ports.cluster() < 1 || ports.cluster() > 65535) {
            errors.add("Cluster port must be between 1 and 65535. Got: " + ports.cluster());
        }

        portRangeOverlapErrors(cluster, errors);
    }

    private static void portRangeOverlapErrors(ClusterConfig cluster, List<String> errors) {
        int nodeCount = cluster.nodes();
        var ports = cluster.ports();
        int mgmtEnd = ports.management() + nodeCount - 1;
        int clusterStart = ports.cluster();

        if (mgmtEnd >= clusterStart && ports.management() <= clusterStart + nodeCount - 1) {
            errors.add("Port ranges overlap. Management: " + ports.management()
                      + "-" + mgmtEnd
                      + ", Cluster: " + clusterStart
                      + "-" + (clusterStart + nodeCount - 1));
        }
    }

    private static void nodeErrors(NodeConfig node, List<String> errors) {
        heapErrors(node, errors);
        gcErrors(node, errors);
        durationErrors(node, errors);
    }

    private static void heapErrors(NodeConfig node, List<String> errors) {
        String heap = node.heap();

        if (!HEAP_PATTERN.matcher(heap).matches()) {
            errors.add("Invalid heap format: " + heap + ". Use: 256m, 512m, 1g, 2g, 4g");
        }
    }

    private static void gcErrors(NodeConfig node, List<String> errors) {
        var gc = node.gc().toLowerCase(Locale.ROOT);
        var isValid = VALID_GC.stream().anyMatch(gc::equals);

        if (!isValid) {
            errors.add("Invalid GC: " + node.gc() + ". Valid options: zgc, g1");
        }
    }

    private static void durationErrors(NodeConfig node, List<String> errors) {
        positiveTimeSpanError(node.metricsInterval(), "Metrics interval", errors);
        positiveTimeSpanError(node.reconciliation(), "Reconciliation interval", errors);
    }

    private static void positiveTimeSpanError(TimeSpan timeSpan, String name, List<String> errors) {
        if (timeSpan.millis() <= 0) {
            errors.add(name + " must be positive. Got: " + timeSpan.millis() + "ms");
        }
    }

    private static void tlsErrors(TlsConfig tls, Predicate<Path> fileExists, List<String> errors) {
        if (!tls.autoGenerate()) {
            var invalid = invalidPathErrors(tls);

            if (!invalid.isEmpty()) {
                errors.addAll(invalid);

                return;
            }

            tlsPathErrors(tls, fileExists, errors);
            tlsRequiredErrors(tls, errors);
        }
    }

    /// #1455: a NUL (or any character the platform refuses) in a certificate, key or CA path made `Path.of` throw out of the
    /// accessors below, on the node and in cluster bootstrap's pre-flight. It is a refusal naming the key and the path.
    private static List<String> invalidPathErrors(TlsConfig tls) {
        return Stream.of(invalidPath("Certificate file",
                                     "tls.cert_path",
                                     tls.certPath()),
                         invalidPath("Private key file",
                                     "tls.key_path",
                                     tls.keyPath()),
                         invalidPath("CA certificate file",
                                     "tls.ca_path",
                                     tls.caPath()))
                     .flatMap(Option::stream)
                     .toList();
    }

    private static Option<String> invalidPath(String fileType, String key, String raw) {
        return raw.isBlank()
               ? Option.none()
               : Result.lift(Causes::fromThrowable,
                             () -> Path.of(raw))
                       .fold(_ -> Option.some(fileType + " path is invalid (" + key + "): '" + printable(raw) + "'"),
                             _ -> Option.<String> none());
    }

    private static String printable(String raw) {
        return raw.chars()
                  .mapToObj(c -> c < 0x20 || c == 0x7f
                                 ? String.format("\\u%04x", c)
                                 : String.valueOf((char) c))
                  .collect(Collectors.joining());
    }

    private static void tlsPathErrors(TlsConfig tls, Predicate<Path> fileExists, List<String> errors) {
        tls.certFile().onPresent(path -> fileExistsError(path, fileExists, "Certificate file", errors));
        tls.keyFile().onPresent(path -> fileExistsError(path, fileExists, "Private key file", errors));
        tls.caFile().onPresent(path -> fileExistsError(path, fileExists, "CA certificate file", errors));
    }

    private static void tlsRequiredErrors(TlsConfig tls, List<String> errors) {
        missingCertPathError(tls, errors);
        missingKeyPathError(tls, errors);
    }

    private static void missingCertPathError(TlsConfig tls, List<String> errors) {
        tls.certFile()
           .onEmpty(() -> errors.add("TLS enabled but no certificate path provided."
                                    + " Set tls.auto_generate = true or provide tls.cert_path"));
    }

    private static void missingKeyPathError(TlsConfig tls, List<String> errors) {
        tls.keyFile()
           .onEmpty(() -> errors.add("TLS enabled but no key path provided."
                                    + " Set tls.auto_generate = true or provide tls.key_path"));
    }

    private static void fileExistsError(Path path, Predicate<Path> fileExists, String fileType, List<String> errors) {
        if (!fileExists.test(path)) {
            errors.add(fileType + " not found: " + path);
        }
    }

    public sealed interface ConfigError extends Cause {
        record unused() implements ConfigError {
            @Override
            public String message() {
                return "unused";
            }
        }

        record ValidationFailed(List<String> errors) implements ConfigError {
            public static Result<ValidationFailed> validationFailed(List<String> errors, boolean validated) {
                return success(new ValidationFailed(List.copyOf(errors)));
            }

            @Override
            public String message() {
                return "Configuration validation failed:\n- " + String.join("\n- ", errors);
            }
        }

        /// A security setting that contradicts itself (#909). Distinct from [ValidationFailed] so the refusal
        /// names the contradiction rather than a list of generic validation errors.
        record SecurityMisconfigured(String reason) implements ConfigError {
            @Override
            public String message() {
                return "Security misconfiguration: " + reason;
            }
        }

        static ConfigError securityMisconfigured(String reason) {
            return new SecurityMisconfigured(reason);
        }

        static ConfigError validationFailed(List<String> errors) {
            return ValidationFailed.validationFailed(List.copyOf(errors),
                                                     true)
                                   .unwrap();
        }
    }
}
