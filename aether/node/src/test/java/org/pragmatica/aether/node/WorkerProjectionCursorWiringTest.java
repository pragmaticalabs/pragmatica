// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.util.List;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// #3285: the committed-cursor read the assembly hands `ProjectionNodeSupport` (the witness's read-back and the rewind mint of
/// `NodeReplayCursor`). A worker's replica excludes cursor checkpoints, so a reader that is `kvStore.getTyped` reads nothing there.
/// `DurableProjectionRebuildTest` pins the behaviour over a worker view with a fixture that hands the support its reader by hand; it
/// cannot see which reader the assembly hands, so the argument is pinned here by source, like the other assembly seams (see
/// [AssemblySource]).
///
/// The argument must not be the node's local reader, and it is pinned to the authoritative one by name and definition
/// (`CommittedCursorRead.byRole`: the consensus read on a worker, the local read on a core). The hook's pull of the committed
/// cursor (a worker gets no put notification for a checkpoint) is handed the same instance.
class WorkerProjectionCursorWiringTest {
    private static final String SUPPORT_CALL = "ProjectionNodeSupport.projectionNodeSupport(";
    private static final String LOCAL_READER = "committedCursorReader";
    private static final String AUTHORITY = "committedCursorAuthority";
    private static final int READER_ARGUMENT = 5;
    private static final int ARGUMENT_COUNT = 9;

    /// #3285 (seam). Mutation: hand the local reader back and this goes red.
    @Test
    void theAssembly_handsProjectionNodeSupportAnAuthoritativeCursorRead() {
        var code = NodeDepartureWiringTest.assemblyCode();

        assertThat(readerArgument(code)).as("#3285 (seam): the support's committed-cursor reader must not be the node's local kvStore read")
                                        .isNotEqualTo(LOCAL_READER);
        assertThat(readerArgument(code)).as("#3285 (seam): the support is handed the node's one authoritative reader").isEqualTo(AUTHORITY);
        assertThat(code).as("#3285 (seam): the authoritative reader is the role-chosen read over the consensus read, with the local read for a core")
                        .containsOnlyOnce("committedCursorAuthority=CommittedCursorRead.byRole(forwardingCluster,committedCursorReader,committedCursorRead);");
    }

    /// #3285 (R4, seam). A worker's projection learns the group's committed cursor by a pull through the same instance.
    @Test
    void theAssembly_followsTheCommittedCursorThroughTheAuthoritativeRead() {
        assertThat(NodeDepartureWiringTest.assemblyCode()).as("#3285 (R4, seam): the hook's follow tick reads through the authoritative reader")
                                                          .containsOnlyOnce("cursorFollowTick(forwardingCluster.getAsBoolean(),()->streamClusterCursorStore.followCommittedCursors(committedCursorAuthority),STREAM_CONSUMER_RECONCILE_INTERVAL,defer);");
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
