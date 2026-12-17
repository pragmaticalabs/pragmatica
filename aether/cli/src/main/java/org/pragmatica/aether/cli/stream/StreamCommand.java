// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.cli.stream;

import java.util.Base64;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.pragmatica.aether.cli.AetherCli;
import org.pragmatica.aether.cli.OutputFormatter;
import org.pragmatica.aether.cli.OutputFormatter.Column;
import org.pragmatica.aether.cli.OutputFormatter.TableSpec;
import org.pragmatica.aether.cli.Prompt;
import org.pragmatica.aether.management.route.ManagementRoute;
import org.pragmatica.aether.slice.resource.ResourceAddress;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.utils.Causes;

import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Parameters;


/// `aether stream` command group — operator surface for stream namespaces.
///
/// Spec event-stream-namespaces §8.6: six commands wrap the HTTP route surface added in Wave 4A
/// (`StreamApiRoutes`); `publish` and `read` joined them when the plural `aether streams` tree was
/// removed (streams Wave 0), so one tree remains. Address parsing delegates to the canonical
/// `ResourceAddress.resourceAddress` from slice-api so error messages stay aligned with the rest of the platform.
///
/// Exit codes follow [StreamExitCode]: 0=success, 1=error, 2=validation, 3=user-cancelled,
/// 4=not-found, 5=conflict, 6=gone. HTTP errors are scraped from the JSON envelope returned by
/// the base CLI HTTP helpers (see [StreamHttpResponse]).
@Command(name = "stream", description = "Manage event streams (create, list, show, tail, publish, read, delete, group create/delete)", subcommands = {StreamCommand.ListCommand.class, StreamCommand.ShowCommand.class, StreamCommand.ReplicasCommand.class, StreamCommand.HydrationCommand.class, StreamCommand.TailCommand.class, StreamCommand.PublishCommand.class, StreamCommand.ReadCommand.class, StreamCommand.CreateCommand.class, StreamCommand.DeleteCommand.class, StreamCommand.GroupCommand.class})
public class StreamCommand implements Runnable {
    @CommandLine.ParentCommand
    private AetherCli parent;

    @Contract
    @Override
    public void run() {
        CommandLine.usage(this, System.out);
    }

    public AetherCli parent() {
        return parent;
    }

    @Command(name = "list", description = "List all streams (optionally filtered by namespace)")
    public static class ListCommand implements Callable<Integer> {
        @CommandLine.ParentCommand
        private StreamCommand streamParent;

        @CommandLine.Option(names = "--namespace", description = "Filter to a single namespace")
        private String namespace;

        @Override
        public Integer call() {
            var query = namespace == null || namespace.isBlank()
                        ? ""
                        : "namespace=" + namespace;
            var response = streamParent.parent().fetch(ManagementRoute.STREAMS_LIST, List.of(), query);

            return renderQueryOrError(response, streamParent.parent(), "Failed to list streams");
        }
    }

    @Command(name = "show", description = "Show stream metadata for a specific version")
    public static class ShowCommand implements Callable<Integer> {
        @CommandLine.ParentCommand
        private StreamCommand streamParent;

        @Parameters(index = "0", description = "Stream address: namespace:stream:version")
        private String address;

        @Override
        public Integer call() {
            return StreamAddressArg.parse(address).fold(StreamCommand::handleAddressError,
                                                        addr -> fetchMetadata(addr, streamParent.parent()));
        }
    }

    @Command(name = "replicas", description = "Show per-node replica state for a stream partition (replication/backfill health; #260/#261/#333 sensor)")
    public static class ReplicasCommand implements Callable<Integer> {
        @CommandLine.ParentCommand
        private StreamCommand streamParent;

        @Parameters(index = "0", description = "Stream identity — with --local: the local engine key (the full "
                                             + "namespace:stream:version, system streams included); "
                                             + "without: a namespace:stream:version catalog address")
        private String stream;

