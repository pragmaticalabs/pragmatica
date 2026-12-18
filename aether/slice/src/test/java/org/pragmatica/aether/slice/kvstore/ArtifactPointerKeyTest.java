// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

import java.util.List;
import java.util.ArrayList;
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
/// a version holding `:`. The property test sweeps fixed and seeded shapes (slash, colon, unicode, empty, blank): every key the factory builds parses
/// back to itself, and every refusal holds a `/` in the version or a blank part.
class ArtifactPointerKeyTest {
    private static final BackupEntryCodec CODEC = BackupEntryCodec.backupEntryCodec(BackupFixtures.codec());
    private static final ArtifactBase BASE = ArtifactBase.artifactBase("org.example:orders-slice").unwrap();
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
    void property_everyKeyTheFactoryBuilds_parsesBackToItself_andEveryRefusalHoldsASlashOrIsBlank() {
        var built = 0;
        var refused = 0;

        for (var version : sample()) {
            for (var file : sample()) {
                var pointer = built(version, file);

                if (pointer.isFailure()) {
                    refused++;
                    assertThat(version.contains("/") || version.isBlank() || file.isBlank())
                        .as("refused (version '%s', file '%s') for a reason other than '/' in the version or a blank part", version, file)
                        .isTrue();
                } else {
                    built++;
                    var key = pointer.unwrap();

                    assertThat(ArtifactPointerKey.artifactPointerKey(key.asString()).unwrap())
                        .as("(version '%s', file '%s') parses back from '%s'", version, file, key.asString())
                        .isEqualTo(key);
                }
            }
        }
        assertThat(built).as("the sample reaches built keys").isGreaterThan(100);
        assertThat(refused).as("the sample reaches refusals").isGreaterThan(100);
    }

    /// Fixed shapes (slash, colon, unicode, empty, blank) and seeded random strings over an alphabet that holds those characters.
    private static List<String> sample() {
        var strings = new ArrayList<>(List.of("", " ", "\t", "1.0.0", "1/0", "/", "//", "a/b.jar", "1:0", "a:b.jar", "\u00e9/\u00fc.jar", "\u65e5\u672c", "..", "a//b"));
        var random = new Random(4177L);
        var alphabet = "a1.:/ \u00e9\u65e5\t-";

        for (var i = 0; i < 40; i++) {
            var length = random.nextInt(7);
            var text = new StringBuilder();

            for (var j = 0; j < length; j++) {
                text.append(alphabet.charAt(random.nextInt(alphabet.length())));
            }
            strings.add(text.toString());
        }
        return strings;
    }
}
