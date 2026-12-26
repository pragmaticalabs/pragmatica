// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream;

import io.netty.buffer.ByteBuf;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.resource.ResourceFactory;
import org.pragmatica.aether.resource.SpiResourceProvider;
import org.pragmatica.aether.slice.ProvisioningContext;
import org.pragmatica.aether.slice.RetentionDimensions;
import org.pragmatica.aether.slice.RetentionMode;
import org.pragmatica.aether.slice.RetentionPolicy;
import org.pragmatica.aether.slice.ReplicationContext;
import org.pragmatica.aether.slice.ReplicationFactors;
import org.pragmatica.aether.slice.ReplicationFactorsError;
import org.pragmatica.aether.slice.ReplicationWarning;
import org.pragmatica.aether.slice.StreamConfig;
import org.pragmatica.aether.slice.StreamPublisher;
import org.pragmatica.aether.slice.blueprint.StreamConfigParser;
import org.pragmatica.aether.slice.blueprint.StreamDeclarationError;
import org.pragmatica.aether.slice.stream.RingGeometry;
import org.pragmatica.aether.slice.stream.StreamResource;
import org.pragmatica.config.ConfigurationProvider;
import org.pragmatica.config.source.MapConfigSource;
import org.pragmatica.config.source.TomlConfigSource;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.serialization.Serializer;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;


/// #1549: a `[streams.X]` section is provisioned with exactly what deploy validation parsed.
///
/// Before #1549 the stream resource factories left binding to the generic record binder, which reads the
/// snake_case names of `StreamConfig`'s components and resolves anything it does not find from
/// `StreamConfig.DEFAULT`. Every documented key but `partitions` and `replicas` is spelled differently or
/// shaped differently (`retention` is a type plus a value, `max_event_size` a size string), so a section
/// declaring `min-sync-replicas = 2, max_event_size = "64KB"` was provisioned with `0` and `1 MiB`. What
/// each key bound to before the fix, for the record: `min-sync-replicas` → 0, `max_event_size` → 1 MiB,
/// `retention`/`retention_value`/`retention_mode`/`max_age`/`max_count`/`max_bytes` → the default
/// `RetentionPolicy`, `auto_offset_reset` → "earliest", `consistency` → EVENTUAL, `compression` → NONE,
/// `encryption_key_id` → none; `partitions` and `replicas` bound correctly because their spellings agree.
///
/// Every key here is declared with a NON-default value, so a single key falling back to its default is
/// visible in the assertion that covers it.
class StreamSectionBindingTest {
    /// #1564: the activation binder resolves the declared factors against the node\'s replication context.
    private static final ProvisioningContext BINDING_CONTEXT = ProvisioningContext.provisioningContext()
                                                                                  .withExtension(ReplicationContext.Source.class,
                                                                                                 ReplicationContext.Source.fixed(ReplicationContext.BUILT_IN));
    private static final String SECTION = "streams.orders";
    private static final String ALIAS = "orders";
    private static final RetentionPolicy DEFAULTS = RetentionPolicy.retentionPolicy();

    private static final String EVERY_KEY = """
            [streams.orders]
            version = "1.0.0"
            role = "producer"
            partitions = 3
            retention = "compound"
            retention_mode = "all"
            max_age = "2h"
            max_count = "5000"
            max_bytes = "8MB"
            max_event_size = "64KB"
            replication_factor = 3
            confirmation_factor = 2
            """;

    private static ConfigurationProvider providerOf(String toml) {
        return ConfigurationProvider.builder()
                                    .withSource(TomlConfigSource.tomlConfigSource(toml).unwrap())
                                    .build();
    }

    /// The TOML text as the file-backed layer plus `overlay` as a layer that is not file-backed: such a layer is not in
    /// `staticKeys()`, which is why the section's own key list never names what it supplies.
    private static ConfigurationProvider overlaidProviderOf(String toml, Map<String, String> overlay) {
        return ConfigurationProvider.builder()
                                    .withSource(TomlConfigSource.tomlConfigSource(toml).unwrap())
                                    .withSource(MapConfigSource.mapConfigSource("overlay", overlay, 100).unwrap())
                                    .build();
    }

    @Nested
    class EveryKeyReachesTheRuntime {
        @Test
        void streamPublisherFactory_bindsEveryDeclaredKey_fromTheSection() {
            assertEveryKeyBound(bindWith(new StreamPublisherFactory(), EVERY_KEY));
        }

        @Test
        void streamAccessFactory_bindsEveryDeclaredKey_fromTheSection() {
            assertEveryKeyBound(bindWith(new StreamAccessFactory(), EVERY_KEY));
        }

        @Test
        void countRetention_bindsItsValue() {
            var config = bindWith(new StreamPublisherFactory(), """
                    [streams.orders]
                    retention = "count"
                    retention_value = "4321"
                    """);

            assertThat(config.retention()).isEqualTo(RetentionPolicy.retentionPolicy(4321, Long.MAX_VALUE, Long.MAX_VALUE, RetentionMode.ANY)
                                                                    .withDeclared(RetentionDimensions.COUNT));
        }

