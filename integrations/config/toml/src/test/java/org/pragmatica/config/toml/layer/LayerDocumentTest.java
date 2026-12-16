// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.config.toml.layer;

import java.util.List;

import org.pragmatica.config.toml.TomlParser;
import org.pragmatica.lang.Option;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;


/// #3922 S0 — a TOML key is accepted iff it is registered for the layer and section it appears in.
/// The only way to a [LayerDocument] is [ConfigLayer#open], which refuses every unregistered,
/// removed or wrong-layer key at once; the only way to read it is a handle the layer's builder made.
class LayerDocumentTest {
    private static final LayerBuilder NODE = ConfigLayer.builder("node");
    private static final KeyScope CLUSTER = NODE.section("cluster");
    private static final ConfigKey<Integer> NODES = CLUSTER.integer("nodes");
    private static final ConfigKey<Boolean> TLS = CLUSTER.bool("tls");
    private static final KeyScope ROOT = NODE.section("");
    private static final ConfigKey<String> ROOT_NAME = ROOT.string("name");
    private static final KeyScope APP_HTTP = NODE.section("app-http");
    private static final ConfigKey<String> PROTOCOL = APP_HTTP.parsed("protocol", "one of: h1, h3", LayerDocumentTest::protocol);
    private static final KeyScope LIMITS = APP_HTTP.inlineTable("limits");
    private static final ConfigKey<Integer> LIMITS_MAX = LIMITS.integer("max");
    private static final KeyScope STORAGE = NODE.openSection("storage.*");
    private static final ConfigKey<String> STORAGE_PATH = STORAGE.string("path");
    private static final KeyScope SLICES = NODE.tableArray("slices");
    private static final ConfigKey<String> SLICE_ARTIFACT = SLICES.string("artifact");
    private static final ConfigKey<Integer> SLICE_INSTANCES = SLICES.integer("instances");
    private static final ConfigLayer NODE_LAYER = registerRemoved().build();

    private static final LayerBuilder BOOTSTRAP = ConfigLayer.builder("cluster-bootstrap");
    private static final ConfigKey<Integer> BOOTSTRAP_NODES = BOOTSTRAP.section("cluster").integer("nodes");
    private static final ConfigLayer BOOTSTRAP_LAYER = BOOTSTRAP.build();

    private static LayerBuilder registerRemoved() {
        CLUSTER.removed("legacy_port", "use [cluster.ports] management")
               .belongsIn("bootstrap_peers", "cluster-bootstrap");
        NODE.removedSection("worker", "the worker loader had no production caller");
        NODE.belongsInSection("bootstrap", "cluster-bootstrap");
        return NODE;
    }

    private static Option<String> protocol(String raw) {
        return Option.option(raw).filter(v -> v.equals("h1") || v.equals("h3"));
    }

    private static LayerDocument open(String toml) {
        return TomlParser.parse(toml)
                         .flatMap(doc -> ConfigLayer.open(NODE_LAYER, doc))
                         .fold(cause -> fail("must open: " + cause.message()), doc -> doc);
    }

    private static String refusal(String toml) {
        return TomlParser.parse(toml)
                         .flatMap(doc -> ConfigLayer.open(NODE_LAYER, doc))
                         .fold(cause -> cause.message(), _ -> fail("must refuse"));
    }

