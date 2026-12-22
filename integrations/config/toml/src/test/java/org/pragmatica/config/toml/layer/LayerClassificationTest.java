// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.config.toml.layer;

import java.util.List;
import java.util.Map;

import org.pragmatica.config.toml.TomlParser;
import org.pragmatica.lang.Result;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;


/// #3922 C-3922-2 -- [ConfigLayer#open] classifies every section of a document: registered -> typed;
/// removed or belonging elsewhere -> refused with its note; inside a fixed section an unregistered key
/// refuses; a free-map section accepts any key (read only as scalars, through one accessor); a section
/// not registered is admitted as resource-bound when the layer opted in, unless its name is a near-miss
/// of a registered section name (then it refuses with "did you mean"). A layer that did not opt in
/// refuses every unregistered section.
class LayerClassificationTest {
    private static final LayerBuilder NODE = ConfigLayer.builder("node");
    private static final KeyScope CONSENSUS = NODE.section("consensus");
    private static final ConfigKey<Integer> QUORUM = CONSENSUS.integer("quorum");
    private static final KeyScope TIMEOUTS = NODE.section("timeouts");
    private static final ConfigKey<Integer> CONNECT = TIMEOUTS.integer("connect");
    private static final KeyScope CLUSTER = NODE.section("cluster");
    private static final ConfigKey<Integer> NODES = CLUSTER.integer("nodes");
    private static final TableKey CREDENTIALS = NODE.freeMap("cloud.credentials");
    private static final TableKey COMPUTE = NODE.freeMap("cloud.compute");
    private static final TableKey STORAGE_CACHE = NODE.freeMap("storage.cache");
    private static final KeyScope STORAGE = NODE.openSection("storage.*");
    private static final ConfigKey<String> STORAGE_PATH = STORAGE.string("path");
    private static final ConfigLayer NODE_LAYER = registerRemoved().admitResourceBound().build();

    private static final LayerBuilder STRICT = ConfigLayer.builder("strict");
    private static final TableKey STRICT_FREE = STRICT.freeMap("cloud.credentials");
    private static final ConfigLayer STRICT_LAYER = strict().build();

    private static final LayerBuilder INSTANCED = ConfigLayer.builder("instanced");
    private static final KeyScope SOURCES = INSTANCED.openSection("cloud.sources.*");
    private static final ConfigKey<String> SOURCE_PROVIDER = SOURCES.string("provider");
    private static final TableKey SOURCE_CREDENTIALS = INSTANCED.freeMap("cloud.sources.*.credentials");
    private static final ConfigLayer INSTANCED_LAYER = INSTANCED.build();

    private static final LayerBuilder LIMITS = ConfigLayer.builder("limits");
    private static final ConfigLayer LIMITS_LAYER = limits().build();

    private static final LayerBuilder DOTTED = ConfigLayer.builder("dotted");
    private static final KeyScope ENDPOINTS = DOTTED.openSection("endpoints.**");
    private static final ConfigKey<String> ENDPOINT_HOST = ENDPOINTS.string("host");
    private static final ConfigLayer DOTTED_LAYER = DOTTED.build();

    private static final LayerBuilder BARE = ConfigLayer.builder("bare").admitResourceBound();
    private static final TableKey BARE_SECTION = BARE.section("jwt").handle();
    private static final ConfigLayer BARE_LAYER = BARE.build();

    private static LayerBuilder limits() {
        var section = LIMITS.section("limits");

        section.integer("zeta");
        section.integer("beta");
        section.removed("old", "gone");
        section.belongsIn("moved", "other");
        return LIMITS;
    }

    private static LayerBuilder registerRemoved() {
        NODE.removedSection("worker", "worker nodes were folded into the node layer");
        NODE.removedSection("storage.*.nested.*", "nested tables are refused under every storage instance");
        return NODE;
    }

    private static LayerBuilder strict() {
        STRICT.section("consensus").integer("quorum");
        return STRICT;
    }

    private static LayerDocument open(ConfigLayer layer, String toml) {
        return TomlParser.parse(toml)
                         .flatMap(doc -> ConfigLayer.open(layer, doc))
                         .fold(cause -> fail("must open: " + cause.message()), doc -> doc);
    }

