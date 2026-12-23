package org.pragmatica.cluster.node.forward;

import java.util.List;

import org.pragmatica.cluster.state.kvstore.IncarnationTag;
import org.pragmatica.consensus.Command;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.ProtocolMessage;
import org.pragmatica.consensus.rabia.CorrelationId;
import org.pragmatica.messaging.StreamType;
import org.pragmatica.serialization.Codec;


/// Request to forward commands to a core node for consensus application.
/// `@Codec` is load-bearing (#634 boot guard catch): this type is routed and sent over the wire
/// (`ForwardingClusterNode`), and without a generated codec every forwarded command silently
/// vanished at the transport — the #492 class. Boot refuses the assembly when it is missing.
///
/// Two ids, two uses (#4333). `correlationId` matches the answer to the waiting call on the sender and is new for every
/// message. `submissionId` was minted by the caller on its first attempt and is the same in every retry, whichever core it
/// reaches: the core submits under it and never mints one, so a retry is not applied a second time.
///
/// `incarnation` is the tag of the content the sender decided from, fixed with `submissionId` and kept by every retry (#4334). The core
/// submits only under its own committed tag ([org.pragmatica.cluster.state.kvstore.IncarnationMismatch]).
@Codec
public record ForwardApplyRequest<C extends Command>(NodeId sender,
                                                     long correlationId,
                                                     CorrelationId submissionId,
                                                     IncarnationTag incarnation,
                                                     List<C> commands) implements ProtocolMessage {
    public static <C extends Command> ForwardApplyRequest<C> forwardApplyRequest(NodeId sender,
                                                                                 long correlationId,
                                                                                 CorrelationId submissionId,
                                                                                 IncarnationTag incarnation,
                                                                                 List<C> commands) {
        return new ForwardApplyRequest<>(sender, correlationId, submissionId, incarnation, commands);
    }

    @Override
    public StreamType streamType() {
        return StreamType.CONSENSUS;
    }
}
