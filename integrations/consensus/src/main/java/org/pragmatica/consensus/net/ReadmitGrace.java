package org.pragmatica.consensus.net;

import org.pragmatica.lang.io.TimeSpan;

import static org.pragmatica.lang.io.TimeSpan.timeSpan;


/// How long a node refuses the connection of a peer it removed when nothing else says the peer is alive. After it an authenticated
/// Hello is accepted as the proof of life of a peer that was declared dead wrongly (`QuicClusterNetwork`).
///
/// The one definition, read by the network and by the config check of aether (#3374): a worker declared Dead must have fenced itself before
/// a core accepts it again, or its fence is renewed and it runs on beside its replacement.
public interface ReadmitGrace {
    /// Sized for twice the default split timeout of aether (`MembershipConfig.DEFAULT_SPLIT_TIMEOUT`, 15 s), the window in which a node that
    /// was drained on purpose halts. This module cannot depend on the one that owns that timeout, the split timeout and
    /// `autoHealConfig.provisioningTimeout()` are configurable, and nothing keeps this value in step with them.
    TimeSpan FLOOR = timeSpan(30).seconds();
}
