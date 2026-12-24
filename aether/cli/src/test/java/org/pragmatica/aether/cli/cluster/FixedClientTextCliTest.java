// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.cli.cluster;

import java.nio.file.Path;
import java.util.stream.Stream;

import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.pragmatica.aether.cli.cluster.init.ClusterInitError;
import org.pragmatica.lang.Cause;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.DynamicTest.stream;
import static org.junit.jupiter.api.Named.named;


/// #2108 (C-2108-1): each cause type that embeds another cause's text declares a FIXED client text naming its failure
/// class. The stored text carries a sentinel: `message()` keeps it for logs (the control), `clientMessage()` never does.
class FixedClientTextCliTest {
    private static final String SENTINEL = "SECRET-/etc/x";

    @TestFactory
    Stream<DynamicTest> fixedClientText_neverCarriesStoredCauseText() {
        return stream(Stream.of(named("BootstrapError.DeploymentFailed", new ClusterBootstrapOrchestrator.BootstrapError.DeploymentFailed("node-1", SENTINEL)),
                                named("ClusterInitError.GeneratedConfigInvalid", new ClusterInitError.GeneratedConfigInvalid(SENTINEL)),
                                named("ClusterInitError.IoFailure", new ClusterInitError.IoFailure("out.toml", SENTINEL)),
                                named("ClusterInitError.OutputUnreadable", new ClusterInitError.OutputUnreadable("out.toml", SENTINEL)),
                                named("RegistryError.ReadError", new ClusterRegistry.RegistryError.ReadError(SENTINEL)),
                                named("RotateKeyError.FilePersistFailed", new ClusterRotateKeyCommand.RotateKeyError.FilePersistFailed("key.txt", SENTINEL)),
                                named("RotateKeyError.KeyListUnreadable", new ClusterRotateKeyCommand.RotateKeyError.KeyListUnreadable(SENTINEL)),
                                named("ClusterTargetError.RegistryUnavailable", new ClusterTargetMixin.ClusterTargetError.RegistryUnavailable(SENTINEL))),
                      FixedClientTextCliTest::assertHidesSentinel);
    }

    @Test
    void readFailed_clientMessageNeverCarriesTheIoText() {
        assertHidesSentinel(ClusterBootstrapCommand.readFailed(Path.of("cluster.toml"), new RuntimeException(SENTINEL)));
    }

    private static void assertHidesSentinel(Cause cause) {
        assertThat(cause.message()).contains(SENTINEL);
        assertThat(cause.clientMessage()).doesNotContain(SENTINEL);
    }
}
