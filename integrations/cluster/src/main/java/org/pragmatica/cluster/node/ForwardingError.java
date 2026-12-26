// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.cluster.node;

import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Functions.Fn2;
import org.pragmatica.lang.utils.Causes;


/// Failures a [ForwardingClusterNode] reports itself. An error the core answered with is relayed as the core worded it and is not one of
/// these.
public sealed interface ForwardingError extends Cause {
    /// Refusals: the commands were not sent.
    enum General implements ForwardingError {
        NO_CORE_PEERS("No core peers available for forwarding"),
        NODE_STOPPED("Forwarding node is stopped");
        private final String message;
        General(String message) {
            this.message = message;
        }
        @Override
        public String message() {
            return message;
        }
    }

    /// The commands were handed to the transport for `core` and no answer came before the wait ended (`origin` is the timeout) or before
    /// this node stopped (`origin` is [General#NODE_STOPPED]). They may have been applied: never "not applied". Reconcile before retrying.
    ///
    /// **Never re-sent automatically (ruling C-RHA2-L2 F), so the classification is fixed here whatever the origin says.** Terminal:
    /// [org.pragmatica.lang.utils.Retry] retries every cause that is not terminal, and so does the slice retry interceptor's
    /// `RetryOn.NON_TERMINAL`. Not transient: a timeout origin is, [Cause.Wrapped] would inherit it, and `RetryOn.TRANSIENT` and the HTTP
    /// edge's 503 answer follow it. A caller whose command is idempotent may still submit it again, by its own explicit decision.
    @SuppressWarnings("JBCT-CAUSE-04")
    record OutcomeUnknown(NodeId core, Cause origin, String message) implements ForwardingError, Cause.Wrapped {
        /// The template names the core only: the origin travels as a component and is not printed.
        static final Fn2<OutcomeUnknown, NodeId, Cause> FACTORY = Causes.forTwoValues("Outcome of the commands forwarded to core %s is unknown: they may have been applied, reconcile before retrying",
                                                                                      OutcomeUnknown::new);

        static OutcomeUnknown outcomeUnknown(NodeId core, Cause origin) {
            return FACTORY.apply(core, origin);
        }

        @Override
        public boolean isTerminal() {
            return true;
        }

        @Override
        public boolean isTransient() {
            return false;
        }
    }
}
