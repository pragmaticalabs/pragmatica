// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster;

import org.pragmatica.lang.Promise;
import org.pragmatica.utility.warning.OperatorWarning;
import org.pragmatica.utility.warning.OperatorWarningCode;


/// The retained cluster event log as a leader-side component asks it about a warning that an earlier leader may have left open (#4398).
/// The node binds it to its event aggregator; [org.pragmatica.utility.warning.OperatorWarningSink] stays the way to raise a warning.
public interface OperatorWarningLog {
    /// Whether the log ends, for `subject`, in `condition` rather than in its recovery `closer`. Fails when the log cannot be read.
    Promise<Boolean> openInLog(OperatorWarningCode condition, OperatorWarningCode closer, String subject);

    /// Raises `closer`, the recovery of `warning`, also on a node that never raised `warning`: `warning` is then raised first, so the log
    /// can show it twice. `true` only when the closer is in the log; the caller retries otherwise.
    Promise<Boolean> raiseClosing(OperatorWarning warning, OperatorWarning closer);

    /// No log is wired: nothing is open in it.
    static OperatorWarningLog none() {
        return None.INSTANCE;
    }

    enum None implements OperatorWarningLog {
        INSTANCE;
        @Override
        public Promise<Boolean> openInLog(OperatorWarningCode condition, OperatorWarningCode closer, String subject) {
            return Promise.success(false);
        }

        @Override
        public Promise<Boolean> raiseClosing(OperatorWarning warning, OperatorWarning closer) {
            return Promise.success(false);
        }
    }
}
