/*
 *  Copyright (c) 2020-2025 Sergiy Yevtushenko.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */
package org.pragmatica.dht;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;


/// FULL replication confirms writes on a majority, so 2 x CF > RF holds at every cluster size, and reads collect the
/// smallest set that meets every write majority. One test per size: a constant quorum is right for some sizes only.
class DHTConfigFullReplicationTest {
    @Test
    void effectiveQuorums_fullReplication_oneNode() {
        assertQuorums(1, 1, 1);
    }

    @Test
    void effectiveQuorums_fullReplication_twoNodes() {
        assertQuorums(2, 2, 1);
    }

    @Test
    void effectiveQuorums_fullReplication_threeNodes() {
        assertQuorums(3, 2, 2);
    }

    @Test
    void effectiveQuorums_fullReplication_fourNodes() {
        assertQuorums(4, 3, 2);
    }

    @Test
    void effectiveQuorums_fullReplication_fiveNodes() {
        assertQuorums(5, 3, 3);
    }

    @Test
    void hasQuorumOverlap_fullReplication_isTrue() {
        assertThat(DHTConfig.FULL.hasQuorumOverlap()).isTrue();
    }

    private static void assertQuorums(int clusterSize, int write, int read) {
        assertThat(DHTConfig.FULL.effectiveReplicationFactor(clusterSize)).as("RF").isEqualTo(clusterSize);
        assertThat(DHTConfig.FULL.effectiveWriteQuorum(clusterSize)).as("CF").isEqualTo(write);
        assertThat(DHTConfig.FULL.effectiveReadQuorum(clusterSize)).as("R").isEqualTo(read);
        assertThat(2 * DHTConfig.FULL.effectiveWriteQuorum(clusterSize)).as("2 x CF > RF").isGreaterThan(clusterSize);
    }
}