        @Parameters(index = "1", description = "Partition number")
        private int partition;

        @CommandLine.Option(names = "--local", description = "Ask the ADDRESSED node for its OWN view (never delegate-routed; #490) — "
                                                           + "query the resolved owner's management port to see servedByOwner=true")
        private boolean local;

        @Override
        public Integer call() {
            return fetchReplicas(stream, partition, local, streamParent.parent());
        }
    }

    @Command(name = "hydration", description = "Show per-node stream hydration state (materialized rings, floor bytes, placement-role counts, budget) — the #265 memory/placement observability sensor")
    public static class HydrationCommand implements Callable<Integer> {
        @CommandLine.ParentCommand
        private StreamCommand streamParent;

        @Override
        public Integer call() {
            return fetchHydration(streamParent.parent());
        }
    }

    @Command(name = "tail", description = "Tail events from a stream version via polling /events (press Ctrl-C to stop)")
    public static class TailCommand implements Callable<Integer> {
        @CommandLine.ParentCommand
        private StreamCommand streamParent;

        @Parameters(index = "0", description = "Stream address: namespace:stream:version")
        private String address;

        @CommandLine.Option(names = "--interval", description = "Polling interval in milliseconds (default: 500)", defaultValue = "500")
        private long intervalMs;

        @CommandLine.Option(names = "--from-offset", description = "Initial offset to read from (default: 0 — start from beginning)", defaultValue = "0")
        private long fromOffset;

        @CommandLine.Option(names = "--max-events", description = "Maximum events per poll page (default: 100, server-capped at 1000)", defaultValue = "100")
        private int maxEvents;

        @CommandLine.Option(names = "--follow", description = "Keep polling for new events (default: true). Use --no-follow for one-shot.", negatable = true, defaultValue = "true")
        private boolean follow;

        @Override
        public Integer call() {
            return StreamAddressArg.parse(address).fold(StreamCommand::handleAddressError,
                                                        addr -> tailStream(addr,
                                                                           streamParent.parent(),
                                                                           new StreamTailPoller.PollerOptions(fromOffset,
                                                                                                              maxEvents,
                                                                                                              follow,
                                                                                                              intervalMs)));
        }
    }

    /// A stream address must be the full `namespace:stream:version`. A bare name is REFUSED (#1044).
    ///
    /// It previously defaulted to the system-namespace catalog address, preserving the original
    /// single-name UX for `status`/`publish`/`read`/`delete`. That convenience became a silent wrong
    /// answer when #1040 qualified application streams: a bare name resolved to `system:<name>:1.0.0`,
    /// which `StreamEngineKey` then reduced to a bare engine key (since #1338 it keys by the full address), while the application stream now
    /// lives under `<blueprint-ns>:<stream>:<version>`. The command then succeeded and returned an
    /// EMPTY result — indistinguishable from a stream with no events. Measured on a live 5-node
    /// cluster 2026-09-13 with 20 events present: the bare name returned 0 of 20, the full identity
    /// returned 20 of 20, same instant.
    ///
    /// This file already made the argument for the neighbouring replicas route: "a stream identity
    /// that could silently mean two different engine keys is worse than requiring the caller to say
    /// which one". The same now holds for `publish` and `read`, so they refuse rather than guess.
    /// `system` streams are unaffected in substance — they are still reachable, spelled in full.
    /// #1480 — the help text for every command that takes a stream address. It used to advertise the
    /// bare-name default #1044 removed, sending operators to the one form the parser refuses.
    static final String STREAM_ADDRESS_HELP = "Stream address: namespace:stream:version. A bare name is refused; "
                                            + "use system:<name>:1.0.0 for a system stream";

    @Command(name = "publish", description = "Publish a message to a stream")
    public static class PublishCommand implements Callable<Integer> {
        @CommandLine.ParentCommand
        private StreamCommand streamParent;

        @Parameters(index = "0", description = STREAM_ADDRESS_HELP)
        private String address;