        @Test
        void timeRetention_bindsItsValue() {
            var config = bindWith(new StreamPublisherFactory(), """
                    [streams.orders]
                    retention = "time"
                    retention_value = "5m"
                    """);

            assertThat(config.retention()).isEqualTo(RetentionPolicy.retentionPolicy(DEFAULTS.maxCount(), DEFAULTS.maxBytes(), 300_000L, RetentionMode.ANY)
                                                                    .withDeclared(RetentionDimensions.AGE));
        }

        @Test
        void sizeRetention_bindsItsValue() {
            var config = bindWith(new StreamPublisherFactory(), """
                    [streams.orders]
                    retention = "size"
                    retention_value = "2MB"
                    """);

            assertThat(config.retention()).isEqualTo(RetentionPolicy.retentionPolicy(DEFAULTS.maxCount(), 2L * 1024 * 1024, DEFAULTS.maxAgeMs(), RetentionMode.ANY)
                                                                    .withDeclared(RetentionDimensions.BYTES));
        }

        /// F4 (#3491): a TOML-declared stream's ring is sized by its declared count and bytes, as before this PR (the TOML
        /// path never took the declaration defaults for a declared key). EVERY_KEY declares count 5 000 and bytes 8 MB =
        /// 8 388 608: floor = 64 + 24 x 5 000 + min(8 388 608, 256 KiB) = 64 + 120 000 + 262 144 = 382 208; cap =
        /// 64 + 120 000 + 8 388 608 = 8 508 672.
        @Test
        void declaredToml_ringFloorAndCapEqualTheDeclaredValues() {
            var retention = bindWith(new StreamPublisherFactory(), EVERY_KEY).retention();

            assertThat(OffHeapRingBuffer.floorBytes(retention.maxCount(), retention.maxBytes())).isEqualTo(382_208L);
            assertThat(OffHeapRingBuffer.capBytes(retention.maxCount(), retention.maxBytes())).isEqualTo(8_508_672L);
        }

        private static void assertEveryKeyBound(StreamConfig config) {
            assertThat(config.name()).isEqualTo(ALIAS);
            assertThat(config.partitions()).isEqualTo(3);
            assertThat(config.retention()).isEqualTo(RetentionPolicy.retentionPolicy(5000, 8L * 1024 * 1024, 7_200_000L, RetentionMode.ALL)
                                                                    .withDeclared(RetentionDimensions.retentionDimensions(true, true, true)));
            assertThat(config.maxEventSizeBytes()).isEqualTo(64L * 1024);
            assertThat(config.replicationFactor()).isEqualTo(3);
            assertThat(config.confirmationFactor()).isEqualTo(2);
        }
    }

    /// #2201 E-02 (spec 3.2 item 9, NT-13): the keys that parse but have no runtime effect are refused here as the deploy
    /// validator refuses them, through the one `InertKeyRules` table, naming the key. Before, the binder took every one.
    @Nested
    class InertKeysAreRefused {
        @Test
        void eachInertStreamKey_isRefused_namingIt() {
            for (var line : List.of("auto_offset_reset = \"latest\"",
                                    "consistency = \"strong\"",
                                    "compression = \"lz4\"",
                                    "encryption_key_id = \"orders-key\"")) {
                assertRefused("[streams.orders]\n" + line + "\n", line.substring(0, line.indexOf(' ')));
            }
        }

        @Test
        void eachInertConsumerKey_isRefused_namingIt() {
            for (var line : List.of("batch_size = 50",
                                    "processing = \"parallel\"",
                                    "on_failure = \"skip\"",
                                    "checkpoint_interval = \"5s\"",
                                    "max_retries = 9",
                                    "dead_letter = \"orders-dlq\"",
                                    "read_preference = \"replica\"")) {
                assertRefused("[streams.orders]\n\n[streams.orders.consumers.billing]\n" + line + "\n", line.substring(0, line.indexOf(' ')));
            }
        }

        /// #3495 item 1 tripwire (ENABLED, current behaviour): a `[retention]` / `[hot]` key reaches activation without the
        /// validator and is refused as inert, naming the key. Design arm below.
        @Test
        void declarationRetentionAndHotKeys_areRefused_namingThem() {
            assertRefused("[streams.orders]\n[streams.orders.retention]\nmax_bytes = \"2GB\"\n", "retention.max_bytes");
            assertRefused("[streams.orders]\n[streams.orders.hot]\nmax_count = 10000\n", "hot.max_count");
        }

        /// #3520: a `[hot]` or `[retention]` key supplied by a layer that is not a TOML file (environment, system property, KV) is
        /// refused as the file-backed one is: the gate asks the section view the parser reads, not the static key list. The
        /// control proves the overlay layer reaches the binder at all.
        @Test
        void declarationKeysFromAnOverlayLayer_areRefused_namingThem() {
            assertRefusedWithOverlay("[streams.orders]\n", Map.of("streams.orders.hot.max_count", "10000"), "hot.max_count");
            assertRefusedWithOverlay("[streams.orders]\n", Map.of("streams.orders.retention.max_bytes", "2GB"), "retention.max_bytes");
            assertRefusedWithOverlay("[streams.orders]\n[streams.orders.retention]\nmax_age = \"1h\"\n",
                                     Map.of("streams.orders.retention.max_bytes", "2GB"),
                                     "retention.max_bytes");
        }