    private static String refusal(ConfigLayer layer, String toml) {
        return TomlParser.parse(toml)
                         .flatMap(doc -> ConfigLayer.open(layer, doc))
                         .fold(cause -> cause.message(), _ -> fail("must refuse"));
    }

    private static String refusal(String toml) {
        return refusal(NODE_LAYER, toml);
    }

    private static <T> T ok(Result<T> result) {
        return result.fold(cause -> fail("must succeed: " + cause.message()), value -> value);
    }

    private static <T> String failure(Result<T> result) {
        return result.fold(cause -> cause.message(), _ -> fail("must fail"));
    }

    @Test
    void freeMap_acceptsArbitraryKeys_andReadsScalars() {
        var doc = open(NODE_LAYER, """
            [cloud.credentials]
            access_key = "AKIA"
            retries = 3
            big = 5000000000
            ratio = 1.5
            secure = true
            "any.weird.key" = "x"
            """);

        assertThat(ok(doc.freeMap(CREDENTIALS))).containsEntry("access_key", "AKIA")
                                                .containsEntry("retries", "3")
                                                .containsEntry("big", "5000000000")
                                                .containsEntry("ratio", "1.5")
                                                .containsEntry("secure", "true")
                                                .containsEntry("any.weird.key", "x")
                                                .hasSize(6);
    }

    @Test
    void freeMap_absentSection_readsEmpty() {
        var doc = open(NODE_LAYER, """
            [consensus]
            quorum = 3
            """);

        assertThat(ok(doc.freeMap(CREDENTIALS))).isEmpty();
    }

    @Test
    void freeMap_nonScalarValue_failsTheAccessor_namingTheKey_andOpenStillSucceeds() {
        var doc = open(NODE_LAYER, """
            [cloud.compute]
            name = "vm"
            zones = ["a", "b"]
            """);

        assertThat(failure(doc.freeMap(COMPUTE))).contains("cloud.compute").contains("zones");
    }

    @Test
    void freeMapAndFixedSections_doNotLeakIntoEachOther() {
        var doc = open(NODE_LAYER, """
            [consensus]
            quorum = 3

            [cloud.credentials]
            quorum = "free"
            """);

        assertThat(ok(ok(doc.section(CONSENSUS.handle())).get(QUORUM)).isPresent()).isTrue();
        assertThat(ok(doc.freeMap(CREDENTIALS))).containsOnlyKeys("quorum");
        assertThat(failure(doc.freeMap(CONSENSUS.handle()))).contains("consensus");
        assertThat(failure(doc.section(CREDENTIALS))).contains("cloud.credentials");
        assertThat(refusal("""
            [consensus]
            quorum = 3
            extra = 1

            [cloud.credentials]
            extra = 1
            """)).contains("[consensus] unknown key(s) extra")
                 .doesNotContain("cloud.credentials");
    }

    @Test
    void unknownKey_namesTheSectionsValidKeys_sorted_withoutTheRemovedOnes() {
        assertThat(refusal(LIMITS_LAYER, """
            [limits]
            bogus = 1
            beta = 2
            """)).contains("[limits] unknown key(s) bogus (valid keys: beta, zeta)")
                 .doesNotContain("old")
                 .doesNotContain("moved");
    }

    @Test
    void freeMap_isNotAnInstanceOfAnOverlappingPattern() {
        var doc = open(NODE_LAYER, """
            [storage.main]
            path = "/a"

            [storage.cache]
            anything = 1
            """);
        var instances = ok(doc.instances(STORAGE.handle()));

        assertThat(instances).hasSize(1);
        assertThat(ok(instances.getFirst().get(STORAGE_PATH)).isPresent()).isTrue();
        assertThat(ok(doc.freeMap(STORAGE_CACHE))).containsEntry("anything", "1");
    }

    @Test
    void misspelledSection_refuses_namingTheRegisteredOne() {
        assertThat(refusal("""
            [conssensus]
            quorum = 3
            """)).contains("[conssensus]: did you mean [consensus]");
    }

    @Test
    void misspelledSubSection_refuses_listingTheSectionsAcceptedUnderTheSameRoot() {
        assertThat(refusal("""
            [cloud.credntials]
            api_token = "x"
            """)).contains("[cloud.credntials]: did you mean [cloud.credentials]")
                 .contains("(accepted under [cloud]: [cloud.compute], [cloud.credentials])");
    }