        @Parameters(index = "1", description = "Message content")
        private String message;

        /// #524: Management-API publish writes untyped bytes, so it cannot extract an
        /// `@PartitionKey` the way an app publish does — an explicit `--partition` here is the
        /// operator choosing a target directly, not key-based routing. Omitted keeps the
        /// unchanged default: partition 0.
        @CommandLine.Option(names = "--partition", description = "Target partition (default: 0). Management-API publish does no key-based routing -- it writes untyped bytes with no event to extract a key from, so this is a direct, deliberate target choice.")
        private Integer partition;

        @Override
        public Integer call() {
            return resolveStreamAddress(address).fold(StreamCommand::handleAddressError, this::publish);
        }

        private int publish(ResourceAddress addr) {
            var encoded = Base64.getEncoder()
                                .encodeToString(message.getBytes());
            var body = partition == null
                       ? "{\"data\":\"" + encoded + "\"}"
                       : "{\"data\":\"" + encoded + "\",\"partition\":" + partition + "}";
            var response = streamParent.parent()
                                       .post(ManagementRoute.STREAMS_PUBLISH,
                                             List.of(addr.namespace().value(),
                                                     addr.name().value(),
                                                     addr.version().asString()),
                                             body);

            return OutputFormatter.printAction(response,
                                               streamParent.parent()
                                                           .outputOptions(),
                                               "Published to stream " + addr.asString());
        }
    }

    @Command(name = "read", description = "Read events from a stream partition")
    public static class ReadCommand implements Callable<Integer> {
        @CommandLine.ParentCommand
        private StreamCommand streamParent;

        @Parameters(index = "0", description = STREAM_ADDRESS_HELP)
        private String address;

        @Parameters(index = "1", description = "Partition number")
        private String partition;

        @CommandLine.Option(names = "--since", description = "Starting offset (maps to ?from=)")
        private Long since;

        @CommandLine.Option(names = "--limit", description = "Maximum number of events (maps to ?max=)")
        private Integer limit;

        @Override
        public Integer call() {
            return resolveStreamAddress(address).fold(StreamCommand::handleAddressError, this::read);
        }

        private int read(ResourceAddress addr) {
            var response = streamParent.parent()
                                       .fetch(ManagementRoute.STREAM_READ,
                                              List.of(addr.namespace().value(),
                                                      addr.name().value(),
                                                      addr.version().asString(),
                                                      partition),
                                              buildReadQuery());

            return OutputFormatter.printQuery(response,
                                              streamParent.parent()
                                                          .outputOptions());
        }

        private String buildReadQuery() {
            return Stream.of(Option.option(since).map(v -> "from=" + v),
                             Option.option(limit).map(v -> "max=" + v))
                         .flatMap(Option::stream)
                         .collect(Collectors.joining("&"));
        }
    }

    /// #1224: catalog-addressed create — the replacement for the legacy body-carried
    /// `aether streams create <name>`, which only materialized rings and never registered the
    /// catalog entry, so a created stream never appeared in `aether stream list`. Address is
    /// explicit and required, same shape as every other command in this group (no bare-name
    /// convenience — #1044's reasoning against a silently-ambiguous identity applies here verbatim).
    /// Idempotent: repeating the command for an address that already exists reports `"exists"`
    /// rather than failing.
    @Command(name = "create", description = "Create a stream at a catalog address (idempotent)")
    public static class CreateCommand implements Callable<Integer> {
        @CommandLine.ParentCommand
        private StreamCommand streamParent;

        @Parameters(index = "0", description = "Stream address: namespace:stream:version")
        private String address;

        @CommandLine.Option(names = "--partitions", description = "Number of partitions (default: server-side)")
        private Integer partitions;

        @Override
        public Integer call() {
            return StreamAddressArg.parse(address).fold(StreamCommand::handleAddressError,
                                                        addr -> createStream(addr,
                                                                             Option.option(partitions),
                                                                             streamParent.parent()));
        }
    }