    @Test
    void registeredDocument_opens_andReadsTypedValues() {
        var doc = open("""
            name = "n1"

            [cluster]
            nodes = 5
            tls = true

            [app-http]
            protocol = "h3"
            limits = { max = 7 }

            [storage.main]
            path = "/data"

            [[slices]]
            artifact = "a:b:1"
            instances = 3

            [[slices]]
            artifact = "c:d:2"
            """);

        assertThat(doc.get(NODES)).isEqualTo(org.pragmatica.lang.Result.success(Option.some(5)));
        assertThat(doc.get(TLS).fold(_ -> fail("read"), v -> v)).isEqualTo(Option.some(true));
        assertThat(doc.get(ROOT_NAME).fold(_ -> fail("read"), v -> v)).isEqualTo(Option.some("n1"));
        assertThat(doc.get(PROTOCOL).fold(_ -> fail("read"), v -> v)).isEqualTo(Option.some("h3"));

        var limits = doc.section(APP_HTTP.handle())
                        .flatMap(view -> view.inlineTable(LIMITS.handle()))
                        .flatMap(view -> view.fold(() -> fail("limits present"), v -> v.get(LIMITS_MAX)))
                        .fold(_ -> fail("read"), v -> v);

        assertThat(limits).isEqualTo(Option.some(7));

        var storage = doc.instance(STORAGE.handle(), "main")
                         .flatMap(view -> view.fold(() -> fail("instance present"), v -> v.get(STORAGE_PATH)))
                         .fold(_ -> fail("read"), v -> v);

        assertThat(storage).isEqualTo(Option.some("/data"));

        var rows = doc.rows(SLICES.handle()).fold(_ -> fail("rows"), v -> v);

        assertThat(rows).hasSize(2);
        assertThat(rows.get(0).get(SLICE_ARTIFACT).fold(_ -> fail("read"), v -> v)).isEqualTo(Option.some("a:b:1"));
        assertThat(rows.get(1).get(SLICE_INSTANCES).fold(_ -> fail("read"), v -> v)).isEqualTo(Option.none());
    }

    @Test
    void absentKey_isNone_andInstancesAreListed() {
        var doc = open("""
            [storage.b]
            path = "/b"

            [storage.a]
            path = "/a"
            """);

        assertThat(doc.get(NODES).fold(_ -> fail("read"), v -> v)).isEqualTo(Option.none());
        assertThat(doc.instances(STORAGE.handle()).fold(_ -> fail("instances"), v -> v)
                      .stream()
                      .map(LayerView::names)
                      .toList()).containsExactly(List.of("a"), List.of("b"));
    }

    @Test
    void unknownKeyInFixedSection_refuses() {
        assertThat(refusal("""
            [cluster]
            nodes = 3
            extra = 1
            """)).contains("[cluster] unknown key(s) extra");
    }

    @Test
    void unknownSection_refuses() {
        assertThat(refusal("""
            [bogus]
            a = 1
            """)).contains("unknown section(s) bogus");
    }

    @Test
    void unknownKeyInsidePatternInstance_refuses() {
        assertThat(refusal("""
            [storage.main]
            path = "/data"
            colour = "red"
            """)).contains("[storage.main] unknown key(s) colour");
    }

    @Test
    void unknownKeyInTableArrayRow_refuses_namingTheRow() {
        assertThat(refusal("""
            [[slices]]
            artifact = "a:b:1"

            [[slices]]
            artifact = "c:d:2"
            bogus = 1
            """)).contains("[[slices]] row 2 unknown key(s) bogus");
    }

    @Test
    void unknownTableArray_refuses() {
        assertThat(refusal("""
            [[mystery]]
            a = 1
            """)).contains("unknown table array(s) mystery");
    }

    @Test
    void unknownKeyInsideInlineTable_refuses() {
        assertThat(refusal("""
            [app-http]
            limits = { max = 1, min = 2 }
            """)).contains("[app-http].limits unknown key(s) min");
    }

    @Test
    void removedKey_refuses_withNote() {
        assertThat(refusal("""
            [cluster]
            legacy_port = 1
            """)).contains("[cluster] legacy_port: removed in rc6: use [cluster.ports] management");
    }

    @Test
    void removedSection_refuses_withNote() {
        assertThat(refusal("""
            [worker]
            pool = 2
            """)).contains("[worker]: removed in rc6: the worker loader had no production caller");
    }

    @Test
    void keyBelongingToAnotherLayer_refuses_namingTheLayer() {
        assertThat(refusal("""
            [cluster]
            bootstrap_peers = ["a"]
            """)).contains("[cluster] bootstrap_peers: belongs in cluster-bootstrap");
    }

