// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.worker.governor;

import org.pragmatica.aether.slice.kvstore.AetherValue.GovernorAnnouncementValue;
import org.pragmatica.cluster.state.kvstore.IncarnationTag;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.ProtocolMessage;
import org.pragmatica.lang.Option;
import org.pragmatica.messaging.StreamType;
import org.pragmatica.serialization.Codec;


@Codec
public sealed interface GovernorAuthorityMessage extends ProtocolMessage {
    @Override
    default StreamType streamType() {
        return StreamType.KV;
    }

    /// `refresh` asks for the liveness re-commit of an announcement that is otherwise unchanged; only the governor's
    /// re-announce timer sets it, a membership edge never does.
    ///
    /// `incarnation` is the incarnation tag of the content `expectedTerm` was read from (#4334): terms repeat in a restored cluster, so an
    /// equal term alone does not show that the sender decided under the core's cluster.
    record Request(NodeId sender,
                   String communityId,
                   long requestId,
                   long expectedTerm,
                   IncarnationTag incarnation,
                   String tcpAddress,
                   boolean refresh) implements GovernorAuthorityMessage {}

    record Response(NodeId sender, String communityId, long requestId, Option<GovernorAnnouncementValue> authority) implements GovernorAuthorityMessage {}
}