    @Command(name = "delete", description = "Force-purge a specific stream version")
    public static class DeleteCommand implements Callable<Integer> {
        @CommandLine.ParentCommand
        private StreamCommand streamParent;

        @Parameters(index = "0", description = "Stream address: namespace:stream:version")
        private String address;

        @CommandLine.Option(names = {"--force", "-f"}, description = "Skip confirmation prompt")
        private boolean force;

        @Override
        public Integer call() {
            return StreamAddressArg.parse(address).fold(StreamCommand::handleAddressError,
                                                        addr -> deleteStreamWithConfirmation(addr,
                                                                                             force,
                                                                                             streamParent.parent()));
        }
    }

    @Command(name = "group", description = "Manage durable consumer groups", subcommands = {GroupCommand.CreateCommand.class, GroupCommand.DeleteCommand.class})
    public static class GroupCommand implements Runnable {
        @CommandLine.ParentCommand
        private StreamCommand streamParent;

        @Contract
        @Override
        public void run() {
            CommandLine.usage(this, System.out);
        }

        public StreamCommand streamParent() {
            return streamParent;
        }

        @Command(name = "create", description = "Create a durable consumer group on a stream version")
        public static class CreateCommand implements Callable<Integer> {
            @CommandLine.ParentCommand
            private GroupCommand groupParent;

            @Parameters(index = "0", description = "Stream address: namespace:stream:version")
            private String address;

            @Parameters(index = "1", description = "Consumer group ID")
            private String group;

            @CommandLine.Option(names = "--initial-position", description = "Initial position: 'earliest' or 'latest' (default: latest)", defaultValue = "latest")
            private String initialPosition;

            @Override
            public Integer call() {
                return StreamAddressArg.parse(address).fold(StreamCommand::handleAddressError,
                                                            addr -> createGroup(addr,
                                                                                group,
                                                                                initialPosition,
                                                                                groupParent.streamParent().parent()));
            }
        }

        @Command(name = "delete", description = "Delete a durable consumer group; releases its reference")
        public static class DeleteCommand implements Callable<Integer> {
            @CommandLine.ParentCommand
            private GroupCommand groupParent;

            @Parameters(index = "0", description = "Stream address: namespace:stream:version")
            private String address;

            @Parameters(index = "1", description = "Consumer group ID")
            private String group;

            @CommandLine.Option(names = {"--force", "-f"}, description = "Skip confirmation prompt")
            private boolean force;

            @Override
            public Integer call() {
                return StreamAddressArg.parse(address).fold(StreamCommand::handleAddressError,
                                                            addr -> deleteGroupWithConfirmation(addr,
                                                                                                group,
                                                                                                force,
                                                                                                groupParent.streamParent()
                                                                                                           .parent()));
            }
        }
    }

    // ====================== Helpers (Leaves) ======================
    private static Result<ResourceAddress> resolveStreamAddress(String raw) {
        return raw.contains(":")
               ? StreamAddressArg.parse(raw)
               : bareStreamNameRefused(raw);
    }

    /// Names the exact form to retype, including the `system:` spelling for the case the bare name
    /// used to mean — a refusal that does not say what to write instead just relocates the problem.
    private static Result<ResourceAddress> bareStreamNameRefused(String raw) {
        return Causes.cause("'" + raw
                           + "' is a bare stream name, which is ambiguous: it names no "
                           + "namespace. Use the full namespace:stream:version — e.g. "
                           + "'<your-namespace>:" + raw
                           + ":1.0.0', or 'system:" + raw
                           + ":1.0.0' for a "
                           + "system stream. 'aether stream list' shows the catalog address of every "
                           + "stream.")
                     .result();
    }

    private static int handleAddressError(org.pragmatica.lang.Cause cause) {
        System.err.println("Error: invalid stream address: " + cause.message());

        return StreamExitCode.VALIDATION;
    }

