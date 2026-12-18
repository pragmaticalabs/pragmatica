// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.storage;

import java.nio.file.Path;
import java.time.Clock;
import java.util.Random;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.pragmatica.aether.slice.stream.StreamUid;
import org.pragmatica.storage.AnchorName;
import org.pragmatica.storage.AppendLog;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.stream.storage.BlockFixtures.UID;
import static org.pragmatica.aether.stream.storage.BlockFixtures.failureOf;
import static org.pragmatica.aether.stream.storage.PartitionStorageError.General.PARTITION_BELOW_ZERO;


class StreamNamesTest {
    private static final StreamUid MINTED = StreamUid.mint(Clock.systemUTC(), new Random(7));
    private static final StreamUid ZEROS = StreamUid.streamUid(0L, 0L);
    private static final StreamUid ONES = StreamUid.streamUid(-1L, -1L);

    @Test
    void streamNames_followTheSpecForm() {
        assertThat(StreamNames.blockRefName(UID, 3, 10, 19)).isEqualTo("stream/00000000-0000-1111-0000-000000002222/p3/b10-19");
        assertThat(StreamNames.anchorName(UID, 3).unwrap().value()).isEqualTo("stream/00000000-0000-1111-0000-000000002222/p3.index");
    }

    @Test
    void anchorName_hasThreeSegments_theMostAnchorNameAllows() {
        assertThat(StreamNames.anchorName(UID, 3).unwrap().value().split("/", -1)).hasSize(3);
    }

    @Test
    void anchorName_isAccepted_forMintedZerosAndOnesUids() {
        for (var uid : new StreamUid[]{MINTED, ZEROS, ONES}) {
            assertThat(StreamNames.anchorName(uid, 0).isSuccess()).isTrue();
            assertThat(StreamNames.anchorName(uid, Integer.MAX_VALUE).isSuccess()).isTrue();
        }
    }

    @Test
    void anchorName_carriesTheUidText_forTheExtremeUids() {
        assertThat(StreamNames.anchorName(ZEROS, 0).unwrap().value()).isEqualTo("stream/00000000-0000-0000-0000-000000000000/p0.index");
        assertThat(StreamNames.anchorName(ONES, Integer.MAX_VALUE).unwrap().value())
            .isEqualTo("stream/ffffffff-ffff-ffff-ffff-ffffffffffff/p2147483647.index");
    }

    @Test
    void logName_isAcceptedByTheStoragesOpenLog_forMintedZerosAndOnesUids(@TempDir Path root) {
        var streams = StreamsFixture.over(root);

        for (var uid : new StreamUid[]{MINTED, ZEROS, ONES}) {
            var name = StreamNames.logName(uid, 0).unwrap();
            var log = streams.openLogUnder(name);

            assertThat(log.isSuccess()).isTrue();
            log.onSuccess(AppendLog::close);
        }
    }

    @Test
    void logName_refusesANegativePartition() {
        assertThat(failureOf(StreamNames.logName(UID, -1))).isEqualTo(PARTITION_BELOW_ZERO);
    }

    @Test
    void anchorName_refusesANegativePartition() {
        assertThat(failureOf(StreamNames.anchorName(UID, -1))).isEqualTo(PARTITION_BELOW_ZERO);
    }

    @Test
    void anchorNameGrammar_refusesUppercaseUidText() {
        var uppercase = StreamNames.anchorName(ONES, 0).unwrap().value().toUpperCase();

        assertThat(AnchorName.anchorName(uppercase).isFailure()).isTrue();
    }

    @Test
    void uidText_isLowercaseAnd36Characters() {
        assertThat(StreamNames.uidText(MINTED)).hasSize(36).isEqualTo(StreamNames.uidText(MINTED).toLowerCase());
        assertThat(StreamNames.uidText(ONES)).isEqualTo("ffffffff-ffff-ffff-ffff-ffffffffffff");
    }

    @Test
    void refNameUidSegment_equalsTheAnchorsUidSegment() {
        for (var uid : new StreamUid[]{MINTED, ZEROS, ONES}) {
            var anchor = StreamNames.anchorName(uid, 5).unwrap().value().split("/");
            var ref = StreamNames.blockRefName(uid, 5, 0, 9).split("/");

            assertThat(ref[1]).isEqualTo(anchor[1]).isEqualTo(StreamNames.uidText(uid));
        }
    }

    @Test
    void blockRefName_acceptsPartitionsZeroAndMax() {
        assertThat(StreamNames.blockRefName(ZEROS, 0, 0, 0)).isEqualTo("stream/00000000-0000-0000-0000-000000000000/p0/b0-0");
        assertThat(StreamNames.blockRefName(ONES, Integer.MAX_VALUE, 5, 9))
            .isEqualTo("stream/ffffffff-ffff-ffff-ffff-ffffffffffff/p2147483647/b5-9");
    }
}