        @Test
        void anOverlayKeyThatIsNotInert_bindsThroughTheSameProvider() {
            var bound = StreamSectionBinding.bindStreamSection(overlaidProviderOf("[streams.orders]\n", Map.of("streams.orders.partitions", "3")),
                                                               SECTION,
                                                               BINDING_CONTEXT)
                                            .onFailure(cause -> fail(cause.message()))
                                            .unwrap();

            assertThat(bound.partitions()).isEqualTo(3);
        }

        @Disabled("#3334: enable when the [retention] and [hot] keys are wired, and delete the tripwire above")
        @Test
        void declarationRetentionAndHotKeys_bind_onceWired() {
            var toml = "[streams.orders]\n[streams.orders.retention]\nmax_bytes = \"2GB\"\n[streams.orders.hot]\nmax_count = 10000\n";

            assertThat(StreamSectionBinding.bindStreamSection(providerOf(toml), SECTION, BINDING_CONTEXT).isSuccess()).isTrue();
        }

        /// The consumer defaults are not inert values: a section that spells them out binds.
        @Test
        void consumerKeysAtTheirDefaults_bind() {
            var toml = """
                    [streams.orders]

                    [streams.orders.consumers.billing]
                    batch_size = 1
                    processing = "ordered"
                    on_failure = "retry"
                    checkpoint_interval = "1s"
                    max_retries = 3
                    read_preference = "governor"
                    """;

            assertThat(StreamSectionBinding.bindStreamSection(providerOf(toml), SECTION, BINDING_CONTEXT).isSuccess()).isTrue();
        }

        private static void assertRefusedWithOverlay(String toml, Map<String, String> overlay, String key) {
            StreamSectionBinding.bindStreamSection(overlaidProviderOf(toml, overlay), SECTION, BINDING_CONTEXT)
                                .onSuccess(config -> fail("`" + key + "` from an overlay layer has no runtime effect and must be refused, yet bound: " + config))
                                .onFailure(cause -> assertThat(cause).isInstanceOf(StreamDeclarationError.InertKeysRefused.class))
                                .onFailure(cause -> assertThat(cause.message()).contains(key + " = "));
        }

        private static void assertRefused(String toml, String key) {
            StreamSectionBinding.bindStreamSection(providerOf(toml), SECTION, BINDING_CONTEXT)
                                .onSuccess(config -> fail("`" + key + "` has no runtime effect and must be refused, yet bound: " + config))
                                .onFailure(cause -> assertThat(cause).isInstanceOf(StreamDeclarationError.InertKeysRefused.class))
                                .onFailure(cause -> assertThat(cause.message()).contains(key));
        }
    }

    /// #1549 blast radius: `time` and `size` retention never reached the runtime before, and built a ring with an
    /// unbounded count that stream creation could not allocate (it threw IndexOutOfBoundsException). Each form a
    /// shipped example or fixture declares must bind to a config a manager can create.
    @Nested
    class EveryRetentionFormCreates {
        @Test
        void timeRetention_bindsAndCreates() {
            assertCreates("""
                    [streams.orders]
                    partitions = 4
                    retention = "time"
                    retention_value = "5m"
                    max_event_size = "64KB"
                    """);
        }

        @Test
        void sizeRetention_bindsAndCreates() {
            assertCreates("""
                    [streams.orders]
                    retention = "size"
                    retention_value = "64MB"
                    """);
        }

        @Test
        void compoundRetentionWithoutMaxCount_bindsAndCreates() {
            assertCreates("""
                    [streams.orders]
                    retention = "compound"
                    max_age = "1h"
                    """);
        }

        /// The shipped example, read from the repository, not copied: its `retention = "time"`, `"5m"` must
        /// resolve to 5 minutes with the default count and byte caps, and its stream must create.
        @Test
        void notificationHubExample_streamsResolveAndCreate() throws IOException {
            var service = Files.readString(Path.of("../../examples/notification-hub/notification-service/src/main/resources/resources.toml"));
            var expected = RetentionPolicy.retentionPolicy(DEFAULTS.maxCount(), DEFAULTS.maxBytes(), 300_000L, RetentionMode.ANY)
                                          .withDeclared(RetentionDimensions.AGE);
            var config = bindWith(new StreamPublisherFactory(), service, "streams.notifications");

            System.out.println("#1549 notification-hub resolved retention: " + config.retention() + " maxEventSizeBytes=" + config.maxEventSizeBytes());
            assertThat(config.retention()).isEqualTo(expected);
            assertThat(config.maxEventSizeBytes()).isEqualTo(64L * 1024);
            assertCreates(service, "streams.notifications", "notifications");

            for (var consumer : List.of("notification-analytics", "notification-emailer")) {
                var toml = Files.readString(Path.of("../../examples/notification-hub/" + consumer + "/src/main/resources/resources.toml"));
                assertThat(bindWith(new StreamAccessFactory(), toml, "streams.notifications").retention()).isEqualTo(expected);
            }
        }