    private static int fetchMetadata(ResourceAddress addr, AetherCli cli) {
        var response = cli.fetch(ManagementRoute.STREAMS_METADATA,
                                 List.of(addr.namespace().value(),
                                         addr.name().value(),
                                         addr.version().asString()));

        return renderQueryOrError(response, cli, "Failed to load stream metadata");
    }

    /// Per-replica rows are drawn from the `replicas` array; the partition-level fields (`hrwOwner`,
    /// `servedByOwner`, `ownerHeadOffset`, `earliestRetainedOffset`, `ownerActivationBlock`) live at the response root and are
    /// visible in `--format json`. NODE marks the resolved HRW owner via `isHrwOwner`; compare a
    /// `CAUGHT_UP` replica's CONFIRMED against the root `ownerHeadOffset` to spot the #333 lag.
    private static final TableSpec REPLICAS_TABLE_SPEC = new TableSpec("Stream Partition Replicas",
                                                                       List.of(new Column("NODE", "nodeId", 24),
                                                                               new Column("STATE", "state", 10),
                                                                               new Column("CONFIRMED",
                                                                                          "confirmedOffset",
                                                                                          12),
                                                                               new Column("HRW-OWNER", "isHrwOwner", 9)),
                                                                       "replicas");

    /// #753/local-key-shape fix: `STREAM_REPLICAS_LOCAL`'s "name" param is the raw engine key
    /// ([StreamManager#engineKey] — the full `namespace:stream:version` in every
    /// namespace, `system` included), never uniformly a rendered catalog address, so
    /// `--local` keeps passing `stream` through unparsed exactly as before. The catalog-form
    /// `STREAM_REPLICAS` route is genuinely `(namespace, stream, version, partition)`-shaped and has
    /// no bare-name convenience (unlike `streams status/publish/delete`'s default-to-`system`): a
    /// stream identity that could silently mean two different engine keys is worse than requiring
    /// the caller to say which one, so the non-`--local` path demands a full address and fails
    /// clearly otherwise (see [StreamAddressArg#parse]).
    private static int fetchReplicas(String stream, int partition, boolean local, AetherCli cli) {
        if (local) {
            return renderReplicas(cli.fetch(ManagementRoute.STREAM_REPLICAS_LOCAL,
                                            List.of(stream, Integer.toString(partition))),
                                  cli);
        }

        return StreamAddressArg.parse(stream).fold(StreamCommand::handleAddressError,
                                                   addr -> fetchReplicasCatalog(addr, partition, cli));
    }

    private static int fetchReplicasCatalog(ResourceAddress addr, int partition, AetherCli cli) {
        var response = cli.fetch(ManagementRoute.STREAM_REPLICAS,
                                 List.of(addr.namespace().value(),
                                         addr.name().value(),
                                         addr.version().asString(),
                                         Integer.toString(partition)));

        return renderReplicas(response, cli);
    }

    private static int renderReplicas(String response, AetherCli cli) {
        var errorCode = OutputFormatter.checkResponseError(response, cli.outputOptions(), "Failed to load replica state");

        if (errorCode >= 0) {
            return mapHttpErrorOrFallback(response, errorCode);
        }

        return OutputFormatter.printQuery(response, cli.outputOptions(), REPLICAS_TABLE_SPEC);
    }

