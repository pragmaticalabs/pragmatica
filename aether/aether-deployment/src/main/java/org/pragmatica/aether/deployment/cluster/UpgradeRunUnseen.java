// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster;

import org.pragmatica.aether.slice.kvstore.AetherValue.UpgradeRunValue;
import org.pragmatica.consensus.NodeId;


/// The nodes a rolling-upgrade run went past without having seen them upgraded. They are the LAST part of the committed `reason`, after
/// [#MARKER], so they survive a leader change with the run itself. Every writer of `reason` goes through [#reason(String, UpgradeRunValue)],
/// which keeps them; a writer that sets the reason directly drops them.
public sealed interface UpgradeRunUnseen {
    record unused() implements UpgradeRunUnseen {}

    String MARKER = "not seen upgraded: ";

    /// `text` followed by the nodes `run` already names.
    static String reason(String text, UpgradeRunValue run) {
        var named = named(run.reason());

        return text.isEmpty() || named.isEmpty()
               ? text + named
               : text + "; " + named;
    }

    /// `reason` with `node` added to the nodes it names, and `why` it was not seen.
    static String adding(String reason, NodeId node, String why) {
        var entry = node.id() + " (" + why + ")";

        if (!named(reason).isEmpty()) {
            return reason + ", " + entry;
        }

        return reason.isEmpty()
               ? MARKER + entry
               : reason + "; " + MARKER + entry;
    }

    private static String named(String reason) {
        var start = reason.lastIndexOf(MARKER);

        return start < 0
               ? ""
               : reason.substring(start);
    }
}
