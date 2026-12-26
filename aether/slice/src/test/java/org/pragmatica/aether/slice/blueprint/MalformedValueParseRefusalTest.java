// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.blueprint;

import java.util.List;
import java.util.Map;

import org.pragmatica.lang.Result;

import org.junit.jupiter.api.Test;
import org.pragmatica.aether.slice.ReplicationFactors;

import static org.assertj.core.api.Assertions.assertThat;


/// #1455 at the blueprint level: `StreamConfigParser` and `BlueprintParser` read through
/// `TomlDocument`'s typed getters, whose `.or(default)` applied the default to a mistyped value
/// (`batch_size = "many"`, `max_latency_ms = "fast"`). Each parse must refuse naming the key.
/// The `partitions` cases pin the stream declaration's own refusal (#1336), which this fix does not
/// touch: they stay green with the type-mismatch gate removed.
class MalformedValueParseRefusalTest {
    private static void assertRefused(Result<?> result, String key, String raw) {
        assertThat(result.isFailure()).describedAs("%s = \"%s\" must refuse the parse, parsed %s", key, raw, result)
                                      .isTrue();
        result.onFailure(cause -> assertThat(cause.message()).contains(key)
                                                             .doesNotContain(raw));
    }

    /// The stream declaration's own refusal of `partitions`, not the document's typed read: it still repeats the value.
    private static void assertRefusedRepeating(Result<?> result, String key, String raw) {
        assertThat(result.isFailure()).describedAs("%s = \"%s\" must refuse the parse, parsed %s", key, raw, result)
                                      .isTrue();
        result.onFailure(cause -> assertThat(cause.message()).contains(key)
                                                             .contains(raw));
    }

    private static final String STREAM_MALFORMED = """
        [streams.orders]
        version = "1.0.0"
        partitions = "8x"
        """;

    private static final String STREAM_WELL_FORMED = """
        [streams.orders]
        version = "1.0.0"
        partitions = 8
        """;

    @Test
    void streamConfigParser_parseResources_malformedPartitions_refusesNamingKeyAndValue() {
        assertRefusedRepeating(StreamConfigParser.parseResources(STREAM_MALFORMED, ReplicationFactors.BUILT_IN), "partitions", "8x");
        assertThat(StreamConfigParser.parseResources(STREAM_WELL_FORMED, ReplicationFactors.BUILT_IN).isSuccess()).isTrue();
    }

    @Test
    void streamConfigParser_parseResourcesAggregating_malformedPartitions_refuses() {
        assertRefusedRepeating(StreamConfigParser.parseResourcesAggregating(STREAM_MALFORMED, Map.of(), ReplicationFactors.BUILT_IN), "partitions", "8x");
        assertThat(StreamConfigParser.parseResourcesAggregating(STREAM_WELL_FORMED, Map.of(), ReplicationFactors.BUILT_IN).isSuccess()).isTrue();
    }

    /// The partitioned path keeps a section the stream declaration refuses (#1336) as a per-section
    /// rejection that names alias, key and value; it is not a whole-document refusal.
    @Test
    void streamConfigParser_parseResourcesPartitioned_malformedPartitions_rejectsTheSection() {
        StreamConfigParser.parseResourcesPartitioned(STREAM_MALFORMED, Map.of(), ReplicationFactors.BUILT_IN)
                          .onFailure(cause -> org.junit.jupiter.api.Assertions.fail(cause.message()))
                          .onSuccess(partitioned -> {
                              assertThat(partitioned.accepted()).isEmpty();
                              assertThat(partitioned.rejected()).singleElement()
                                                                .satisfies(refused -> assertThat(refused.message()).contains("partitions")
                                                                                                                   .contains("8x"));
                          });
        assertThat(StreamConfigParser.parseResourcesPartitioned(STREAM_WELL_FORMED, Map.of(), ReplicationFactors.BUILT_IN).isSuccess())
            .isTrue();
    }

    /// Consumer keys are read through the document's typed reads, which default a wrong-typed value;
    /// the document records the read and the parse refuses naming the key (#1455).
    @Test
    void streamConfigParser_parseConsumers_malformedBatchSize_refusesNamingTheKeyOnly() {
        assertRefused(StreamConfigParser.parseConsumers("""
            [streams.orders.consumers.billing]
            batch_size = "many"
            """, "orders"), "batch_size", "many");
        assertThat(StreamConfigParser.parseConsumers("""
            [streams.orders.consumers.billing]
            batch_size = 10
            """, "orders").isSuccess()).isTrue();
    }