    @Test
    void unknownKeyInRegisteredSection_refuses() {
        assertThat(refusal("""
            [timeouts]
            bogus = 1
            """)).contains("[timeouts] unknown key(s) bogus");
    }

    @Test
    void subSectionOfRegisteredSection_refuses_sameFirstSegment() {
        assertThat(refusal("""
            [timeouts.bogus]
            a = 1
            """)).contains("[timeouts.bogus]: did you mean [timeouts]");
        assertThat(refusal("""
            [cluster.foo]
            a = 1
            """)).contains("[cluster.foo]: did you mean [cluster]");
        assertThat(refusal("""
            [cloud.bogus]
            a = 1
            """)).contains("[cloud.bogus]: did you mean [cloud.");
    }

    @Test
    void dottedName_withTypoInFirstSegment_refuses_atAnyDepthOfTheRegisteredName() {
        assertThat(refusal("""
            [clouds.credentials]
            a = 1
            """)).contains("[clouds.credentials]: did you mean [cloud.credentials]");
        assertThat(refusal("""
            [timeoxts.bogus]
            a = 1
            """)).contains("[timeoxts.bogus]: did you mean [timeouts]");
    }

    @Test
    void dottedName_matchingOnlyInALaterSegment_isAdmitted() {
        var doc = open(NODE_LAYER, """
            [database.compute]
            a = 1

            [database.credentials]
            a = 1

            [database.credntials]
            a = 1
            """);

        assertThat(doc.resourceBoundSections()).containsExactly("database.compute",
                                                               "database.credentials",
                                                               "database.credntials");
    }

    @Test
    void unregisteredSections_areAdmittedAsResourceBound_andExposedSorted() {
        var doc = open(NODE_LAYER, """
            [consensus]
            quorum = 3

            [zeta-pool]
            a = 1

            [click-events]
            a = 1

            [database.pool_config]
            max = 4
            """);

        assertThat(doc.resourceBoundSections()).containsExactly("click-events", "database.pool_config", "zeta-pool");
        assertThat(ok(ok(doc.section(CONSENSUS.handle())).get(QUORUM)).isPresent()).isTrue();
    }

    @Test
    void documentWithoutUnregisteredSections_exposesNoResourceBoundSections() {
        var doc = open(NODE_LAYER, """
            [consensus]
            quorum = 3

            [cloud.credentials]
            a = 1
            """);

        assertThat(doc.resourceBoundSections()).isEmpty();
    }

    @Test
    void layerThatDidNotOptIn_refusesEveryUnregisteredSection() {
        assertThat(refusal(STRICT_LAYER, """
            [click-events]
            a = 1
            """)).contains("unknown section(s) click-events");
        assertThat(refusal(STRICT_LAYER, """
            [conssensus]
            a = 1
            """)).contains("unknown section(s) conssensus");
        assertThat(open(STRICT_LAYER, """
            [cloud.credentials]
            a = 1
            """).resourceBoundSections()).isEmpty();
    }

    @Test
    void removedWholeSection_refuses_withItsNote_notAdmittedAsResourceBound() {
        assertThat(refusal("""
            [worker]
            pool = 2
            """)).contains("[worker]: removed in rc6: worker nodes were folded into the node layer");
    }

    /// A removed section registered by pattern (`*` matches one segment) refuses every instance with its note, and is
    /// never offered as an accepted section. Mutation that reddens it: register the pattern as an exact name (the
    /// instance then falls to the near-miss refusal, which carries no note).
    @Test
    void removedSectionPattern_refusesEveryInstance_withItsNote_neverListedAsAccepted() {
        var message = refusal("""
            [storage.main.nested.creds]
            secret = "s3cr3t"
            [storage.other.nested.tuning]
            retries = 3
            [storage.main.sharde]
            path = "p"
            """);

        assertThat(message).contains("[storage.main.nested.creds]: removed in rc6: nested tables are refused under every storage instance")
                           .contains("[storage.other.nested.tuning]: removed in rc6: nested tables are refused under every storage instance")
                           .contains("[storage.main.sharde]: did you mean")
                           .doesNotContain("nested.*")
                           .doesNotContain("s3cr3t");
    }