    /// Per-stream rows are drawn from the `streams` array; the per-node fields (`totalAllocatedBytes`,
    /// `maxTotalBytes`, `overBudget`, `deferredPartitions`), the partition-cap fields (`perStreamCeiling`,
    /// `clusterAggregateGuard`, `currentAggregatePartitionSlots`, `aggregateHeadroom`,
    /// `configOverCeilingStreams` — #265 increment 4), and the reshuffle-lifecycle fields
    /// (`releaseCandidates`, `releasedPartitionsSinceBoot`, `materializeQueueDepth` — #265 increment 5) live
    /// at the response root and are visible in `--format json`. DECLARED/RINGS diverge once materialization is
    /// placement-gated (non-replicas materialize fewer rings); DEFERRED counts held partitions not yet
    /// materialized (budget-deferred per spec §6 or pre-membership); OVER-CEIL flags a committed config over
    /// the per-stream ceiling (spec §7); OWNER/REPLICA/NONE are this node's placement-role tally per stream.
    private static final TableSpec HYDRATION_TABLE_SPEC = new TableSpec("Stream Hydration",
                                                                        List.of(new Column("STREAM", "stream", 32),
                                                                                new Column("DECLARED",
                                                                                           "partitionsDeclared",
                                                                                           9),
                                                                                new Column("RINGS",
                                                                                           "ringsMaterialized",
                                                                                           6),
                                                                                new Column("DEFERRED",
                                                                                           "partitionsDeferred",
                                                                                           9),
                                                                                new Column("FLOOR-BYTES",
                                                                                           "floorBytesAllocated",
                                                                                           14),
                                                                                new Column("OVER-CEIL", "overCeiling", 9),
                                                                                new Column("OWNER", "ownerPartitions", 6),
                                                                                new Column("REPLICA",
                                                                                           "replicaPartitions",
                                                                                           8),
                                                                                new Column("NONE", "nonePartitions", 5)),
                                                                        "streams");

    private static int fetchHydration(AetherCli cli) {
        var response = cli.fetch(ManagementRoute.STREAM_HYDRATION, List.of());
        var errorCode = OutputFormatter.checkResponseError(response,
                                                           cli.outputOptions(),
                                                           "Failed to load hydration state");

        if (errorCode >= 0) {
            return mapHttpErrorOrFallback(response, errorCode);
        }

        return OutputFormatter.printQuery(response, cli.outputOptions(), HYDRATION_TABLE_SPEC);
    }

    /// Polling-based tail (Wave 6B). SSE/WebSocket on `/tail` is deferred to issue #212; this
    /// helper drives the polling loop against `/events`, printing each event payload on its own
    /// stdout line. The HTTP `fetch` callback delegates to [AetherCli#fetch] with the assembled
    /// route + query string so the wire-level concerns stay inside the existing CLI HTTP layer.
    private static int tailStream(ResourceAddress addr, AetherCli cli, StreamTailPoller.PollerOptions options) {
        return StreamTailPoller.runTailLoop(addr,
                                            options,
                                            (a, query) -> cli.fetch(ManagementRoute.STREAMS_EVENTS,
                                                                    List.of(a.namespace().value(),
                                                                            a.name().value(),
                                                                            a.version().asString()),
                                                                    query),
                                            System.out,
                                            System.err,
                                            StreamTailPoller.Sleeper.REAL);
    }

    /// #1224: `partitions` omitted keeps the server-side default ([StreamApiRoutes#DEFAULT_PARTITIONS]).
    private static int createStream(ResourceAddress addr, Option<Integer> partitions, AetherCli cli) {
        var body = partitions.map(p -> "{\"partitions\":" + p + "}").or("{}");
        var response = cli.post(ManagementRoute.STREAMS_CREATE,
                                List.of(addr.namespace().value(),
                                        addr.name().value(),
                                        addr.version().asString()),
                                body);
        var errorCode = OutputFormatter.checkResponseError(response, cli.outputOptions(), "Failed to create stream");

        if (errorCode >= 0) {
            return mapHttpErrorOrFallback(response, errorCode);
        }

        return OutputFormatter.printAction(response, cli.outputOptions(), "Created stream: " + addr.asString());
    }