    @Test
    void blueprintParser_malformedDeploymentLatency_refusesNamingTheKeyOnly() {
        assertRefused(BlueprintParser.parse("""
            id = "org.example:minimal:1.0.0"

            [deployment]
            strategy = "canary"
            max_latency_ms = "fast"

            [[slices]]
            artifact = "org.example:service:1.0.0"
            """), "deployment.max_latency_ms", "fast");
    }

    @Test
    void blueprintParser_wellFormedDeploymentLatency_parses() {
        assertThat(BlueprintParser.parse("""
            id = "org.example:minimal:1.0.0"

            [deployment]
            strategy = "canary"
            max_latency_ms = 250

            [[slices]]
            artifact = "org.example:service:1.0.0"
            """).isSuccess()).isTrue();
    }

    private static void assertRefusedWithAllowed(Result<?> result, String key, String raw, String allowed) {
        assertRefused(result, key, raw);
        result.onFailure(cause -> assertThat(cause.message()).contains(allowed));
    }

    /// Invalid VALUES are refused like invalid types (#1455): an unknown strategy used to read as
    /// ROLLING, an unknown override policy as STRENGTHEN_ONLY, an unknown consumer token as its default.
    @Test
    void blueprintParser_unknownStrategy_refusesNamingKeyAndAllowed() {
        var blueprint = """
            id = "org.example:minimal:1.0.0"

            [deployment]
            strategy = "%s"

            [[slices]]
            artifact = "org.example:service:1.0.0"
            """;

        assertRefusedWithAllowed(BlueprintParser.parse(blueprint.formatted("bluegreen")),
                                 "deployment.strategy",
                                 "bluegreen",
                                 "one of: rolling, canary, blue-green");
        assertThat(BlueprintParser.parse(blueprint.formatted("blue-green")).isSuccess()).isTrue();
        assertThat(BlueprintParser.parse(blueprint.formatted("blue_green")).isSuccess()).describedAs("blue_green alias").isTrue();
        assertThat(BlueprintParser.parse(blueprint.formatted("rolling")).isSuccess()).isTrue();
    }

    @Test
    void blueprintParser_unknownOverridePolicy_refusesNamingKeyAndAllowed() {
        var blueprint = """
            id = "org.example:minimal:1.0.0"

            [security]
            override_policy = "%s"

            [[slices]]
            artifact = "org.example:service:1.0.0"
            """;

        assertRefusedWithAllowed(BlueprintParser.parse(blueprint.formatted("loose")),
                                 "security.override_policy",
                                 "loose",
                                 "one of: strengthen_only, full, none");
        assertThat(BlueprintParser.parse(blueprint.formatted("full")).isSuccess()).isTrue();
        assertThat(BlueprintParser.parse(blueprint.formatted("none")).isSuccess()).describedAs("none policy").isTrue();
        assertThat(BlueprintParser.parse(blueprint.formatted("STRENGTHEN_ONLY")).isSuccess()).isTrue();
    }

    @Test
    void streamConfigParser_unknownConsumerTokens_areRefusedNamingKeyAndAllowed() {
        var consumer = """
            [streams.orders.consumers.billing]
            %s = "%s"
            """;

        assertRefusedWithAllowed(StreamConfigParser.parseConsumers(consumer.formatted("processing", "serial"), "orders"),
                                 "processing", "serial", "one of: ordered, parallel");
        assertRefusedWithAllowed(StreamConfigParser.parseConsumers(consumer.formatted("on_failure", "ignore"), "orders"),
                                 "on_failure", "ignore", "one of: retry, skip, stall");
        assertRefusedWithAllowed(StreamConfigParser.parseConsumers(consumer.formatted("read_preference", "closest"), "orders"),
                                 "read_preference", "closest", "governor, nearest, any-replica, linearizable");
        for (var control : List.of(List.of("processing", "ordered"), List.of("processing", "parallel"),
                                   List.of("on_failure", "retry"), List.of("on_failure", "skip"), List.of("on_failure", "stall"),
                                   List.of("read_preference", "governor"), List.of("read_preference", "nearest"),
                                   List.of("read_preference", "any-replica"), List.of("read_preference", "linearizable"),
                                   List.of("read_preference", "any"), List.of("read_preference", "replica"),
                                   List.of("read_preference", "follower"), List.of("read_preference", "follower-only"),
                                   List.of("read_preference", "linearizable-read"), List.of("read_preference", "strong-read"))) {
            assertThat(StreamConfigParser.parseConsumers(consumer.formatted(control.get(0), control.get(1)), "orders").isSuccess())
                .describedAs("%s = %s is a documented token", control.get(0), control.get(1))
                .isTrue();
        }
    }
}
