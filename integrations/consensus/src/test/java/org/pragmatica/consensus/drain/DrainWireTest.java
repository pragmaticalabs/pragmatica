// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.consensus.drain;

import java.util.List;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import org.junit.jupiter.api.Test;
import org.pragmatica.consensus.ConsensusCodecs;
import org.pragmatica.lang.Option;
import org.pragmatica.serialization.SliceCodec;
import org.pragmatica.serialization.SystemTags;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.consensus.drain.DrainFixtures.A;
import static org.pragmatica.consensus.drain.DrainFixtures.B;
import static org.pragmatica.consensus.drain.DrainFixtures.end;
import static org.pragmatica.consensus.drain.DrainFixtures.open;
import static org.pragmatica.consensus.drain.DrainFixtures.view;
import static org.pragmatica.serialization.FrameworkCodecs.frameworkCodecs;

/// The seven wire types hold their G9 tags (2963..2969, inside P2's block 2963..2970) and round-trip through the real
/// generated codecs.
class DrainWireTest {
    private static SliceCodec codec() {
        return SliceCodec.sliceCodec(SliceCodec.sliceCodec(frameworkCodecs(), ConsensusCodecs.CODECS), DrainCodecs.CODECS);
    }

    private static <T> T roundTrip(T value) {
        ByteBuf buf = Unpooled.buffer();
        codec().write(buf, value);

        return codec().read(buf);
    }

    @Test
    void wireTypes_holdTheirG9Tags() {
        assertThat(SystemTags.tagFor(OpenDrain.class.getName())).isEqualTo(2963);
        assertThat(SystemTags.tagFor(DrainEnd.class.getName())).isEqualTo(2964);
        assertThat(SystemTags.tagFor(EndCause.class.getName())).isEqualTo(2965);
        assertThat(SystemTags.tagFor(Origin.class.getName())).isEqualTo(2966);
        assertThat(SystemTags.tagFor(DrainView.class.getName())).isEqualTo(2967);
        assertThat(SystemTags.tagFor(ReportedInstance.class.getName())).isEqualTo(2968);
        assertThat(SystemTags.tagFor(AcceptId.class.getName())).isEqualTo(2969);
    }

    /// #3980 D2 codec verdict: the new cause is appended before the sentinel. Ordinals 0..4 are unchanged (stored records keep their meaning),
    /// the new cause round-trips, and an OLDER node (the pre-#3980 table, six constants) reads the new ordinal as its own UNKNOWN and the new
    /// UNKNOWN's ordinal as out of range, also UNKNOWN: it can never read an at-risk end as COMPLETED.
    @Test
    void endCauseDataAtRisk_roundTrips_keepsOldOrdinals_andAnOlderNodeReadsItAsUnknown() {
        var atRisk = end(A, 3, EndCause.COMPLETED_WITH_DATA_AT_RISK, true);

        assertThat((DrainEnd) roundTrip(atRisk)).isEqualTo(atRisk);
        assertThat(List.of(EndCause.COMPLETED, EndCause.CANCELLED, EndCause.SUPERSEDED, EndCause.TERMINATED, EndCause.ATTESTED))
            .extracting(Enum::ordinal).containsExactly(0, 1, 2, 3, 4);
        assertThat(olderNodeReads(EndCause.COMPLETED_WITH_DATA_AT_RISK)).isEqualTo(OlderEndCause.UNKNOWN);
        assertThat(olderNodeReads(EndCause.UNKNOWN)).isEqualTo(OlderEndCause.UNKNOWN);
        assertThat(olderNodeReads(EndCause.ATTESTED)).isEqualTo(OlderEndCause.ATTESTED);
    }

    /// The `EndCause` table before #3980 D2, as an older node holds it.
    private enum OlderEndCause {
        COMPLETED,
        CANCELLED,
        SUPERSEDED,
        TERMINATED,
        ATTESTED,
        UNKNOWN
    }

    private static OlderEndCause olderNodeReads(EndCause written) {
        ByteBuf buf = Unpooled.buffer();
        SliceCodec.writeCompact(buf, written.ordinal());

        return SliceCodec.readEnum(buf, OlderEndCause.values(), OlderEndCause.UNKNOWN);
    }

    @Test
    void drainView_roundTripsWithEveryFieldOfItsEntries() {
        var instance = ReportedInstance.reportedInstance("aws", "i-1").unwrap();
        var started = OpenDrain.openDrain(A, open(A, 7, true).acceptId(), 7, Origin.MANAGER, true, Option.some(instance), 0L);
        var original = view(42, List.of(started, open(B, 0, false)),
                            List.of(end(A, 3, EndCause.ATTESTED, true), end(B, 9, EndCause.COMPLETED, false)));

        assertThat((DrainView) roundTrip(original)).isEqualTo(original);
    }
}