    private static int deleteStreamWithConfirmation(ResourceAddress addr, boolean force, AetherCli cli) {
        if (!force && !confirm("Delete stream version '" + addr.asString() + "'?")) {
            return StreamExitCode.USER_CANCELLED;
        }

        var response = cli.delete(ManagementRoute.STREAMS_DELETE,
                                  List.of(addr.namespace().value(),
                                          addr.name().value(),
                                          addr.version().asString()));
        var errorCode = OutputFormatter.checkResponseError(response, cli.outputOptions(), "Failed to delete stream");

        if (errorCode >= 0) {
            return mapHttpErrorOrFallback(response, errorCode);
        }

        return OutputFormatter.printAction(response, cli.outputOptions(), "Deleted stream: " + addr.asString());
    }

    private static int createGroup(ResourceAddress addr, String groupId, String initialPosition, AetherCli cli) {
        var body = "{\"groupId\":\"" + escapeJson(groupId)
                 + "\",\"initialPosition\":\"" + escapeJson(initialPosition)
                 + "\"}";
        var response = cli.post(ManagementRoute.STREAMS_GROUP_CREATE,
                                List.of(addr.namespace().value(),
                                        addr.name().value(),
                                        addr.version().asString()),
                                body);
        var errorCode = OutputFormatter.checkResponseError(response, cli.outputOptions(), "Failed to create group");

        if (errorCode >= 0) {
            return mapHttpErrorOrFallback(response, errorCode);
        }

        return OutputFormatter.printAction(response,
                                           cli.outputOptions(),
                                           "Created group '" + groupId + "' on " + addr.asString());
    }

    private static int deleteGroupWithConfirmation(ResourceAddress addr, String groupId, boolean force, AetherCli cli) {
        if (!force && !confirm("Delete consumer group '" + groupId + "' on '" + addr.asString() + "'?")) {
            return StreamExitCode.USER_CANCELLED;
        }

        var response = cli.delete(ManagementRoute.STREAMS_GROUP_DELETE,
                                  List.of(addr.namespace().value(),
                                          addr.name().value(),
                                          addr.version().asString(),
                                          groupId));
        var errorCode = OutputFormatter.checkResponseError(response, cli.outputOptions(), "Failed to delete group");

        if (errorCode >= 0) {
            return mapHttpErrorOrFallback(response, errorCode);
        }

        return OutputFormatter.printAction(response,
                                           cli.outputOptions(),
                                           "Deleted group '" + groupId + "' on " + addr.asString());
    }

    private static int renderQueryOrError(String response, AetherCli cli, String errorLabel) {
        var errorCode = OutputFormatter.checkResponseError(response, cli.outputOptions(), errorLabel);

        if (errorCode >= 0) {
            return mapHttpErrorOrFallback(response, errorCode);
        }

        return OutputFormatter.printQuery(response, cli.outputOptions());
    }

    /// HTTP-status remap: when the OutputFormatter generic handler returns a non-zero exit, scrape
    /// the wire-level status from the JSON envelope and remap to spec §8.6 codes (4/5/6). When the
    /// envelope doesn't carry a status (network failure, malformed body), keep the generic exit.
    private static int mapHttpErrorOrFallback(String response, int genericExit) {
        var mapped = StreamHttpResponse.mapErrorExitCode(response);
        // Prefer HTTP-mapped exit when it's specifically NOT_FOUND/CONFLICT/GONE; otherwise fall back
        // to the generic exit so non-HTTP failures stay at the OutputFormatter-level code.
        return switch (mapped) {
            case StreamExitCode.NOT_FOUND, StreamExitCode.CONFLICT, StreamExitCode.GONE -> mapped;
            default -> genericExit == 0
                       ? StreamExitCode.ERROR
                       : genericExit;
        };
    }

    private static boolean confirm(String question) {
        return new Prompt().confirm(question, false);
    }

    /// Minimal JSON string escape — handles the two chars that can break the body envelope.
    /// Group IDs are spec-constrained to a tame charset; this is belt-and-suspenders for operator
    /// pastes that include a stray backslash or quote.
    private static String escapeJson(String s) {
        return s.replace("\\", "\\\\")
                .replace("\"", "\\\"");
    }
}