        /// The ring is sized from the hot window, not retention: a retention count past the index bound is accepted, and the
        /// ring is the default window. The index refusal now reads the hot-window count (`StreamRingWindowTest$CountBound`).
        @Test
        void unboundedRetentionCount_isAccepted_andTheRingIsTheDefaultWindow() {
            var manager = StreamPartitionManager.streamPartitionManager(Long.MAX_VALUE);
            try {
                var config = bindWith(new StreamPublisherFactory(), """
                        [streams.orders]
                        retention = "compound"
                        max_count = "9223372036854775807"
                        """);

                manager.createStream(config)
                       .onFailure(cause -> fail("a retention count no longer sizes the ring: " + cause.message()));
                assertDefaultWindow(manager, config.name());
            } finally {
                manager.close();
            }
        }

        private static void assertCreates(String toml) {
            assertCreates(toml, SECTION, ALIAS);
        }

        private static void assertCreates(String toml, String section, String alias) {
            var manager = StreamPartitionManager.streamPartitionManager(128L * 1024 * 1024);
            try {
                manager.createStream(bindWith(new StreamPublisherFactory(), toml, section))
                       .onFailure(cause -> fail("stream creation failed: " + cause.message()));
                assertThat(manager.streamInfo(alias).isPresent()).isTrue();
            } finally {
                manager.close();
            }
        }
    }

    /// #1549, per bound: every bound a `time`/`size`/`compound` form does not declare resolves to the
    /// RetentionPolicy default, and every bound the engine cannot honour is refused as a typed Result —
    /// never a throw out of the ring build.
    @Nested
    class RetentionBounds {
        @Test
        void compoundDeclaringOnlyCount_defaultsBytesAndAge() {
            assertThat(retentionOf("retention = \"compound\"\nmax_count = \"500\""))
                .isEqualTo(RetentionPolicy.retentionPolicy(500, DEFAULTS.maxBytes(), DEFAULTS.maxAgeMs(), RetentionMode.ANY)
                                          .withDeclared(RetentionDimensions.COUNT));
        }

        @Test
        void compoundDeclaringOnlyBytes_defaultsCountAndAge() {
            assertThat(retentionOf("retention = \"compound\"\nmax_bytes = \"8MB\""))
                .isEqualTo(RetentionPolicy.retentionPolicy(DEFAULTS.maxCount(), 8L * 1024 * 1024, DEFAULTS.maxAgeMs(), RetentionMode.ANY)
                                          .withDeclared(RetentionDimensions.BYTES));
        }

        @Test
        void compoundDeclaringOnlyAge_defaultsCountAndBytes() {
            assertThat(retentionOf("retention = \"compound\"\nmax_age = \"2h\""))
                .isEqualTo(RetentionPolicy.retentionPolicy(DEFAULTS.maxCount(), DEFAULTS.maxBytes(), 7_200_000L, RetentionMode.ANY)
                                          .withDeclared(RetentionDimensions.AGE));
        }

        /// The parser refuses these first (StreamConfigParserTest); the engine backstop refuses the same bounds
        /// on a config built by any other path, typed, never a throw out of the ring build.
        @Test
        void engineBackstop_zeroCount_isRefusedTyped() {
            assertEngineRefuses(RetentionPolicy.retentionPolicy(0, DEFAULTS.maxBytes(), DEFAULTS.maxAgeMs()),
                                new StreamError.RetentionBoundInvalid(ALIAS, "max_count", 0));
        }

        @Test
        void engineBackstop_negativeCount_isRefusedTyped() {
            assertEngineRefuses(RetentionPolicy.retentionPolicy(-5, DEFAULTS.maxBytes(), DEFAULTS.maxAgeMs()),
                                new StreamError.RetentionBoundInvalid(ALIAS, "max_count", -5));
        }

        @Test
        void engineBackstop_zeroBytes_isRefusedTyped() {
            assertEngineRefuses(RetentionPolicy.retentionPolicy(DEFAULTS.maxCount(), 0, DEFAULTS.maxAgeMs()),
                                new StreamError.RetentionBoundInvalid(ALIAS, "max_bytes", 0));
        }

        @Test
        void engineBackstop_negativeAge_isRefusedTyped() {
            assertEngineRefuses(RetentionPolicy.retentionPolicy(DEFAULTS.maxCount(), DEFAULTS.maxBytes(), -1),
                                new StreamError.RetentionBoundInvalid(ALIAS, "max_age", -1));
        }

        @Test
        void bindTimeRefusal_isTheParsersTypedCause() {
            new StreamPublisherFactory().sectionBinder()
                                        .onEmpty(() -> fail("stream factories must bind their own section"))
                                        .onPresent(binder -> binder.bind(providerOf(compound("max_count = \"0\"")), SECTION, BINDING_CONTEXT)
                                                                   .onSuccess(config -> fail("count 0 must be refused, bound " + config))
                                                                   .onFailure(cause -> assertThat(cause).isEqualTo(new StreamDeclarationError.ValueOutOfRange(ALIAS,
                                                                                                                                                              "max_count",
                                                                                                                                                              "0",
                                                                                                                                                              1))));
        }

        /// A retention count one past the old one-segment index bound is accepted: retention no longer sizes the ring.
        @Test
        void retentionCountOnePastTheIndexableCapacity_isAccepted_andTheRingIsTheDefaultWindow() {
            assertAcceptedAtTheDefaultWindow("max_count = \"" + (OffHeapRingBuffer.MAX_CAPACITY + 1) + "\"");
        }

