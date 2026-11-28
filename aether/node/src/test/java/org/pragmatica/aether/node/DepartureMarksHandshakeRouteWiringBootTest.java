// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.pragmatica.aether.config.AppHttpConfig;
import org.pragmatica.aether.config.HttpProtocol;
import org.pragmatica.aether.config.SliceConfig;
import org.pragmatica.aether.resource.ResourceProvider;
import org.pragmatica.config.ConfigService;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.consensus.topology.TransportObservation;
import org.pragmatica.dht.DHTConfig;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.net.tcp.TlsConfig;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.fail;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.pragmatica.net.tcp.NodeAddress.nodeAddress;

/// #3858 round 3 (inv1 E3): pins the `AetherNode` WIRING of the handshake into the announced-departure marks: the `PeerJoined` route entry
/// in `collectRouteEntries` must be [`AetherNode#endDepartureMarksOnHandshake`], and the FSM holder it is built with must be the node's
/// `membershipFsmRef`. `AetherNodeEndDepartureMarksOnHandshakeTest` calls the static handler directly, so an empty route entry (mutant e04)
/// or a fresh empty holder passed in the call (mutant e05, which reads as "FSM not installed, nothing proved, keep the mark") left every
/// node test green.
///
/// A real self-forming single-node cluster (the #858 boot shape). The booted FSM tracks no peer other than itself, so a handshake from a
/// stranger is the proved case: the real route ends the mark. An empty route entry or an empty holder keeps it.
class DepartureMarksHandshakeRouteWiringBootTest {
    /// #1276: node storage lives here, never under the machine-global `/data/aether/...` default.
    @TempDir
    Path tempDir;

    private static final TimeSpan START_BOUND = timeSpan(30).seconds();
    private static final Duration STEP_BOUND = Duration.ofSeconds(20);

    private AetherNode node;

    @AfterEach
    void tearDown() {
        if (node != null) {
            node.stop()
                .await(timeSpan(10).seconds())
                .onFailure(cause -> {});
        }

        ConfigService.clear();
        ResourceProvider.clear();
    }

    @Test
    @Timeout(value = 120, unit = SECONDS)
    void handshakeRoutedOnTheNodesBus_endsTheMarkOfANodeTheBootedFsmDoesNotTrack() {
        var stranger = NodeId.nodeId("departure-marks-stranger-" + UUID.randomUUID()).unwrap();

        node = AetherNode.aetherNode(minimalConfig(tempDir), () -> {})
                         .onFailure(cause -> fail("boot must succeed: " + cause.message()))
                         .unwrap();
        node.start()
            .await(START_BOUND)
            .onFailure(cause -> fail("start() must succeed: " + cause.message()));

        var alerts = node.alertManager();

        alerts.noteMembershipTransition(stranger, "DrainRequested");
        assertThat(alerts.hasAnnouncedDeparture(stranger)).as("control: the mark exists before the handshake is routed").isTrue();

        node.route(TransportObservation.peerJoined(stranger, List.of(stranger), TransportObservation.ObservationSource.QUIC));

        await().atMost(STEP_BOUND)
               .untilAsserted(() -> assertThat(alerts.hasAnnouncedDeparture(stranger))
                   .as("a PeerJoined routed on the node's bus must reach endDepartureMarksOnHandshake with the node's FSM holder")
                   .isFalse());
    }

    /// The #858 single-node boot fixture: `self` in `coreNodes`, mutual self-signed QUIC TLS, management
    /// and app HTTP off.
    private static AetherNodeConfig minimalConfig(Path storageRoot) {
        var self = NodeId.nodeId("departure-marks-route-boot-" + UUID.randomUUID()).unwrap();
        var selfInfo = NodeInfo.nodeInfo(self, nodeAddress("localhost", ClusterTestPorts.freeClusterPort()).unwrap());

        return AetherNodeConfig.builder()
                                .self(self)
                                .coreNodes(List.of(selfInfo))
                                .managementPort(AetherNodeConfig.MANAGEMENT_DISABLED)
                                .sliceConfig(SliceConfig.sliceConfig())
                                .artifactRepo(DHTConfig.FULL)
                                .coreMax(1)
                                .appHttp(AppHttpConfig.appHttpConfig())
                                .tls(Option.none())
                                .quicTls(TlsConfig.selfSignedMutual())
                                .certificateProvider(Option.none())
                                .configProvider(Option.none())
                                .environment(Option.none())
                                .managementHttpProtocol(HttpProtocol.H1)
                                .storageConfig(HermeticStorage.nodeStorageIn(storageRoot, false))
                                .build();
    }
}