    @Test
    void nearMissThreshold_distanceTwoRefused_distanceThreeAdmitted() {
        assertThat(refusal("""
            [timeoxxs]
            a = 1
            """)).contains("[timeoxxs]: did you mean [timeouts]");
        assertThat(refusal("""
            [timeoutx]
            a = 1
            """)).contains("[timeoutx]: did you mean [timeouts]");
        assertThat(open(NODE_LAYER, """
            [timexxxs]
            a = 1
            """).resourceBoundSections()).containsExactly("timexxxs");
        assertThat(refusal("""
            [timeoxxs.pool]
            a = 1
            """)).contains("[timeoxxs.pool]: did you mean [timeouts]");
        assertThat(open(NODE_LAYER, """
            [timexxxs.pool]
            a = 1
            """).resourceBoundSections()).containsExactly("timexxxs.pool");
    }

    @Test
    void severalOffenders_areListedTogether() {
        var message = refusal("""
            [conssensus]
            a = 1

            [timeouts.bogus]
            a = 1

            [worker]
            a = 1
            """);

        assertThat(message).contains("[conssensus]: did you mean [consensus]")
                           .contains("[timeouts.bogus]: did you mean [timeouts]")
                           .contains("[worker]: removed in rc6");
    }

    @Test
    void handleDiscipline_foreignFreeMapHandleIsRefused_andFixedKeysStayOnTheirLayer() {
        var doc = open(NODE_LAYER, """
            [cloud.credentials]
            a = 1
            """);

        assertThat(failure(doc.freeMap(STRICT_FREE))).contains("strict").contains("node");
        assertThat(ok(doc.freeMap(CREDENTIALS))).isEqualTo(Map.of("a", "1"));
        assertThat(List.of(NODES, CONNECT)).hasSize(2);
    }

    @Test
    void freeMapByPattern_acceptsArbitraryKeysUnderEveryInstance() {
        var doc = open(INSTANCED_LAYER, """
            [cloud.sources.eu-1]
            provider = "hetzner"

            [cloud.sources.eu-1.credentials]
            api_token = "t"
            any-key = 1

            [cloud.sources.eu-2.credentials]
            other = true
            """);

        assertThat(doc.resourceBoundSections()).isEmpty();
        assertThat(ok(doc.instances(SOURCES.handle()))).hasSize(1);
    }

    @Test
    void freeMapByPattern_leavesItsParentInstanceStrict() {
        assertThat(refusal(INSTANCED_LAYER, """
            [cloud.sources.eu-1]
            provider = "hetzner"
            bogus = 1

            [cloud.sources.eu-1.credentials]
            api_token = "t"
            """)).contains("[cloud.sources.eu-1] unknown key(s) bogus (valid keys: provider)")
                 .doesNotContain("credentials");
    }

    @Test
    void freeMapByPattern_isNotReadWithoutTheNamesItsWildcardsBind() {
        var doc = open(INSTANCED_LAYER, """
            [cloud.sources.eu-1.credentials]
            api_token = "t"
            """);

        assertThat(failure(doc.freeMap(SOURCE_CREDENTIALS))).contains("cloud.sources.*.credentials")
                                                            .contains("takes 1 name(s), got 0");
        assertThat(SOURCE_PROVIDER.layer()).isEqualTo("instanced");
    }

    @Test
    void restWildcard_takesOneOrMoreSegments_andKeysStayStrict() {
        var doc = open(DOTTED_LAYER, """
            [endpoints.db]
            host = "a"
            [endpoints.db.replica]
            host = "b"
            """);

        assertThat(ok(doc.instances(ENDPOINTS.handle()))).hasSize(2);
        assertThat(refusal(DOTTED_LAYER, "[endpoints.db.replica]\nhots = \"b\"\n")).contains(
            "[endpoints.db.replica] unknown key(s) hots");
        assertThat(refusal(DOTTED_LAYER, "[endpoints]\nhost = \"a\"\n")).contains("unknown section(s) endpoints");
    }

    @Test
    void bareSection_refusesEveryKey_andDoesNotClaimItsNeighbours() {
        assertThat(refusal(BARE_LAYER, "[jwt]\nalgorithm = \"x\"\n")).contains("[jwt] unknown key(s) algorithm");
        open(BARE_LAYER, "[jwt]\n[job]\nworkers = 1\n");
    }
}