        /// A retention count at the old index bound is accepted: the ring is the default window, which the budget affords.
        @Test
        void retentionCountAtTheIndexableCapacity_isAccepted_andTheRingIsTheDefaultWindow() {
            assertAcceptedAtTheDefaultWindow("max_count = \"" + OffHeapRingBuffer.MAX_CAPACITY + "\"");
        }

        @Test
        void declaredUnboundedBytesAndAge_create() {
            var manager = StreamPartitionManager.streamPartitionManager(128L * 1024 * 1024);
            try {
                manager.createStream(bindWith(new StreamPublisherFactory(),
                                              compound("max_bytes = \"9223372036854775807\"\nmax_age = \"9223372036854775807\"")))
                       .onFailure(cause -> fail("declared unbounded bytes/age must create: " + cause.message()));
            } finally {
                manager.close();
            }
        }

        private static RetentionPolicy retentionOf(String retentionLines) {
            return bindWith(new StreamPublisherFactory(), "[streams.orders]\n" + retentionLines + "\n").retention();
        }

        private static String compound(String lines) {
            return "[streams.orders]\nretention = \"compound\"\n" + lines + "\n";
        }

        private static void assertEngineRefuses(RetentionPolicy retention, Cause expected) {
            var defaults = StreamConfig.streamConfig(ALIAS);
            var config = StreamConfig.streamConfig(ALIAS,
                                                   1,
                                                   retention,
                                                   defaults.autoOffsetReset(),
                                                   defaults.maxEventSizeBytes(),
                                                   defaults.consistencyMode(),
                                                   defaults.replicationFactor(),
                                                   defaults.confirmationFactor(),
                                                   defaults.compression(),
                                                   defaults.encryptionKeyId());
            var manager = StreamPartitionManager.streamPartitionManager(128L * 1024 * 1024);
            try {
                manager.createStream(config)
                       .onSuccess(_ -> fail("expected " + expected))
                       .onFailure(cause -> assertThat(cause).isEqualTo(expected));
            } finally {
                manager.close();
            }
        }

        private static void assertAcceptedAtTheDefaultWindow(String boundLine) {
            var manager = StreamPartitionManager.streamPartitionManager(128L * 1024 * 1024);
            try {
                manager.createStream(bindWith(new StreamPublisherFactory(), compound(boundLine)))
                       .onFailure(cause -> fail("a retention count no longer sizes the ring: " + cause.message()));
                assertDefaultWindow(manager, ALIAS);
            } finally {
                manager.close();
            }
        }
    }

    private static void assertDefaultWindow(StreamPartitionManager manager, String stream) {
        var ring = manager.partitionBuffer(stream, 0)
                          .onEmpty(() -> fail("no ring for " + stream))
                          .unwrap();

        assertThat(ring.controlBytes()).as("the index is the default window's")
                                       .isEqualTo(RingGeometry.HEADER_SIZE + RingGeometry.INDEX_ENTRY_SIZE * RingGeometry.HOT_WINDOW_ENTRIES);
    }

    /// v1557 probed two cases where deploy (TOML text) and activation (flattened provider) disagreed; both views
    /// now refuse them with the same typed cause.
    @Nested
    class DeployAndActivationRefuseAlike {
        @Test
        void quotedDottedKey_isRefusedAtBoth() {
            var toml = """
                    [streams.orders]
                    version = "1.0.0"
                    "retention.value" = "5"
                    """;

            assertBothRefuseWith(toml, StreamDeclarationError.UnknownStreamKeys.class);
        }

        /// `retention` is a known sub-section since #3333, so what is refused here is `retention.value`: a key that
        /// sub-section does not read.
        @Test
        void unknownKeyInAKnownSubSection_isRefusedAtBoth() {
            var toml = """
                    [streams.orders]
                    version = "1.0.0"

                    [streams.orders.retention]
                    value = "5"
                    """;

            assertBothRefuseWith(toml, StreamDeclarationError.UnknownStreamKeys.class);
        }

        /// `storage` is no sub-section of a stream: a wholly unknown sub-table (the in-memory streams work reads it later).
        @Test
        void unknownSubTable_isRefusedAtBoth() {
            var toml = """
                    [streams.orders]
                    version = "1.0.0"

                    [streams.orders.storage]
                    kind = "memory"
                    """;

            assertBothRefuseWith(toml, StreamDeclarationError.UnknownStreamKeys.class);
        }

        @Test
        void fractionalPartitions_isNotAnIntegerAtBoth() {
            assertBothRefuseWith("[streams.orders]\nversion = \"1.0.0\"\npartitions = 3.0\n", StreamDeclarationError.NotAnInteger.class);
        }

        @Test
        void partitionsBeyondTheIntRange_isNotAnIntegerAtBoth() {
            assertBothRefuseWith("[streams.orders]\nversion = \"1.0.0\"\npartitions = 2147483648\n", StreamDeclarationError.NotAnInteger.class);
        }