    @Test
    void sectionBelongingToAnotherLayer_refuses_namingTheLayer() {
        assertThat(refusal("""
            [bootstrap]
            seeds = 1
            """)).contains("[bootstrap]: belongs in cluster-bootstrap");
    }

    @Test
    void severalOffenders_areListedTogether_sorted() {
        var message = refusal("""
            [cluster]
            zeta = 1
            alpha = 2
            legacy_port = 3

            [bogus]
            a = 1

            [worker]
            pool = 2
            """);

        assertThat(message).contains("[cluster] unknown key(s) alpha, zeta")
                           .contains("[cluster] legacy_port: removed in rc6")
                           .contains("unknown section(s) bogus")
                           .contains("[worker]: removed in rc6");
        assertThat(message.indexOf("[cluster] legacy_port")).isLessThan(message.indexOf("[cluster] unknown key(s)"));
        assertThat(message.indexOf("[cluster] unknown key(s)")).isLessThan(message.indexOf("unknown section(s)"));
        assertThat(message.indexOf("unknown section(s)")).isLessThan(message.indexOf("[worker]"));
    }

    @Test
    void handleFromAnotherLayer_isRefused_onTheDocument() {
        var doc = open("""
            [cluster]
            nodes = 3
            """);

        doc.get(BOOTSTRAP_NODES)
           .onSuccess(_ -> fail("a handle of layer cluster-bootstrap must be refused on a node document"))
           .onFailure(cause -> assertThat(cause.message()).contains("cluster-bootstrap").contains("node"));
        assertThat(BOOTSTRAP_LAYER.name()).isEqualTo("cluster-bootstrap");
    }

    @Test
    void handleOfAnotherScope_isRefused_onAView() {
        var doc = open("""
            [[slices]]
            artifact = "a:b:1"
            """);

        doc.rows(SLICES.handle())
           .map(rows -> rows.getFirst())
           .flatMap(row -> row.get(STORAGE_PATH))
           .onSuccess(_ -> fail("a storage key must be refused on a slice row"))
           .onFailure(cause -> assertThat(cause.message()).contains("storage.*"));
    }

    @Test
    void mistypedValue_surfacesThroughTypedAccessor_asTomlDocumentDoes() {
        var doc = open("""
            [cluster]
            nodes = "three"
            tls = "yes"

            [app-http]
            protocol = "h9"

            [[slices]]
            artifact = "a:b:1"
            instances = "many"
            """);

        assertThat(doc.get(NODES).fold(_ -> fail("read"), v -> v)).isEqualTo(Option.none());
        assertThat(doc.get(TLS).fold(_ -> fail("read"), v -> v)).isEqualTo(Option.none());
        assertThat(doc.get(PROTOCOL).fold(_ -> fail("read"), v -> v)).isEqualTo(Option.none());
        assertThat(doc.rows(SLICES.handle())
                      .fold(_ -> fail("rows"), v -> v)
                      .getFirst()
                      .get(SLICE_INSTANCES)
                      .fold(_ -> fail("read"), v -> v)).isEqualTo(Option.none());

        doc.requireNoTypeMismatches()
           .onSuccess(_ -> fail("four wrong-typed reads must refuse"))
           .onFailure(cause -> assertThat(cause.message()).contains("cluster.nodes: expected integer, got \"three\"")
                                                          .contains("cluster.tls: expected boolean, got \"yes\"")
                                                          .contains("app-http.protocol: expected one of: h1, h3, got \"h9\"")
                                                          .contains("instances: expected integer, got \"many\""));
    }

    @Test
    void cleanReads_passTheTypeMismatchGate() {
        var doc = open("""
            [cluster]
            nodes = 3
            """);

        doc.get(NODES);

        assertThat(doc.requireNoTypeMismatches().isSuccess()).isTrue();
    }
}
