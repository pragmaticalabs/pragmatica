// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.util.List;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// #3285: the committed-cursor read the assembly hands `ProjectionNodeSupport` (the witness's read-back and the rewind mint of
/// `NodeReplayCursor`). A worker's replica excludes cursor checkpoints, so a reader that is `kvStore.getTyped` reads nothing there.
/// `DurableProjectionRebuildTest` pins the behaviour over a worker view with a fixture that hands the support its reader by hand; it
/// cannot see which reader the assembly hands, so the argument is pinned here by source, like the other assembly seams (see
/// [AssemblySource]).
///
/// The tripwire pins today's argument: the node's LOCAL reader, defined as a `kvStore.getTyped`. The twin, `@Disabled("#3285 lane B")`,
/// pins the invariant: that argument is not the local reader. Lane B names the authoritative reader it hands; the twin deliberately
/// accepts any other expression, because the invariant is "not the local read", not one spelling.
class WorkerProjectionCursorWiringTest {
    private static final String SUPPORT_CALL = "ProjectionNodeSupport.projectionNodeSupport(";
    private static final String LOCAL_READER = "committedCursorReader";
    private static final int READER_ARGUMENT = 5;
    private static final int ARGUMENT_COUNT = 9;

    @Test
    void theAssembly_handsProjectionNodeSupportTheLocalCursorRead_today() {
        var code = NodeDepartureWiringTest.assemblyCode();

        assertThat(code).as("control: the local reader is a kvStore read, so handing it to a worker's projection reads an empty mirror")
                        .containsOnlyOnce("committedCursorReader=cursorKey->kvStore.getTyped(cursorKey,AetherValue.StreamCursorCheckpointValue.class);");
        assertThat(readerArgument(code)).as("TRIPWIRE #3285 (seam), today's behaviour: the support is handed the local reader."
                                            + " When the assembly hands the authoritative reader, enable theAssembly_handsProjectionNodeSupportAnAuthoritativeCursorRead and delete this test")
                                        .isEqualTo(LOCAL_READER);
    }

    /// #3285 (seam) twin. Mutation for lane B: hand the local reader back and this goes red.
    @Disabled("#3285 lane B")
    @Test
    void theAssembly_handsProjectionNodeSupportAnAuthoritativeCursorRead() {
        var code = NodeDepartureWiringTest.assemblyCode();

        assertThat(readerArgument(code)).as("#3285 (seam): the support's committed-cursor reader must not be the node's local kvStore read")
                                        .isNotEqualTo(LOCAL_READER);
    }

    /// The sixth argument of the one `ProjectionNodeSupport.projectionNodeSupport(...)` call. The count is asserted first, so a moved
    /// parameter fails here by name instead of reading another argument.
    private static String readerArgument(String code) {
        assertThat(code).as("the assembly builds the projection support exactly once").containsOnlyOnce(SUPPORT_CALL);
        var matcher = Pattern.compile(Pattern.quote(SUPPORT_CALL) + "([^;]*)\\);").matcher(code);

        assertThat(matcher.find()).as("the call is a statement ending in ');'").isTrue();
        List<String> arguments = List.of(matcher.group(1).split(","));

        assertThat(arguments).as("control: ProjectionNodeSupport takes %d arguments; read: %s", ARGUMENT_COUNT, arguments).hasSize(ARGUMENT_COUNT);

        return arguments.get(READER_ARGUMENT);
    }
}
