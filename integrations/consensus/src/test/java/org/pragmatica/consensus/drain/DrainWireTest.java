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

    @Test
    void drainView_roundTripsWithEveryFieldOfItsEntries() {
        var instance = ReportedInstance.reportedInstance("aws", "i-1").unwrap();
        var started = OpenDrain.openDrain(A, open(A, 7, true).acceptId(), 7, Origin.MANAGER, true, Option.some(instance), 0L);
        var original = view(42, List.of(started, open(B, 0, false)),
                            List.of(end(A, 3, EndCause.ATTESTED, true), end(B, 9, EndCause.COMPLETED, false)));

        assertThat((DrainView) roundTrip(original)).isEqualTo(original);
    }
}
