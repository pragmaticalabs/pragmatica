// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

import java.util.List;
import java.util.Map;
import java.util.Random;

import org.junit.jupiter.api.Test;
import org.pragmatica.aether.artifact.ArtifactBase;
import org.pragmatica.aether.slice.kvstore.AetherKey.ArtifactPointerKey;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;

import static org.assertj.core.api.Assertions.assertThat;

/// DHT Wave 1 D3, v4177a F1: the artifact pointer key.
///
/// Invariant "every constructible `ArtifactPointerKey` round-trips through its canonical string" (the string is `artifact-pointer/<base>/<version>/<file>`
/// and the parser splits it at the first two slashes after the base). Enforcer: the key factory, which refuses a version holding `/`
/// and a blank version or file. Failing inputs: version `1/0` (parses back as version `1`, file `0/slice.jar`, and one such key makes
/// `BackupEntryCodec.encode` refuse the WHOLE backup as `KeyNotRoundTrippable`), a blank version, a blank file. Accepted: a file holding `/` or `:`,
/// a version holding `:`. The property test draws 2000 seeded (version, file) pairs over an alphabet holding slash, colon, space, newline, tab, backslash and unicode (empty
/// included): the factory refuses iff the version holds `/` or the version or file is blank, and every built key parses back to an equal key and encodes in a
/// backup. A failure prints the seed and the case.
class ArtifactPointerKeyTest {
    private static final BackupEntryCodec CODEC = BackupEntryCodec.backupEntryCodec(BackupFixtures.codec());
    private static final ArtifactBase BASE = ArtifactBase.artifactBase("org.example:orders-slice").unwrap();
    private static final long SEED = 4177L;
    private static final int CASES = 2000;
    /// Slash, colon, space, newline, tab, backslash, a dot, ASCII, accented and CJK letters; the empty string comes from length 0.
    private static final String ALPHABET = "a1./: \n\t\\\u00e9\u4e2d-";
    private static final AetherValue POINTER = AetherValue.ArtifactPointerValue.artifactPointerValue(new byte[32], Option.none());

    private static Result<ArtifactPointerKey> built(String version, String file) {
        return ArtifactPointerKey.artifactPointerKey(BASE, version, file);
    }

    @Test
    void factory_refusesAVersionHoldingASlash() {
        assertThat(built("1/0", "slice.jar").isFailure()).as("version 1/0").isTrue();
        assertThat(built("/", "slice.jar").isFailure()).as("version /").isTrue();
    }

    @Test
    void factory_refusesABlankVersion() {
        assertThat(built("", "slice.jar").isFailure()).as("empty version").isTrue();
        assertThat(built("  ", "slice.jar").isFailure()).as("blank version").isTrue();
    }

    @Test
    void factory_refusesABlankFile() {
        assertThat(built("1.0.0", "").isFailure()).as("empty file").isTrue();
        assertThat(built("1.0.0", "  ").isFailure()).as("blank file").isTrue();
    }

    @Test
    void factory_acceptsAFileWithSlashOrColon_andAVersionWithColon_andTheyRoundTrip() {
        var shapes = List.of(List.of("1.0.0", "classes/a.jar"), List.of("1.0.0", "a:b.jar"), List.of("1:0", "slice.jar"));

        assertThat(shapes).allSatisfy(shape -> {
            var key = built(shape.get(0), shape.get(1)).unwrap();

            assertThat(ArtifactPointerKey.artifactPointerKey(key.asString()).unwrap()).as(key.asString()).isEqualTo(key);
        });
    }

    @Test
    void backupEncode_neverRefusesTheWholeBackup_forAPointerBuiltThroughTheFactory() {
        var versions = List.of("1.0.0", "1/0", "1:0");

        assertThat(versions).allSatisfy(version -> {
            var pointer = built(version, "slice.jar");

            assertThat(pointer.isFailure() || CODEC.encode(42L, Map.<AetherKey, AetherValue>of(pointer.unwrap(), POINTER)).isSuccess())
                .as("version '%s': unconstructible, or a backup that encodes", version)
                .isTrue();
        });
    }

    @Test
    void property_theFactoryRefusesIffASlashInTheVersionOrABlankPart_andEveryBuiltKeyRoundTripsAndEncodes() {
        var random = new Random(SEED);

        for (var i = 0; i < CASES; i++) {
            var version = generated(random);
            var file = generated(random);

            assertCase(version, file, "seed " + SEED + ", case " + i + ", version " + quoted(version) + ", file " + quoted(file));
        }
    }

    private static void assertCase(String version, String file, String label) {
        var pointer = built(version, file);
        var mustRefuse = version.contains("/") || version.isBlank() || file.isBlank();

        assertThat(pointer.isFailure()).as("refused iff '/' in the version or a blank part: %s", label).isEqualTo(mustRefuse);
        pointer.onSuccess(key -> assertThat(ArtifactPointerKey.artifactPointerKey(key.asString()).unwrap())
            .as("parses back to an equal key: %s", label)
            .isEqualTo(key));
        pointer.onSuccess(key -> assertThat(CODEC.encode(42L, Map.<AetherKey, AetherValue>of(key, POINTER)).isSuccess())
            .as("a backup holding the key encodes: %s", label)
            .isTrue());
    }

    private static String generated(Random random) {
        var length = random.nextInt(7);
        var text = new StringBuilder();

        for (var i = 0; i < length; i++) {
            text.append(ALPHABET.charAt(random.nextInt(ALPHABET.length())));
        }
        return text.toString();
    }

    private static String quoted(String text) {
        return "'" + text.replace("\\", "\\\\").replace("\n", "\\n").replace("\t", "\\t") + "'";
    }
}
