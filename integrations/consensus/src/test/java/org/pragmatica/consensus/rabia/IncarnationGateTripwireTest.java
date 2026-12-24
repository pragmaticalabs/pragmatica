// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.consensus.rabia;

import java.lang.reflect.RecordComponent;
import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Synchronous.Propose;

import static org.assertj.core.api.Assertions.assertThat;

/// Wave 1 RT tripwire for the incarnation gate (spec `rabia.md` R-I7b: every inbound Rabia message whose
/// `engineIncarnationId` differs from the local one is discarded before it mutates `observedClusterPhase`, `PhaseData` or
/// sync state). The gate needs the id on the wire, so today's shape pin is exact: reflection over the record components of
/// `Propose` lists them by name, and `engineIncarnationId` is not among them. Adding the component under that name is the
/// only change that turns the twin green, and any other component name leaves the pin green, which is intended: the spec
/// names the field. The ENABLED test pins today's shape; the `@Disabled` twin carries the assertion lane RJ2 enables.
class IncarnationGateTripwireTest {
    private static final String INCARNATION_ID = "engineIncarnationId";

    @Test
    void propose_hasNoIncarnationIdComponent_pinsCurrentBehaviour() {
        assertThat(componentNames())
            .as("TRIPWIRE: today Propose carries no engineIncarnationId, so an inbound ballot cannot be gated on the sender's "
                + "incarnation. Lane RJ2 (rabia.md R-I7b) adds it: delete this pin and enable "
                + "propose_carriesTheIncarnationIdComponent")
            .doesNotContain(INCARNATION_ID);
    }

    @Disabled("RJ2: rabia.md R-I7b (every Rabia message carries engineIncarnationId so the receiver can discard a foreign one)")
    @Test
    void propose_carriesTheIncarnationIdComponent() {
        assertThat(componentNames()).as("Propose must carry the sender's engine incarnation id").contains(INCARNATION_ID);
    }

    private static List<String> componentNames() {
        return Arrays.stream(Propose.class.getRecordComponents())
                     .map(RecordComponent::getName)
                     .toList();
    }
}
