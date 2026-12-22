// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.config;

import java.nio.file.Path;

import org.pragmatica.lang.Cause;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;


/// #3922 -- a section that a reader in the repository binds from the node TOML loads with the keys that reader reads,
/// and an unknown key in a section the node layer registers is still refused.
class NodeLayerResourceSectionTest {
    private static final Path REPOSITORY_ROOT = Path.of("..", "..");

    @Test
    void everyResourceQualifierSection_loadsWithTheKeysOfItsConfigType() {
        var qualifiers = ResourceQualifierScan.qualifiers(REPOSITORY_ROOT);

        assertThat(qualifiers).as("qualifiers found in the sources").isNotEmpty();

        var refused = qualifiers.stream()
                                .map(qualifier -> refusal(qualifier.document()))
                                .filter(refusal -> !refusal.isEmpty())
                                .distinct()
                                .toList();

        assertThat(refused).as("refused resource sections").isEmpty();
    }

    @Test
    void storageSection_withMisspelledKey_isRefused() {
        assertThat(refusal("[storage]\nchunk_size_byte = 1024\n")).contains("[storage] unknown key(s) chunk_size_byte");
    }

    @Test
    void jwtSection_withAnyKey_isRefused() {
        assertThat(refusal("[jwt]\nalgorithm = \"HS256\"\n")).contains("[jwt] unknown key(s) algorithm");
    }

    @Test
    void resourceSectionResemblingTheKeylessJwtSection_isStillAdmitted() {
        assertThat(ConfigLoader.loadFromString("[job]\nworkers = 1\n[jms]\nbroker = \"x\"\n").isSuccess()).isTrue();
    }

    @Test
    void storageSection_withNodeOnlyOrForeignKey_isRefused() {
        assertThat(refusal("[storage]\ndisk_path = \"/tmp/a\"\n")).contains("[storage] unknown key(s) disk_path");
        assertThat(refusal("[storage]\nhost = \"h\"\n")).contains("[storage] unknown key(s) host");
    }

    @Test
    void dottedEndpointName_isReadAsOneEndpoint() {
        var document = """
                [endpoints.db.replica]
                host = "replica.internal"
                port = 5433
                username = "u"
                password = "p"
                """;

        assertThat(refusal(document)).isEmpty();
        ConfigLoader.loadFromString(document)
                    .onSuccess(config -> assertThat(config.endpoints()).containsKey("db.replica"));
    }

    @Test
    void dottedEndpointName_withMistypedKey_isRefused() {
        assertThat(refusal("[endpoints.db.replica]\nhots = \"h\"\n")).contains("[endpoints.db.replica] unknown key(s) hots");
    }

    private static String refusal(String toml) {
        return ConfigLoader.loadFromString(toml)
                           .fold(Cause::message, _ -> "");
    }
}