        private static void assertBothRefuseWith(String toml, Class<? extends Cause> expected) {
            StreamConfigParser.parseResources(toml, ReplicationFactors.BUILT_IN)
                              .onSuccess(resources -> fail("deploy must refuse, parsed " + resources))
                              .onFailure(cause -> assertThat(cause).as("deploy").isInstanceOf(expected));
            new StreamPublisherFactory().sectionBinder()
                                        .onEmpty(() -> fail("stream factories must bind their own section"))
                                        .onPresent(binder -> binder.bind(providerOf(toml), SECTION, BINDING_CONTEXT)
                                                                   .onSuccess(config -> fail("activation must refuse, bound " + config))
                                                                   .onFailure(cause -> assertThat(cause).as("activation").isInstanceOf(expected)));
        }
    }

    /// With no slice configuration provider, a section-binding factory is refused typed — never handed to the
    /// record binder, which would default the section silently.
    @Nested
    class NoProviderIsRefused {
        @Test
        void provide_withoutAComposite_refusesTyped_andNeverConsultsTheRecordBinder() {
            var manager = StreamPartitionManager.streamPartitionManager(Long.MAX_VALUE);
            var recordBinderCalls = new java.util.concurrent.atomic.AtomicInteger();
            var provider = SpiResourceProvider.spiResourceProvider(List.of(new StreamPublisherFactory()),
                                                                   (_, _) -> {
                                                                       recordBinderCalls.incrementAndGet();
                                                                       return Result.success(StreamConfig.DEFAULT);
                                                                   });
            var context = ProvisioningContext.provisioningContext()
                                             .withExtension(StreamPartitionManager.class, manager)
                                             .withExtension(ReplicationContext.Source.class, ReplicationContext.Source.fixed(ReplicationContext.BUILT_IN))
                                             .withExtension(Serializer.class, identitySerializer());
            try {
                provider.provide(StreamPublisher.class, SECTION, context)
                        .await()
                        .onSuccess(_ -> fail("must refuse without a configuration provider"))
                        .onFailure(cause -> assertThat(cause.message()).contains("configuration provider"));

                assertThat(recordBinderCalls.get()).as("the record binder must not be consulted").isZero();
            } finally {
                manager.close();
            }
        }
    }

    /// One source of truth: the deploy-time parse of the blueprint text and the activation-time bind of the
    /// same section produce the same config.
    @Nested
    class DeployAndRuntimeAgree {
        @Test
        void deployParse_and_runtimeBind_produceTheSameConfig() {
            var deployed = StreamConfigParser.parseResources(EVERY_KEY, ReplicationFactors.BUILT_IN)
                                             .map(resources -> ((StreamResource.Owned) resources.get(ALIAS)).config())
                                             .onFailure(cause -> fail(cause.message()))
                                             .unwrap();

            assertThat(bindWith(new StreamPublisherFactory(), EVERY_KEY)).isEqualTo(deployed);
        }
    }

    /// A key nothing reads is refused at activation too — the path a section reaches when deploy validation
    /// never saw it (a config-only change) — rather than resolved to a default.
    @Nested
    class UnreadKeysFailLoudly {
        /// Ruling 596bdfd072 (Q1): stream keys are snake_case; the dashed spelling is refused, naming the snake_case key.
        @Test
        void dashedKey_isRefused_namingTheSnakeCaseSpelling() {
            var toml = """
                    [streams.orders]
                    max-event-size = "64KB"
                    """;

            new StreamPublisherFactory().sectionBinder()
                                        .onEmpty(() -> fail("stream factories must bind their own section"))
                                        .onPresent(binder -> binder.bind(providerOf(toml), SECTION, BINDING_CONTEXT)
                                                                   .onSuccess(config -> fail("dashed key must be refused, bound " + config))
                                                                   .onFailure(cause -> assertThat(cause).isInstanceOf(StreamDeclarationError.UnknownStreamKeys.class))
                                                                   .onFailure(cause -> assertThat(cause.message()).contains("'max-event-size'")
                                                                                                                  .contains("did you mean 'max_event_size'")));
        }

        @Test
        void snakeCaseKey_isAccepted_andReachesTheRuntimeConfig() {
            var toml = """
                    [streams.orders]
                    max_event_size = "64KB"
                    """;

            new StreamPublisherFactory().sectionBinder()
                                        .onEmpty(() -> fail("stream factories must bind their own section"))
                                        .onPresent(binder -> binder.bind(providerOf(toml), SECTION, BINDING_CONTEXT)
                                                                   .onFailure(cause -> fail(cause.message()))
                                                                   .onSuccess(config -> assertThat(config.maxEventSizeBytes()).isEqualTo(64L * 1024)));
        }

        /// #1564: the removed replication keys are refused at activation too, naming their replacement.
        @Test
        void removedReplicationKey_isRefused_namingItsReplacement() {
            new StreamPublisherFactory().sectionBinder()
                                        .onEmpty(() -> fail("stream factories must bind their own section"))
                                        .onPresent(binder -> binder.bind(providerOf("""
                                                                                    [streams.orders]
                                                                                    min-sync-replicas = 2
                                                                                    """), SECTION, BINDING_CONTEXT)
                                                                   .onSuccess(config -> fail("removed key must be refused, bound " + config))
                                                                   .onFailure(cause -> assertThat(cause.message()).contains("did you mean 'confirmation_factor'")));
        }

