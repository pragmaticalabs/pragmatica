// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.environment.docker;

import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestReporter;
import org.pragmatica.aether.environment.EnvironmentError;
import org.pragmatica.aether.environment.InstanceId;
import org.pragmatica.aether.environment.InstanceStatus;
import org.pragmatica.testing.RequiresDocker;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;

/// #3413 P8d, Docker hop 2 — the provider's own [ProcessCommandRunner] and `docker inspect --type container` against a REAL
/// daemon, so the claim "a container that is gone answers [EnvironmentError.InstanceNotFound]" rests on the daemon's text, not on
/// a fake's. Three arms: a running container reads RUNNING; a removed one reads InstanceNotFound; a NETWORK named like the
/// container, with no container, reads InstanceNotFound (a bare `docker inspect <name>` would find the network).
///
/// The Docker text across CLI versions is [unverified] (#3413 G18): each test publishes the daemon version it ran against (JUnit report entry) and names it in every assertion message, so a red states the version.
/// The container starts through Testcontainers (a `GenericContainer` constructed with the image literal), the shape tools/check-ci-test-images.py reads,
/// so the image has an inventory row in tools/ci-test-images.txt for aether/environment/docker.
@RequiresDocker
class DockerInstanceStatusDaemonTest {
    private DockerComputeProvider provider;
    private String daemonVersion;
    private String name;
    private GenericContainer<?> container;
    private String networkId;

    @BeforeEach
    void setUp(TestReporter reporter) {
        name = "p8d-" + UUID.randomUUID().toString().substring(0, 8);
        provider = DockerComputeProvider.dockerComputeProvider(ProcessCommandRunner.processCommandRunner(),
                                                               DockerConfig.dockerConfig().unwrap())
                                        .unwrap();
        daemonVersion = DockerClientFactory.instance().client().versionCmd().exec().getVersion();
        reporter.publishEntry("docker.server.version", daemonVersion);
    }

    @AfterEach
    void tearDown() {
        if (container != null) {
            container.stop();
        }
        if (networkId != null) {
            DockerClientFactory.instance().client().removeNetworkCmd(networkId).exec();
        }
    }

    @Test
    void instanceStatus_runningContainer_readsRunning() {
        startContainer();

        provider.instanceStatus(new InstanceId(name))
                .await()
                .onFailure(cause -> fail("Expected the running container to be found (Docker " + daemonVersion + "): " + cause.message()))
                .onSuccess(info -> assertThat(info.status()).as("Docker %s", daemonVersion).isEqualTo(InstanceStatus.RUNNING));
    }

    @Test
    void instanceStatus_removedContainer_isInstanceNotFound() {
        startContainer();
        container.stop();
        container = null;

        assertNotFound();
    }

    @Test
    void instanceStatus_networkNamedLikeTheContainer_isInstanceNotFound() {
        networkId = DockerClientFactory.instance().client().createNetworkCmd().withName(name).exec().getId();

        assertNotFound();
    }

    private void startContainer() {
        container = new GenericContainer<>("alpine:3.20").withCommand("sleep", "300")
                                                         .withCreateContainerCmdModifier(cmd -> cmd.withName(name));
        container.start();
    }

    private void assertNotFound() {
        provider.instanceStatus(new InstanceId(name))
                .await()
                .onSuccess(info -> fail("Expected InstanceNotFound (Docker " + daemonVersion + ") but found: " + info))
                .onFailure(cause -> assertThat(cause).as("Docker %s", daemonVersion).isEqualTo(EnvironmentError.instanceNotFound(new InstanceId(name))));
    }
}
