// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.cli.cluster;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.function.Function;
import java.util.function.Supplier;

import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeFalse;


/// #2745 — one row per state of `~/.aether/clusters/<name>/api-key`: only an ABSENT file falls back to the
/// recorded `api_key_env`. `HOME` stands for that env var, because every test JVM has it set.
class ClusterApiKeyFileTest {
    private static final String RECORDED_ENV = "HOME";

    @TempDir
    Path tempHome;

    private Supplier<Result<ClusterRegistry>> originalRegistryLoader;
    private Function<String, Path> originalApiKeyPathResolver;
    private String originalEndpoint;
    private ApiKey originalApiKey;
    private Option<Result<ApiKey>> originalExplicitApiKey;
    private Path keyFile;

    @BeforeEach
    void setUp() throws IOException {
        var registryPath = tempHome.resolve("clusters.toml");

        originalRegistryLoader = ClusterTargetMixin.registryLoader;
        originalApiKeyPathResolver = ClusterTargetMixin.apiKeyPathResolver;
        originalEndpoint = ClusterHttpClient.ENDPOINT_OVERRIDE.get();
        originalApiKey = ClusterHttpClient.API_KEY_OVERRIDE.get();
        originalExplicitApiKey = ClusterHttpClient.EXPLICIT_API_KEY.get();
        ClusterHttpClient.EXPLICIT_API_KEY.set(none());
        ClusterTargetMixin.registryLoader = () -> ClusterRegistry.load(registryPath);
        ClusterTargetMixin.apiKeyPathResolver = name -> tempHome.resolve(name)
                                                                .resolve("api-key");
        ClusterHttpClient.ENDPOINT_OVERRIDE.set(null);
        ClusterHttpClient.API_KEY_OVERRIDE.set(null);
        ClusterRegistry.load(registryPath)
                       .map(registry -> registry.add("keyed",
                                                     "https://k:5150",
                                                     some(RECORDED_ENV)))
                       .flatMap(registry -> registry.save()
                                                    .map(_ -> registry))
                       .onFailure(cause -> fail("registry setup failed: " + cause.message()));
        keyFile = tempHome.resolve("keyed").resolve("api-key");
        Files.createDirectories(keyFile.getParent());
    }

    @AfterEach
    void tearDown() {
        ClusterTargetMixin.registryLoader = originalRegistryLoader;
        ClusterTargetMixin.apiKeyPathResolver = originalApiKeyPathResolver;
        ClusterHttpClient.ENDPOINT_OVERRIDE.set(originalEndpoint);
        ClusterHttpClient.API_KEY_OVERRIDE.set(originalApiKey);
        ClusterHttpClient.EXPLICIT_API_KEY.set(originalExplicitApiKey);
    }

    private static Result<?> target() {
        var mixin = new ClusterTargetMixin();

        mixin.setClusterName("keyed");

        return mixin.applyOverrides();
    }

    private void assertRefused(String reason) {
        target().onSuccess(_ -> fail("a broken key file must stop the command"))
              .onFailure(cause -> assertThat(cause.message()).contains(keyFile.toString())
                                            .contains(reason)
                                            .doesNotContain("secret-2745"));
        assertThat(ClusterHttpClient.API_KEY_OVERRIDE.get()).as("the recorded env var is not used").isNull();
        assertThat(ClusterHttpClient.ENDPOINT_OVERRIDE.get()).as("nothing is left to dial").isNull();
    }

    @Test
    void absentFile_fallsBackToTheRecordedEnvVar() {
        target().onFailure(cause -> fail(cause.message()));
        assertThat(ClusterHttpClient.API_KEY_OVERRIDE.get().value()).isEqualTo(System.getenv(RECORDED_ENV));
    }

    @Test
    void emptyFile_isRefused() throws IOException {
        Files.writeString(keyFile, "");
        assertRefused("is empty");
    }

    @Test
    void whitespaceOnlyFile_isRefused() throws IOException {
        Files.writeString(keyFile, "  \n\t\n");
        assertRefused("is empty");
    }

    @Test
    void unreadableFile_isRefusedAsPermissionDenied() throws IOException {
        Files.writeString(keyFile, "secret-2745");
        Files.setPosixFilePermissions(keyFile, PosixFilePermissions.fromString("---------"));
        assumeFalse(Files.isReadable(keyFile), "running as a user that ignores file permissions");
        assertRefused("permission denied");
    }

    @Test
    void unsearchableDirectory_isRefusedAsPermissionDeniedNotTreatedAsAbsent() throws IOException {
        Files.writeString(keyFile, "secret-2745");
        Files.setPosixFilePermissions(keyFile.getParent(), PosixFilePermissions.fromString("---------"));
        try {
            assumeFalse(Files.isReadable(keyFile.getParent()),
                        "running as a user that ignores file permissions");
            assertRefused("permission denied");
        } finally {
            Files.setPosixFilePermissions(keyFile.getParent(), PosixFilePermissions.fromString("rwx------"));
        }
    }

    @Test
    void directoryAtTheFilePath_isRefused() throws IOException {
        Files.createDirectory(keyFile);
        assertRefused("cannot be read");
    }

    @Test
    void danglingSymlink_isRefusedNotTreatedAsAbsent() throws IOException {
        Files.createSymbolicLink(keyFile, tempHome.resolve("nowhere"));
        assertRefused("link target does not exist");
    }

    @Test
    void nonUtf8File_isRefused() throws IOException {
        Files.write(keyFile, new byte[]{(byte) 0xC3, (byte) 0x28});
        assertRefused("not UTF-8");
    }

    @Test
    void multiLineFile_isRefusedWithoutEchoingIt() throws IOException {
        Files.writeString(keyFile, "first-secret-2745\nsecond-secret-2745\n");
        assertRefused("single-line");
    }
}