        @Test
        void nonIntegerValue_isRefused_notDefaulted() {
            var toml = """
                    [streams.orders]
                    confirmation_factor = "two"
                    """;

            new StreamPublisherFactory().sectionBinder()
                                        .onEmpty(() -> fail("stream factories must bind their own section"))
                                        .onPresent(binder -> binder.bind(providerOf(toml), SECTION, BINDING_CONTEXT)
                                                                   .onSuccess(config -> fail("non-integer must be refused, bound " + config)));
        }

        @Test
        void consumerSubSection_isNotAKeyOfTheStreamSection() {
            var config = bindWith(new StreamPublisherFactory(), """
                    [streams.orders]
                    partitions = 2

                    [streams.orders.consumers.billing]
                    batch_size = 1
                    """);

            // At its default: a non-default consumer key is refused as inert (#2201 E-02, InertKeysAreRefused).
            assertThat(config.partitions()).isEqualTo(2);
        }
    }

    /// #1564 at ACTIVATION (v1680 V1/V5): the node-side bind applies the same core-count check and raises the same
    /// warnings deploy validation does, whatever deploy saw — the committed cluster config may have changed since.
    @Nested
    class ActivationReplicationChecks {
        private static final ProvisioningContext THREE_CORES = ProvisioningContext.provisioningContext()
                                                                                  .withExtension(ReplicationContext.Source.class,
                                                                                                 ReplicationContext.Source.fixed(ReplicationContext.replicationContext(ReplicationFactors.BUILT_IN,
                                                                                                                                                                       3)));

        /// V1: a declared replication_factor above the DESIRED core count is refused at activation, typed.
        @Test
        void bind_factorAboveTheDesiredCoreCount_isRefused() {
            new StreamPublisherFactory().sectionBinder()
                                        .onEmpty(() -> fail("stream factories must bind their own section"))
                                        .onPresent(binder -> binder.bind(providerOf("""
                                                                                    [streams.orders]
                                                                                    replication_factor = 5
                                                                                    """), SECTION, THREE_CORES)
                                                                   .onSuccess(config -> fail("RF 5 on 3 cores must be refused, bound " + config))
                                                                   .onFailure(cause -> assertThat(cause).isEqualTo(new StreamDeclarationError.ReplicationRefused(ALIAS,
                                                                                                                                                                 new ReplicationFactorsError.ExceedsCoreCount(5,
                                                                                                                                                                                                              3)))));
        }

        /// N8: a node that supplies no replication context refuses the bind with a TYPED cause naming the alias,
        /// never resolving the section against a guessed default.
        @Test
        void bind_withoutAReplicationSource_isRefusedTyped() {
            new StreamPublisherFactory().sectionBinder()
                                        .onEmpty(() -> fail("stream factories must bind their own section"))
                                        .onPresent(binder -> binder.bind(providerOf("""
                                                                                    [streams.orders]
                                                                                    partitions = 2
                                                                                    """), SECTION, ProvisioningContext.provisioningContext())
                                                                   .onSuccess(config -> fail("no replication source must be refused, bound " + config))
                                                                   .onFailure(cause -> assertThat(cause).isEqualTo(new StreamDeclarationError.ReplicationContextUnavailable(ALIAS))));
        }

        /// #1564 / #1617 (R10): the same warnings are raised as `replication-policy-warning` operator warnings through
        /// the sink the node supplies in the provisioning context, so they reach the cluster event log.
        @Test
        void bind_declaredFactorBelowThree_raisesAReplicationPolicyOperatorWarning() {
            var events = new java.util.concurrent.CopyOnWriteArrayList<org.pragmatica.utility.warning.OperatorWarning>();
            var context = THREE_CORES.withExtension(org.pragmatica.utility.warning.OperatorWarningSink.class,
                                                    org.pragmatica.utility.warning.OperatorWarningSink.handingOffTo(events::add));

            new StreamPublisherFactory().sectionBinder()
                                        .onEmpty(() -> fail("stream factories must bind their own section"))
                                        .onPresent(binder -> binder.bind(providerOf("""
                                                                                    [streams.orders]
                                                                                    replication_factor = 1
                                                                                    """), SECTION, context)
                                                                   .onFailure(cause -> fail(cause.message())));
            var deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(2);

            while (events.size() < 3 && System.nanoTime() < deadline) {
                Thread.onSpinWait();
            }

            assertThat(events).as("RF 1 declared raises all three warnings").hasSize(3);
            assertThat(events).allSatisfy(event -> assertThat(event.subject()).isEqualTo("stream 'orders'"));
            // The LOUD RF-below-3 warning has its own CRITICAL code (v1680 N-r3-2); the other two share the policy code.
            assertThat(events.stream().map(org.pragmatica.utility.warning.OperatorWarning::code))
                .containsExactlyInAnyOrder(org.pragmatica.utility.warning.OperatorWarningCode.REPLICATION_FACTOR_BELOW_THREE,
                                           org.pragmatica.utility.warning.OperatorWarningCode.REPLICATION_POLICY_WARNING,
                                           org.pragmatica.utility.warning.OperatorWarningCode.REPLICATION_POLICY_WARNING);
            assertThat(events).filteredOn(event -> event.code() == org.pragmatica.utility.warning.OperatorWarningCode.REPLICATION_FACTOR_BELOW_THREE)
                              .singleElement()
                              .satisfies(event -> assertThat(event.message()).contains(ReplicationWarning.FACTOR_BELOW_THREE.code()));
        }

