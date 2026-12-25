// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.stream;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.pragmatica.aether.slice.resource.ResourceAddress;
import org.pragmatica.aether.slice.stream.StreamAddress.DeadLetter;
import org.pragmatica.aether.slice.stream.StreamAddress.Entity;
import org.pragmatica.aether.slice.stream.StreamAddress.Source;
import org.pragmatica.aether.slice.stream.StreamAddress.Source.Plain;
import org.pragmatica.aether.slice.stream.StreamAddress.Source.Topic;

import static org.assertj.core.api.Assertions.assertThat;

/// Invariant: two different stream addresses never have the same text, and every text reads back to the address it was rendered from. Failing
/// input: a keyspace shaped like another kind of address, or a namespace that is itself a kind prefix.
class StreamAddressTest {
    private static final List<String> RESOURCES = List.of("orders:events:1.0.0",
                                                          "orders:events:1.0.1",
                                                          "system:events:1.0.0",
                                                          "topic:events:1.0.0",
                                                          "entity:events:1.0.0");
    private static final List<String> KEYSPACES = List.of("orders",
                                                          "events:1.0.0",
                                                          "orders:events:1.0.0",
                                                          "orders.dlq",
                                                          "events:1.0.0.dlq",
                                                          "orders:events:1.0.0.dlq",
                                                          "topic:orders:events:1.0.0",
                                                          "entity:orders",
                                                          ".dlq",
                                                          " orders ");

    private static ResourceAddress resource(String text) {
        return ResourceAddress.resourceAddress(text).unwrap();
    }

    private static List<StreamAddress> everyKind() {
        var sources = new ArrayList<Source>();

        RESOURCES.stream().map(StreamAddressTest::resource).map(Topic::topic).forEach(sources::add);
        RESOURCES.stream().limit(3).map(StreamAddressTest::resource).map(address -> Plain.plain(address).unwrap()).forEach(sources::add);

        var all = new ArrayList<StreamAddress>(sources);

        sources.stream().map(DeadLetter::deadLetter).forEach(all::add);
        KEYSPACES.stream().map(text -> Keyspace.keyspace(text).unwrap()).map(Entity::entity).forEach(all::add);

        return all;
    }

    private static void assertRefused(String text) {
        assertThat(StreamAddress.streamAddress(text).isFailure()).as("'%s' is refused", text).isTrue();
    }

    @Test
    void everyAddress_readsBackFromItsText() {
        assertThat(everyKind()).hasSize(26)
                               .allSatisfy(address -> assertThat(StreamAddress.streamAddress(address.asString()).unwrap()).as(address.asString())
                                                                                                                          .isEqualTo(address));
    }

    @Test
    void differentAddresses_haveDifferentTexts() {
        assertThat(everyKind()).doesNotHaveDuplicates();
        assertThat(everyKind()).extracting(StreamAddress::asString).doesNotHaveDuplicates();
    }

    @Test
    void texts_areTheDocumentedOnes() {
        var plain = Plain.plain(resource("orders:events:1.0.0")).unwrap();
        var topic = Topic.topic(resource("orders:events:1.0.0"));

        assertThat(plain.asString()).isEqualTo("orders:events:1.0.0");
        assertThat(topic.asString()).isEqualTo("topic:orders:events:1.0.0");
        assertThat(DeadLetter.deadLetter(plain).asString()).isEqualTo("orders:events:1.0.0.dlq");
        assertThat(DeadLetter.deadLetter(topic).asString()).isEqualTo("topic:orders:events:1.0.0.dlq");
        assertThat(Entity.entity(Keyspace.keyspace("orders").unwrap()).asString()).isEqualTo("entity:orders");
    }

    @Test
    void plain_refusesTheNamespacesThatNameAnotherKind() {
        assertThat(Plain.plain(resource("topic:events:1.0.0")).isFailure()).as("namespace topic").isTrue();
        assertThat(Plain.plain(resource("entity:events:1.0.0")).isFailure()).as("namespace entity").isTrue();
        assertThat(Plain.plain(resource("system:events:1.0.0")).isSuccess()).as("namespace system is a plain stream").isTrue();
        assertThat(Plain.plain(resource("topics:events:1.0.0")).isSuccess()).as("a namespace that only starts like a kind").isTrue();
    }

    @Test
    void nonCanonicalAndMalformedTexts_areRefused() {
        List.of("",
                " ",
                "orders:events",
                "orders:events:01.0.0",
                "topic:orders:events:01.0.0",
                "orders:events:01.0.0.dlq",
                "orders:events:1.0.0 ",
                "topic:",
                "topic:events:1.0.0",
                ".dlq",
                "orders:events:1.0.0.dlq.dlq",
                "topic:orders:events:1.0.0.dlq.dlq",
                "entity:",
                "entity: ",
                "entity:orders/eu")
            .forEach(StreamAddressTest::assertRefused);
        assertRefused(null);
    }

    @Test
    void keyspace_refusesBlankAndTheKeySeparator() {
        assertThat(Keyspace.keyspace("orders:eu.dlq").unwrap().value()).isEqualTo("orders:eu.dlq");
        assertThat(Keyspace.keyspace("orders/eu").isFailure()).as("'/' separates key parts").isTrue();
        assertThat(Keyspace.keyspace(" ").isFailure()).as("blank").isTrue();
        assertThat(Keyspace.keyspace(null).isFailure()).as("absent").isTrue();
    }

    /// The engine-key prefixes are declared a second time in slice-api, which cannot see this type.
    @Test
    void kindPrefixes_areTheReservedOnes() {
        assertThat(StreamEngineKey.RESERVED_KIND_PREFIXES).containsExactly(ResourceAddress.SYSTEM_NAMESPACE + ":",
                                                                           StreamAddress.TOPIC_PREFIX,
                                                                           StreamAddress.ENTITY_PREFIX);
    }
}