        /// V5: the declaration's warnings are LOGGED at activation — the LOUD RF-below-3 warning among them.
        @Test
        void bind_declaredFactorBelowThree_logsTheLoudWarning() {
            var warnings = new java.util.concurrent.CopyOnWriteArrayList<String>();
            var detach = LogCapture.warningsOf(StreamSectionBinding.class, warnings);

            try {
                bindWith(new StreamPublisherFactory(), """
                        [streams.orders]
                        replication_factor = 1
                        """);
            } finally {
                detach.run();
            }

            // #1617: OperatorWarnings.raise prefixes the site's template with the operator-warning code, and logs at the
            // code's level: the LOUD RF-below-3 warning under its own CRITICAL code (an ERROR line, v1680 N-r3-2).
            assertThat(warnings).anySatisfy(line -> assertThat(line).startsWith("[replication-factor-below-three] LOUD: ")
                                                                    .contains(ReplicationWarning.FACTOR_BELOW_THREE.code())
                                                                    .contains("stream 'orders'"));
            assertThat(warnings).anySatisfy(line -> assertThat(line).startsWith("[replication-policy-warning] stream replication warning [")
                                                                    .contains(ReplicationWarning.CONFIRMATION_EQUALS_FACTOR.code()));
        }
    }

    /// The full activation seam: [SpiResourceProvider] binds a stream resource's config with the factory's
    /// own binder over the slice's configuration provider, and the stream is created with the declared
    /// `confirmation_factor` (pre-#1564 `min-sync-replicas`, which the record binder dropped to `0`).
    @Nested
    class ThroughTheResourceProvider {
        @Test
        void provide_bindsWithTheFactorySectionBinder_andTheManagerHoldsTheDeclaredMinSync() {
            var manager = StreamPartitionManager.streamPartitionManager(Long.MAX_VALUE);
            var capturing = new CapturingPublisherFactory();
            var provider = SpiResourceProvider.spiResourceProvider(List.of(capturing),
                                                                   (_, _) -> Result.success(StreamConfig.DEFAULT));
            var context = ProvisioningContext.provisioningContext()
                                             .withExtension(StreamPartitionManager.class, manager)
                                             .withExtension(ReplicationContext.Source.class, ReplicationContext.Source.fixed(ReplicationContext.BUILT_IN))
                                             .withExtension(Serializer.class, identitySerializer())
                                             .withExtension(ConfigurationProvider.class, providerOf("""
                                                     [streams.orders]
                                                     partitions = 2
                                                     retention = "count"
                                                     retention_value = "1000"
                                                     max_event_size = "64KB"
                                                     replication_factor = 3
                                                     confirmation_factor = 2
                                                     """));
            try {
                provider.provide(StreamPublisher.class, SECTION, context)
                        .await()
                        .onFailure(cause -> fail("provisioning failed: " + cause.message()));

                assertThat(capturing.seen).hasSize(1);
                var bound = capturing.seen.getFirst();
                assertThat(bound.confirmationFactor()).isEqualTo(2);
                assertThat(bound.maxEventSizeBytes()).isEqualTo(64L * 1024);
                assertThat(bound.retention().maxCount()).isEqualTo(1000L);
                assertThat(manager.confirmationFactorFor(ALIAS)).isEqualTo(2);
            } finally {
                manager.close();
            }
        }
    }

    private static StreamConfig bindWith(ResourceFactory<?, StreamConfig> factory, String toml) {
        return bindWith(factory, toml, SECTION);
    }

    private static StreamConfig bindWith(ResourceFactory<?, StreamConfig> factory, String toml, String section) {
        return factory.sectionBinder()
                      .map(binder -> binder.bind(providerOf(toml), section, BINDING_CONTEXT))
                      .or(() -> fail("stream factories must bind their own section"))
                      .onFailure(cause -> fail(cause.message()))
                      .unwrap();
    }

    /// Delegates everything to the real [StreamPublisherFactory] — including its section binder, which is
    /// what is under test — and records the config the provider handed to `provision`.
    private static final class CapturingPublisherFactory implements ResourceFactory<StreamPublisher, StreamConfig> {
        private final StreamPublisherFactory delegate = new StreamPublisherFactory();
        private final List<StreamConfig> seen = new ArrayList<>();

        @Override
        public Class<StreamPublisher> resourceType() {
            return delegate.resourceType();
        }

        @Override
        public Class<StreamConfig> configType() {
            return delegate.configType();
        }

        @Override
        public Promise<StreamPublisher> provision(StreamConfig config) {
            return delegate.provision(config);
        }

        @Override
        public Promise<StreamPublisher> provision(StreamConfig config, ProvisioningContext context) {
            seen.add(config);

            return delegate.provision(config, context);
        }

        @Override
        public Option<SectionBinder<StreamConfig>> sectionBinder() {
            return delegate.sectionBinder();
        }
    }

    private static Serializer identitySerializer() {
        return new Serializer() {
            @SuppressWarnings("unchecked") @Override public <T> byte[] encode(T object) {return (byte[]) object;}

            @Override public <T> void write(ByteBuf byteBuf, T object) {byteBuf.writeBytes((byte[]) object);}
        };
    }
}
